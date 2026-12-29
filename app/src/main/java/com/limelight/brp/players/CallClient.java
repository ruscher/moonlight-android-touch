package com.limelight.brp.players;

import com.limelight.brp.players.CallView.LinkState;
import com.limelight.brp.players.CallView.State;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** This person's part in at most one call. */
final class CallClient {
    private static final double RETRY_SECONDS = 2;
    private static final double CONNECT_SECONDS = 20;
    private static final int LONGEST_RING = 120;

    interface Listener {
        void callChanged(CallView view);
    }

    private static final class Peer {
        final boolean offer;
        long gen = 1;
        LinkState link = LinkState.CONNECTING;
        boolean reached;
        private Schedule.Timer timer;

        Peer(boolean offer) {
            this.offer = offer;
        }

        void nextStep(Schedule.Timer next) {
            if (timer != null) {
                timer.cancel();
            }
            timer = next;
        }
    }

    private final String me;
    private final CallHost.Post post;
    private final Media media;
    private final Schedule schedule;
    private final Listener listener;
    private final Map<String, Peer> peers = new LinkedHashMap<>();
    private final Set<String> asked = new HashSet<>(); // who wants to see this screen
    private Set<String> called = Set.of();
    private Set<String> audience; // null: everyone in the call
    private long rev;
    private Schedule.Timer timer;
    CallView view = new CallView();

    /** {@code post} takes the hosting device and the message. */
    CallClient(String me, CallHost.Post post, Media media, Schedule schedule, Listener listener) {
        this.me = me;
        this.post = post;
        this.media = media;
        this.schedule = schedule;
        this.listener = listener;
    }

    private void show() {
        listener.callChanged(view.copy());
    }

    private boolean tellHost(String kind, Object... fields) {
        JSONObject message = Protocol.of(kind, fields);
        Protocol.put(message, "call", view.call);
        return post.send(view.host, message);
    }

    // Beginning

    /** This person starts {@code call}; the host is told by the caller of this method. */
    boolean calling(String call, String host, String name, String device, Collection<String> callees, String group, boolean video) {
        if (view.state != State.IDLE) {
            return false;
        }
        called = new HashSet<>(callees);
        rev = 0;
        view = new CallView();
        view.state = State.CALLING;
        view.call = call;
        view.host = host;
        view.group = group;
        view.withName = name;
        view.withDevice = device;
        view.video = video;
        view.muted = false;
        show();
        return true;
    }

    void accept(boolean microphone) {
        if (view.state != State.RINGING) {
            return;
        }
        stopTimer();
        if (!tellHost("call.accept")) {
            finish("lost");
            return;
        }
        view.state = State.ACTIVE;
        view.muted = !microphone;
        show();
        begin();
    }

    void decline() {
        if (view.state == State.RINGING) {
            tellHost("call.decline");
            finish("");
        }
    }

    void leave() {
        if (view.state == State.CALLING || view.state == State.ACTIVE) {
            tellHost("call.leave");
            finish("");
        }
    }

    private void begin() {
        media.begin();
        media.setMicrophone(!view.muted);
        tellSelf();
    }

    private void tellSelf() {
        tellHost("call.self", "muted", view.muted, "camera", view.camera);
    }

    // Choices during the call

    void setMuted(boolean muted) {
        if ((view.state == State.ACTIVE || view.state == State.CALLING) && muted != view.muted) {
            view.muted = muted;
            show();
            if (view.state == State.ACTIVE) {
                media.setMicrophone(!muted);
                tellSelf();
            }
        }
    }

    void setCamera(boolean on) {
        if (view.state == State.ACTIVE && on != view.camera) {
            view.camera = on;
            show();
            media.setCamera(on);
            tellSelf();
        }
    }

    /** Asks to show this screen, already chosen and running, to {@code audience} (null: everyone in the call). */
    void present(Collection<String> audience) {
        if (view.state == State.ACTIVE) {
            this.audience = audience == null ? null : new HashSet<>(audience);
            updateViewers(); // at once, also when the host cannot be reached
            tellHost("call.stage", "on", true);
        }
    }

    void stopPresenting() {
        media.stopScreen();
        if (view.state == State.ACTIVE) {
            tellHost("call.stage", "on", false);
        }
        asked.clear();
        audience = null;
        view.presenting = false;
        view.viewers = List.of();
        show();
    }

    void watch(boolean on) {
        if (view.state == State.ACTIVE && !view.presenter.isEmpty() && !view.presenter.equals(me) && on != view.watching) {
            view.watching = on;
            show();
            toPeer(view.presenter, "watch", Protocol.object("on", on), 0);
        }
    }

    private void toPeer(String peer, String kind, JSONObject body, long gen) {
        tellHost("call.signal", "peer", peer, "kind", kind, "gen", gen, "body", body);
    }

    // From the host

    void said(String host, JSONObject message, String groupName) {
        String kind = message.optString("t");
        if (kind.equals("call.ring")) {
            rung(host, message, groupName);
            return;
        }
        if (!message.optString("call").equals(view.call) || !host.equals(view.host) || view.state == State.IDLE) {
            return; // late news of a call that is over here
        }
        switch (kind) {
            case "call.end" -> finish(message.optString("reason"));
            case "call.roster" -> {
                if (view.state != State.RINGING) {
                    roster(message);
                }
            }
            case "call.signal" -> {
                if (view.state == State.ACTIVE) {
                    signal(message);
                }
            }
            default -> {
            }
        }
    }

    private void rung(String host, JSONObject message, String groupName) {
        String caller = message.optJSONObject("from").optString("id");
        String call = message.optString("call");
        boolean inGroup = message.has("group");
        boolean joining = view.state == State.CALLING && host.equals(view.host) && inGroup && message.optString("group").equals(view.group);
        boolean crossed = view.state == State.CALLING && view.host.equals(me) && !inGroup && called.contains(caller) && peers.isEmpty();
        if (crossed && Protocol.keepsOwnCall(me, caller)) {
            return; // the other device gives its own call up and takes this one
        }
        if (crossed || joining) {
            boolean muted = view.muted;
            if (crossed) {
                tellHost("call.leave");
            }
            ringView(host, message, groupName);
            tellHost("call.accept");
            view.state = State.ACTIVE;
            view.muted = muted;
            show();
            begin();
            return;
        }
        if (view.state != State.IDLE) {
            if (!call.equals(view.call)) {
                post.send(host, Protocol.of("call.busy", "call", call));
            }
            return;
        }
        ringView(host, message, groupName);
        timer = schedule.later(Math.min(message.optLong("secs"), LONGEST_RING) + 5, () -> finish("missed"));
        show();
    }

    private void ringView(String host, JSONObject message, String groupName) {
        JSONObject caller = message.optJSONObject("from");
        String name = Protocol.cleanName(caller.optString("name"));
        rev = 0;
        view = new CallView();
        view.state = State.RINGING;
        view.call = message.optString("call");
        view.host = host;
        view.group = message.optString("group");
        view.withName = groupName.isEmpty() ? name : groupName;
        view.withDevice = groupName.isEmpty() ? Protocol.cleanName(caller.optString("device")) : name;
        view.video = message.optBoolean("video");
    }

    private void roster(JSONObject message) {
        JSONArray everyone = message.optJSONArray("members");
        List<JSONObject> others = new ArrayList<>();
        Map<String, JSONObject> joined = new LinkedHashMap<>();
        boolean here = false;
        for (int i = 0; i < everyone.length(); i++) {
            JSONObject member = everyone.optJSONObject(i);
            if (member.optString("id").equals(me)) {
                here = true;
                continue;
            }
            others.add(member);
            if (member.optBoolean("joined")) {
                joined.put(member.optString("id"), member);
            }
        }
        if (message.optLong("rev") <= rev || !here) {
            return;
        }
        rev = message.optLong("rev");
        if (view.state == State.CALLING && !joined.isEmpty()) {
            view.state = State.ACTIVE;
            show();
            begin();
        }
        for (String peer : new ArrayList<>(peers.keySet())) {
            if (!joined.containsKey(peer)) {
                dropPeer(peer);
            }
        }
        for (JSONObject member : joined.values()) {
            String id = member.optString("id");
            if (!peers.containsKey(id) && view.state == State.ACTIVE) {
                Peer peer = new Peer(Protocol.offers(Protocol.RANK, me, member.optLong("rank"), id));
                peers.put(id, peer);
                awaitLink(id, peer);
                media.addPeer(id, peer.offer, 1);
            }
        }
        String presenter = message.optString("presenter");
        boolean presenting = presenter.equals(me);
        if (view.presenting && !presenting) {
            media.stopScreen();
            asked.clear();
        }
        List<CallView.Member> members = new ArrayList<>();
        for (JSONObject member : others) {
            String id = member.optString("id");
            Group.Member who = Group.Member.of(member);
            members.add(new CallView.Member(id, who.name(), who.device(), member.optLong("rank"), member.optBoolean("joined"),
                    member.optBoolean("muted"), member.optBoolean("camera"), member.optBoolean("away"),
                    peers.containsKey(id) ? peers.get(id).link : LinkState.CONNECTING));
        }
        view.members = members;
        view.watching = view.watching && presenter.equals(view.presenter);
        view.presenter = presenter;
        view.presenting = presenting;
        view.viewers = presenting ? view.viewers : List.of();
        show();
        updateViewers();
    }

    private void dropPeer(String id) {
        peers.remove(id).nextStep(null);
        asked.remove(id);
        media.removePeer(id);
    }

    private void signal(JSONObject message) {
        String id = message.optString("peer"), kind = message.optString("kind");
        long gen = message.optLong("gen");
        JSONObject body = message.optJSONObject("body");
        Peer peer = peers.get(id);
        if (peer == null) {
            return;
        }
        switch (kind) {
            case "watch" -> {
                if (Boolean.TRUE.equals(body.opt("on"))) {
                    asked.add(id);
                } else {
                    asked.remove(id);
                }
                updateViewers();
            }
            case "renew" -> {
                if (peer.offer && gen >= peer.gen) {
                    offerAgain(id, peer);
                }
            }
            default -> {
                if (kind.equals("offer") && gen > peer.gen) {
                    peer.gen = gen;
                    awaitLink(id, peer);
                }
                media.signal(id, kind, gen, body);
            }
        }
    }

    private void updateViewers() {
        if (!view.presenting) {
            return;
        }
        List<String> viewers = new ArrayList<>();
        for (CallView.Member member : view.members) {
            if (asked.contains(member.id()) && (audience == null || audience.contains(member.id()))) {
                viewers.add(member.id());
            }
        }
        media.setViewers(new HashSet<>(viewers));
        if (!viewers.equals(view.viewers)) {
            view.viewers = viewers;
            show();
        }
    }

    // From the media

    void mediaSignal(String peer, String kind, long gen, JSONObject body) {
        if (view.state == State.ACTIVE && peers.containsKey(peer)) {
            toPeer(peer, kind, body, gen);
        }
    }

    /** The direct connection to {@code id} changed; a failed one is made anew, not patched. */
    void peerLink(String id, long gen, LinkState link) {
        Peer peer = peers.get(id);
        LinkState now = peer != null && link == LinkState.FAILED && !peer.reached ? LinkState.UNREACHABLE : link;
        if (peer == null || gen != peer.gen || now == peer.link) {
            return;
        }
        switch (now) {
            case CONNECTING -> awaitLink(id, peer);
            case CONNECTED -> {
                peer.nextStep(null);
                peer.reached = true;
                if (id.equals(view.presenter) && view.watching) {
                    toPeer(id, "watch", Protocol.object("on", true), 0);
                }
            }
            default -> peer.nextStep(schedule.later(RETRY_SECONDS, () -> renew(id)));
        }
        peer.link = now;
        List<CallView.Member> members = new ArrayList<>();
        for (CallView.Member member : view.members) {
            members.add(!member.id().equals(id) ? member : new CallView.Member(id, member.name(), member.device(), member.rank(), member.joined(),
                    member.muted(), member.camera(), member.away(), now));
        }
        view.members = members;
        show();
    }

    /** A connection that says nothing for too long counts as failed: a lost signal leaves both sides waiting. */
    private void awaitLink(String id, Peer peer) {
        peer.link = LinkState.CONNECTING;
        peer.nextStep(schedule.later(CONNECT_SECONDS, () -> peerLink(id, peer.gen, LinkState.FAILED)));
    }

    private void renew(String id) {
        Peer peer = peers.get(id);
        if (peer == null) {
            return;
        }
        if (peer.offer) {
            offerAgain(id, peer);
        } else {
            toPeer(id, "renew", new JSONObject(), peer.gen);
            awaitLink(id, peer);
        }
    }

    private void offerAgain(String id, Peer peer) {
        peer.gen++;
        awaitLink(id, peer);
        media.removePeer(id);
        media.addPeer(id, true, peer.gen);
    }

    // The connection to the host

    void offline(String device) {
        if (!device.equals(view.host) || view.state == State.IDLE) {
            return;
        }
        if (view.state == State.RINGING) {
            finish("missed");
        } else if (!view.reconnecting) {
            stopTimer();
            timer = schedule.later(CallHost.AWAY_SECONDS, () -> finish("lost"));
            view.reconnecting = true;
            show();
        }
    }

    void online(String device) {
        if (device.equals(view.host) && view.reconnecting) {
            stopTimer();
            rev = 0;
            view.reconnecting = false;
            show();
            tellHost("call.rejoin");
            tellSelf();
        }
    }

    private void stopTimer() {
        if (timer != null) {
            timer.cancel();
            timer = null;
        }
    }

    private void finish(String reason) {
        stopTimer();
        for (String peer : new ArrayList<>(peers.keySet())) {
            dropPeer(peer);
        }
        if (view.state == State.ACTIVE) {
            media.end();
        }
        called = Set.of();
        asked.clear();
        audience = null;
        CallView last = view;
        view = new CallView();
        view.ended = reason;
        view.withName = last.withName;
        view.group = last.group;
        view.call = last.call;
        view.host = last.host;
        view.video = last.video;
        show();
    }
}
