package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.content.Context;
import android.content.Intent;
import android.database.sqlite.SQLiteDatabaseCorruptException;
import android.database.sqlite.SQLiteException;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.SystemClock;

import com.limelight.LimeLog;
import com.limelight.brp.players.CallView.LinkState;
import com.limelight.brp.players.CallView.State;
import com.limelight.brp.players.Link.PairRequest;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.RTCStatsCollectorCallback;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Players, conversations and the call of this app: what its screens talk to.
 *
 * Public methods return at once and may be called from the main thread; the work
 * happens on one {@link Loop}, which owns the connections, the database and the call.
 * What the screens have to know comes back through {@link Window}, on the executor
 * given for it.
 */
@TargetApi(26)
public final class Players {
    public static final int INVITE_SECONDS = 15 * 60;
    private static final int MAX_INVITES = 8;
    private static final long DAY_MS = 24L * 60 * 60 * 1000;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** What the person chose. */
    public record Profile(String name, String device, int keepDays, boolean discoverable) {
    }

    /** What the screens hear, always on their own thread. */
    public interface Window {
        void overviewChanged(Overview overview);

        void conversationChanged(String conversation);

        void messageArrived(ChatMessage message);

        void callChanged(CallView view);

        /** Who speaks now; "" is this person. */
        void speakingChanged(Set<String> speaking);

        /** Null when it ended; "" is this device. */
        void pictureChanged(String device, String kind, Picture picture);

        void sourceEnded(String kind, String reason);

        /** Something could not be read or saved. */
        void storageFailed();

        /** A message was not sent: too many already wait there. */
        void noRoom(String conversation);

        void pairAsked(PairRequest request, String code);

        void pairGone(String device);
    }

    public interface Answer<T> {
        void with(T value);
    }

    public interface Redeemed {
        void waiting(String name, String code);

        /** {@code reason} is "" when it worked. */
        void done(String device, String reason);
    }

    private static final class Invitation {
        final String secret;
        final long until = SystemClock.elapsedRealtime() + INVITE_SECONDS * 1000L;
        boolean used;

        Invitation(String secret) {
            this.secret = secret;
        }
    }

    private final Context context;
    private final Window window;
    private final Executor toWindow;
    private final File file;
    private final int wantedPort;
    private final String keyAlias;
    private final Loop loop = new Loop();
    private final RtcMedia media;
    private volatile Profile profile;
    private volatile boolean closed;

    // Everything below belongs to the loop.
    private Identity identity;
    private Store store;
    private Link link;
    private Chat chat;
    private CallHost host;
    private CallClient client;
    private Discovery discovery;
    private boolean ready, told;
    private final Map<String, JSONObject> hellos = new HashMap<>();
    private final Map<String, Invitation> invitations = new LinkedHashMap<>();
    private final Map<String, CompletableFuture<Boolean>> approvals = new HashMap<>();
    private final Set<String> speaking = new HashSet<>();
    private Link.Redeeming redeeming;

    public Players(Context context, Window window, Executor toWindow, Profile profile) {
        this(context, window, toWindow, profile, file(context), Protocol.DEFAULT_PORT, Identity.ALIAS);
    }

    Players(Context context, Window window, Executor toWindow, Profile profile, File file, int port, String keyAlias) {
        this.context = context.getApplicationContext();
        this.window = window;
        this.toWindow = toWindow;
        this.profile = profile;
        this.file = file;
        this.wantedPort = port;
        this.keyAlias = keyAlias;
        this.media = new RtcMedia(context, loop, new FromMedia());
    }

    static File file(Context context) {
        return new File(context.getNoBackupFilesDir(), "players.db");
    }

    static String newId() {
        StringBuilder id = new StringBuilder(32);
        for (byte b : random(16)) {
            id.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
        }
        return id.toString();
    }

    private static byte[] random(int bytes) {
        byte[] random = new byte[bytes];
        RANDOM.nextBytes(random);
        return random;
    }

    // Starting and stopping

    public void start() {
        publish(Overview.empty(Overview.State.STARTING));
        loop.post(() -> {
            try {
                begin();
            } catch (GeneralSecurityException | IOException | RuntimeException e) {
                LimeLog.severe("Players: not started: " + e);
                closeNow();
                publish(Overview.empty(e instanceof SQLiteDatabaseCorruptException ? Overview.State.DAMAGED
                        : e instanceof SQLiteException ? Overview.State.UNREADABLE : Overview.State.FAILED));
            }
        });
    }

    private void begin() throws GeneralSecurityException, IOException {
        identity = Identity.load(keyAlias);
        store = new Store(file);
        link = new Link(identity, loop, new FromLink());
        chat = new Chat(this::me, store, new Chat.Post() {
            @Override
            public boolean send(String device, JSONObject message) {
                return link.send(device, message);
            }

            @Override
            public void mark(String device, String mark) {
                link.mark(device, mark);
            }
        }, new Chat.Listener() {
            @Override
            public void conversationChanged(String conversation) {
                Players.this.conversationChanged(conversation);
            }

            @Override
            public void arrived(ChatMessage message) {
                tell(() -> window.messageArrived(message));
            }

            @Override
            public void noRoom(String conversation) {
                tell(() -> window.noRoom(conversation));
            }
        }, System::currentTimeMillis);
        host = new CallHost(this::fromHost, loop);
        client = new CallClient(identity.id, this::toHost, media, loop, this::callChanged);
        chat.endGroupsWithoutMe();
        for (Player player : store.players()) {
            if (!player.blocked()) {
                link.trust(contact(player), null);
            }
        }
        link.start(wantedPort);
        ready = true;
        announce();
        expireDaily();
        refreshNow();
    }

    /** Leaves the call and closes every connection. This object is not used again. */
    public void stop() {
        closed = true;
        loop.post(() -> {
            if (ready) {
                client.leave();
                client.decline();
                host.stop();
            }
            // After what the call still says to itself.
            loop.post(this::closeNow);
        });
    }

    private void closeNow() {
        ready = false;
        media.end();
        if (discovery != null) {
            discovery.stop();
            discovery = null;
        }
        if (redeeming != null) {
            redeeming.cancel();
        }
        if (link != null) {
            link.stop();
        }
        if (store != null) {
            store.close();
        }
        if (closed) {
            loop.close();
        }
    }

    /** Runs {@code work} on the loop; nothing before it is ready or once it stopped. */
    private void ask(Runnable work) {
        loop.post(() -> {
            if (ready) {
                guarded(work);
            }
        });
    }

    private void guarded(Runnable work) {
        try {
            work.run();
        } catch (SQLiteException e) {
            LimeLog.severe("Players: the conversations could not be read or saved: " + e);
            tell(window::storageFailed);
        }
    }

    private void expireDaily() {
        expireNow();
        loop.later(DAY_MS / 1000.0, () -> {
            if (ready) {
                guarded(this::expireDaily);
            }
        });
    }

    private void announce() {
        if (discovery != null) {
            discovery.stop();
            discovery = null;
        }
        if (profile.discoverable) {
            discovery = new Discovery(context, loop, identity.id, link.port, (start, address) -> {
                if (!ready) {
                    return;
                }
                for (Player player : store.players()) {
                    if (player.id().startsWith(start) && !link.online(player.id())) {
                        link.lookAt(player.id(), address);
                    }
                }
            });
            discovery.start();
        }
    }

    // Telling the window

    private void tell(Runnable news) {
        toWindow.execute(news);
    }

    private void publish(Overview overview) {
        tell(() -> window.overviewChanged(overview));
    }

    /** Tells the window how everything stands, once for all changes of the same moment. */
    private void refresh() {
        if (!told) {
            told = true;
            loop.post(this::refreshNow);
        }
    }

    private void refreshNow() {
        told = false;
        if (!ready) {
            return;
        }
        List<Overview.PlayerView> players = new ArrayList<>();
        for (Player player : store.players()) {
            players.add(new Overview.PlayerView(player, link.online(player.id()), link.problem(player.id()), abilities(player.id())));
        }
        publish(new Overview(Overview.State.ON, identity.id, link.port, players, store.groups(), store.lastMessages(), store.unread(), store.quiet()));
    }

    private void conversationChanged(String conversation) {
        tell(() -> window.conversationChanged(conversation));
        refresh();
    }

    private void callChanged(CallView view) {
        if (view.state == State.IDLE && !speaking.isEmpty()) {
            speaking.clear();
            tell(() -> window.speakingChanged(Set.of()));
        }
        tell(() -> window.callChanged(view));
    }

    // Who this is

    private Group.Member me() {
        return new Group.Member(identity.id, profile.name, profile.device);
    }

    /** A new name reaches people with the next hello. */
    public void setProfile(Profile profile) {
        this.profile = profile;
        ask(() -> {
            announce();
            expireNow();
            refresh();
        });
    }

    private void expireNow() {
        int days = profile.keepDays;
        if (days > 0) {
            Set<String> conversations = store.lastMessages().keySet();
            if (store.expire(System.currentTimeMillis() - days * DAY_MS) > 0) {
                conversations.forEach(this::conversationChanged);
            }
        }
    }

    public void networkChanged() {
        ask(() -> link.lookAgain());
    }

    /** The addresses other people can reach: every interface but the phone network's own. */
    private List<String> localAddresses() {
        Set<String> cellular = new HashSet<>();
        ConnectivityManager networks = context.getSystemService(ConnectivityManager.class);
        for (Network network : networks.getAllNetworks()) {
            NetworkCapabilities kind = networks.getNetworkCapabilities(network);
            LinkProperties properties = networks.getLinkProperties(network);
            if (kind != null && properties != null && kind.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !kind.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                cellular.add(properties.getInterfaceName());
            }
        }
        List<String> addresses = new ArrayList<>();
        try {
            for (NetworkInterface each : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!each.isUp() || each.isLoopback() || cellular.contains(each.getName())) {
                    continue;
                }
                for (InetAddress address : Collections.list(each.getInetAddresses())) {
                    if (!address.isLinkLocalAddress() && Protocol.isPrivate(address.getAddress())) {
                        addresses.add(Protocol.joinAddress(address.getHostAddress(), link.port));
                    }
                }
            }
        } catch (SocketException e) {
            LimeLog.warning("Players: the network addresses could not be read: " + e.getMessage());
        }
        return addresses.subList(0, Math.min(16, addresses.size()));
    }

    private final class FromLink implements Link.Listener {
        @Override
        public JSONObject myHello() {
            return Protocol.of("hello", "v", Protocol.VERSION, "min", Protocol.OLDEST_VERSION, "name", profile.name, "device", profile.device,
                    "platform", "android", "port", link.port, "caps", new JSONArray(List.of("camera", "chat", "screen", "voice")),
                    "rank", Protocol.RANK, "addrs", new JSONArray(localAddresses()));
        }

        @Override
        public void online(String device, JSONObject hello, String address) {
            hellos.put(device, hello);
            guarded(() -> {
                Player player = store.player(device);
                if (player != null) {
                    JSONArray addresses = new JSONArray();
                    if (hello.optInt("port") > 0) {
                        addresses.put(Protocol.joinAddress(address, hello.optInt("port")));
                    }
                    JSONArray more = hello.optJSONArray("addrs");
                    for (int i = 0; more != null && i < more.length(); i++) {
                        addresses.put(more.opt(i));
                    }
                    for (String known : player.addresses()) {
                        addresses.put(known);
                    }
                    String name = Protocol.cleanName(hello.optString("name"));
                    Player current = player.named(name.isEmpty() ? player.name() : name, Protocol.cleanName(hello.optString("device")),
                            hello.optString("platform"), firstEight(Protocol.reachable(addresses)));
                    store.savePlayer(current);
                    link.trust(contact(current), null);
                }
                chat.online(device);
                client.online(device);
            });
            refresh();
        }

        @Override
        public void offline(String device, String reason) {
            hellos.remove(device);
            if (ready) {
                host.offline(device);
                client.offline(device);
                refresh();
            }
        }

        @Override
        public void unreachable(String device) {
            refresh();
        }

        @Override
        public void said(String device, JSONObject message) {
            if (ready) {
                guarded(() -> heard(device, message));
            }
        }

        @Override
        public void reached(String device, String mark) {
            if (ready) {
                guarded(() -> chat.heard(device, mark));
            }
        }

        @Override
        public String redeem(String invite, String secret, PairRequest request) {
            Invitation known = invitations.get(invite);
            if (known == null || !MessageDigest.isEqual(known.secret.getBytes(java.nio.charset.StandardCharsets.UTF_8), secret.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
                return "unknown";
            }
            if (known.used) {
                return "used";
            }
            if (SystemClock.elapsedRealtime() >= known.until) {
                return "expired";
            }
            if (approvals.containsKey(request.id()) || request.id().equals(identity.id)) {
                return "busy";
            }
            known.used = true;
            return "";
        }

        @Override
        public CompletableFuture<Boolean> approve(PairRequest request) {
            CompletableFuture<Boolean> answer = new CompletableFuture<>();
            approvals.put(request.id(), answer);
            tell(() -> window.pairAsked(request, Protocol.safetyCode(identity.id, request.id())));
            return answer.thenApply(accepted -> accepted && befriend(request, Link.SECOND_DIALER_WAITS));
        }

        @Override
        public void approvalOver(String device) {
            if (approvals.remove(device) != null) {
                tell(() -> window.pairGone(device));
            }
        }
    }

    private static List<String> firstEight(List<String> addresses) {
        return addresses.subList(0, Math.min(8, addresses.size()));
    }

    private static Link.Contact contact(Player player) {
        return new Link.Contact(player.id(), player.certificate(), player.addresses());
    }

    private void heard(String device, JSONObject message) {
        String kind = message.optString("t");
        if (kind.startsWith("msg") || kind.startsWith("group")) {
            chat.said(device, message);
        } else if (kind.equals("call.start")) {
            startGroupCall(device, message);
        } else if (kind.startsWith("call.")) {
            callMessage(device, message);
        }
    }

    private void callMessage(String device, JSONObject message) {
        switch (message.optString("t")) {
            case "call.accept", "call.decline", "call.busy", "call.leave", "call.rejoin", "call.self", "call.stage" -> {
                host.said(device, message);
                return;
            }
            case "call.signal" -> {
                if (host.hosts(message.optString("call"))) {
                    host.said(device, message);
                    return;
                }
            }
            default -> {
            }
        }
        Group group = null;
        if (message.has("group")) {
            group = store.group(message.optString("group"));
            if (group == null || !group.state().equals(Group.JOINED) || !group.owner().equals(device)) {
                return;
            }
        } else if (message.optString("t").equals("call.ring")) {
            // Outside a group the caller is the device that hosts, under the name known here.
            CallHost.Callee caller = callee(device);
            Protocol.put(message, "from", new Group.Member(caller.id(), caller.name(), caller.device()).json());
        }
        client.said(device, message, group != null ? group.name() : "");
    }

    // Calls: the host and the person's own part, which may be on this same device

    private boolean fromHost(String device, JSONObject message) {
        if (!device.equals(identity.id)) {
            return link.send(device, message);
        }
        Group group = message.has("group") ? store.group(message.optString("group")) : null;
        loop.post(() -> client.said(identity.id, message, group != null ? group.name() : ""));
        return true;
    }

    private boolean toHost(String device, JSONObject message) {
        if (!device.equals(identity.id)) {
            return link.send(device, message);
        }
        loop.post(() -> host.said(identity.id, message));
        return true;
    }

    private CallHost.Callee callee(String device) {
        if (device.equals(identity.id)) {
            return new CallHost.Callee(device, profile.name, profile.device, Protocol.RANK, device);
        }
        Player player = store.player(device);
        JSONObject hello = hellos.get(device);
        return new CallHost.Callee(device, player.name(), player.device(), hello != null ? hello.optLong("rank") : 0, player.person());
    }

    private Set<String> abilities(String device) {
        Set<String> abilities = new HashSet<>();
        JSONObject hello = hellos.get(device);
        JSONArray named = hello != null ? hello.optJSONArray("caps") : null;
        for (int i = 0; named != null && i < named.length(); i++) {
            abilities.add(named.optString(i));
        }
        return abilities;
    }

    private boolean canCall(String device) {
        return link.online(device) && abilities(device).contains("voice");
    }

    /** Rings every device of this person; the first to answer takes the call. */
    public void call(String device, boolean video) {
        ask(() -> {
            Player player = store.player(device);
            if (player == null || player.blocked()) {
                return;
            }
            List<String> devices = new ArrayList<>();
            List<CallHost.Callee> callees = new ArrayList<>();
            for (Player each : store.players()) {
                if (each.person().equals(player.person()) && !each.blocked() && canCall(each.id())) {
                    devices.add(each.id());
                    callees.add(callee(each.id()));
                }
            }
            String call = newId();
            if (client.calling(call, identity.id, player.name(), devices.size() < 2 ? player.device() : "", devices, "", video)) {
                host.start(call, callee(identity.id), callees, "", video);
            }
        });
    }

    /** Starts the group's call, or enters the one that is going on. */
    public void callGroup(String id, boolean video) {
        ask(() -> {
            Group group = store.group(id);
            String call = newId();
            if (group == null || !group.state().equals(Group.JOINED) || !client.calling(call, group.owner(), group.name(), "", List.of(), id, video)) {
                return;
            }
            JSONObject message = Protocol.of("call.start", "call", call, "group", id, "video", video);
            if (group.owner().equals(identity.id)) {
                startGroupCall(identity.id, message);
            } else if (!link.send(group.owner(), message)) {
                client.said(group.owner(), Protocol.of("call.end", "call", call, "reason", "unreachable"), "");
            }
        });
    }

    /** This device keeps the group: ring its members for {@code device}, or let it into the call that is on. */
    private void startGroupCall(String device, JSONObject message) {
        Group group = store.group(message.optString("group"));
        String call = message.optString("call");
        if (group == null || !group.owner().equals(identity.id) || group.member(device) == null) {
            fromHost(device, Protocol.of("call.end", "call", call, "reason", "unknown"));
            return;
        }
        String goingOn = host.groupCall(group.id());
        if (!goingOn.isEmpty() && host.enter(goingOn, callee(device))) {
            return;
        }
        if (host.hosts(goingOn)) {
            fromHost(device, Protocol.of("call.end", "call", call, "reason", "full"));
            return;
        }
        List<CallHost.Callee> others = new ArrayList<>();
        for (Group.Member member : group.members()) {
            if (!member.id().equals(device) && (member.id().equals(identity.id) || canCall(member.id()))) {
                others.add(callee(member.id()));
            }
        }
        host.start(call, callee(device), others, group.id(), message.optBoolean("video"));
    }

    /** Only the device that hosts the call can add someone. */
    public void addToCall(String device) {
        ask(() -> {
            if (canCall(device)) {
                host.add(client.view.call, callee(device));
            }
        });
    }

    public void removeFromCall(String device) {
        ask(() -> host.remove(client.view.call, device));
    }

    public void acceptCall(boolean microphone) {
        ask(() -> client.accept(microphone));
    }

    public void declineCall() {
        ask(() -> client.decline());
    }

    public void leaveCall() {
        ask(() -> client.leave());
    }

    public void setMuted(boolean muted) {
        ask(() -> client.setMuted(muted));
    }

    public void setCamera(boolean on) {
        ask(() -> client.setCamera(on));
    }

    public void switchCamera() {
        ask(media::switchCamera);
    }

    /** Captures for this person's own preview; {@link #present} shows it to others. */
    public void openScreen(Intent consent) {
        ask(() -> {
            if (client.view.state != State.ACTIVE) {
                tell(() -> window.sourceEnded(Picture.SCREEN, "call-over"));
                return;
            }
            try {
                media.openScreen(consent);
            } catch (SecurityException | IllegalStateException e) {
                LimeLog.warning("Players: the screen could not be captured: " + e);
                media.stopScreen();
                tell(() -> window.sourceEnded(Picture.SCREEN, "failed"));
            }
        });
    }

    /** Null: everyone in the call. */
    public void present(Collection<String> audience) {
        ask(() -> client.present(audience));
    }

    public void stopPresenting() {
        ask(() -> client.stopPresenting());
    }

    public void watch(boolean on) {
        ask(() -> client.watch(on));
    }

    public void setVoiceVolume(double volume) {
        loop.post(() -> media.setVolume(volume));
    }

    /** A game is being streamed to this device: it comes before the pictures of the call. */
    public void setPlaying(boolean playing) {
        loop.post(() -> media.setPlaying(playing));
    }

    void statistics(RTCStatsCollectorCallback told) {
        ask(() -> media.statistics(told));
    }

    private final class FromMedia implements RtcMedia.Reports {
        @Override
        public void signal(String peer, String kind, long gen, JSONObject body) {
            client.mediaSignal(peer, kind, gen, body);
        }

        @Override
        public void link(String peer, long gen, LinkState state) {
            client.peerLink(peer, gen, state);
        }

        @Override
        public void speaking(String peer, boolean now) {
            if (now ? speaking.add(peer) : speaking.remove(peer)) {
                Set<String> everyone = new HashSet<>(speaking);
                tell(() -> window.speakingChanged(everyone));
            }
        }

        @Override
        public void picture(String peer, String kind, Picture picture) {
            tell(() -> window.pictureChanged(peer, kind, picture));
        }

        @Override
        public void sourceEnded(String kind, String reason) {
            switch (kind) {
                case Picture.SCREEN -> client.stopPresenting();
                case Picture.CAMERA -> client.setCamera(false);
                case "voice" -> client.setMuted(true);
                default -> {
                }
            }
            tell(() -> window.sourceEnded(kind, reason));
        }
    }

    // Messages

    /** Sends {@code text}; {@code kept} hears whether it is in the conversation, also when it could not be sent. */
    public void write(String conversation, String text, String replyTo, Answer<Boolean> kept) {
        loop.post(() -> {
            ChatMessage[] message = new ChatMessage[1];
            if (ready) {
                guarded(() -> message[0] = chat.write(conversation, text, replyTo));
            }
            tell(() -> kept.with(message[0] != null));
            if (message[0] != null) {
                guarded(() -> chat.send(message[0]));
            }
        });
    }

    public void writeAgain(long seq) {
        ask(() -> chat.writeAgain(seq));
    }

    public void read(String conversation, long before, int limit, Answer<List<ChatMessage>> answer) {
        ask(() -> {
            List<ChatMessage> page = store.messages(conversation, before, limit);
            tell(() -> answer.with(page));
        });
    }

    public void markSeen(String conversation) {
        ask(() -> {
            if (store.markSeen(conversation)) {
                refresh();
            }
        });
    }

    public void clear(String conversation) {
        ask(() -> {
            store.clear(conversation);
            conversationChanged(conversation);
        });
    }

    public void setQuiet(String conversation, boolean quiet) {
        ask(() -> {
            store.setQuiet(conversation, quiet);
            refresh();
        });
    }

    public void createGroup(String name, Collection<String> devices) {
        ask(() -> {
            Group group = chat.createGroup(name);
            if (group != null) {
                invite(group.id(), devices);
            }
        });
    }

    public void inviteToGroup(String group, Collection<String> devices) {
        ask(() -> invite(group, devices));
    }

    private void invite(String group, Collection<String> devices) {
        for (String device : devices) {
            Player player = store.player(device);
            if (player != null) {
                chat.inviteToGroup(group, player);
            }
        }
    }

    public void answerGroup(String group, boolean accept) {
        ask(() -> chat.answerInvitation(group, accept));
    }

    public void removeFromGroup(String group, String device) {
        ask(() -> {
            chat.removeMember(group, device);
            host.remove(host.groupCall(group), device);
        });
    }

    public void leaveGroup(String group) {
        ask(() -> {
            if (client.view.group.equals(group)) {
                client.leave();
            }
            host.end(host.groupCall(group));
            chat.leaveGroup(group);
        });
    }

    // Players

    /** No longer trusted: out of the call, the groups kept here and the connection, now. */
    private void shutOut(String device) {
        host.forget(device);
        if (client.view.host.equals(device)) {
            client.leave();
            client.decline();
        }
        for (Group group : store.groups()) {
            if (group.owner().equals(identity.id)) {
                chat.shutOut(group.id(), device);
            }
        }
        chat.stopDelivery(device, null);
        link.distrust(device);
        refresh();
    }

    public void block(String device, boolean blocked) {
        ask(() -> {
            Player player = store.player(device);
            if (player == null) {
                return;
            }
            store.savePlayer(player.blocked(blocked));
            if (blocked) {
                shutOut(device);
            } else {
                link.trust(contact(player), null);
                refresh();
            }
        });
    }

    public void removePlayer(String device) {
        ask(() -> {
            shutOut(device);
            store.removePlayer(device);
        });
    }

    /** {@code device} belongs to the person of {@code other}, or to nobody else with "": they ring together. */
    public void samePerson(String device, String other) {
        ask(() -> {
            Player player = store.player(device), known = store.player(other);
            if (player != null) {
                store.savePlayer(player.ofPerson(known != null ? known.person() : newId()));
                refresh();
            }
        });
    }

    // Invitations

    /** Makes an invitation for one person; null without a network others can reach. */
    public void invite(Answer<Protocol.Invite> answer) {
        ask(() -> {
            invitations.values().removeIf(each -> each.until < SystemClock.elapsedRealtime() - INVITE_SECONDS * 1000L);
            while (invitations.size() >= MAX_INVITES) {
                invitations.remove(invitations.keySet().iterator().next());
            }
            List<String> addresses = localAddresses();
            if (addresses.isEmpty()) {
                tell(() -> answer.with(null));
                return;
            }
            String secret = Base64.getUrlEncoder().withoutPadding().encodeToString(random(24));
            Protocol.Invite made = new Protocol.Invite(newId(), secret, identity.id, profile.name, addresses, System.currentTimeMillis() / 1000 + INVITE_SECONDS);
            invitations.put(made.id(), new Invitation(secret));
            tell(() -> answer.with(made));
        });
    }

    public void revoke(String invite) {
        ask(() -> invitations.remove(invite));
    }

    public void answerPair(String device, boolean accept) {
        ask(() -> {
            CompletableFuture<Boolean> waiting = approvals.get(device);
            if (waiting != null) {
                waiting.complete(accept);
            }
        });
    }

    /** False, and told, when the player could not be saved: then neither side may count on it. */
    private boolean befriend(PairRequest request, double wait) {
        boolean[] saved = {false};
        guarded(() -> {
            Player known = store.player(request.id());
            Player player = new Player(request.id(), request.name(), request.device(), request.platform(), known != null ? known.person() : newId(),
                    request.certificate(), firstEight(new ArrayList<>(new LinkedHashSet<>(request.addresses()))), false);
            store.savePlayer(player);
            saved[0] = true;
            link.trust(contact(player), wait);
            refresh();
        });
        return saved[0];
    }

    public void acceptInvite(String text, Redeemed redeemed) {
        ask(() -> {
            cancelRedeeming();
            Protocol.Invite invite;
            try {
                invite = Protocol.Invite.fromUri(text);
            } catch (Protocol.Newer e) {
                tell(() -> redeemed.done("", "newer"));
                return;
            } catch (Protocol.Refused e) {
                tell(() -> redeemed.done("", "damaged"));
                return;
            }
            Link.Redeeming attempt = link.new Redeeming();
            redeeming = attempt;
            JSONObject hello = new FromLink().myHello();
            String code = Protocol.safetyCode(identity.id, invite.device());
            link.onWorker(() -> {
                PairRequest accepted = null;
                String reason = "";
                try {
                    accepted = attempt.redeem(invite, hello, who -> {
                        String name = Protocol.cleanName(who.optString("name"));
                        tell(() -> redeemed.waiting(name.isEmpty() ? invite.name() : name, code));
                    });
                } catch (Link.PairFailed e) {
                    reason = e.reason;
                }
                PairRequest request = accepted;
                String refused = reason;
                ask(() -> {
                    if (redeeming != attempt) {
                        return; // given up meanwhile: the person no longer wants this player
                    }
                    redeeming = null;
                    String result = request != null && !befriend(request, 0) ? "unsaved" : refused; // the inviter accepted this device already
                    refreshNow(); // the window knows the player before it opens the conversation
                    tell(() -> redeemed.done(result.isEmpty() ? invite.device() : "", result));
                });
            });
        });
    }

    private void cancelRedeeming() {
        if (redeeming != null) {
            redeeming.cancel();
            redeeming = null;
        }
    }

    public void cancelInvite() {
        ask(this::cancelRedeeming);
    }
}
