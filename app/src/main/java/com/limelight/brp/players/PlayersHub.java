package com.limelight.brp.players;

import android.Manifest;
import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import com.limelight.LimeLog;
import com.limelight.R;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The one session of the app and what its screens share. Main thread only.
 *
 * The phone listens while Big Remote Play is on screen, during a call, while an
 * invitation made here can be used, or always when the person chose to stay reachable;
 * whenever that goes on behind other apps, a notification says so.
 */
@TargetApi(26)
public final class PlayersHub implements Players.Window {
    /** Time to come back from another app before the connections close. */
    private static final long LINGER_MS = 30_000;
    private static final long NETWORK_SETTLES_MS = 2_000;

    /** What a screen wants to hear; each call says that something changed, and the hub holds it. */
    public interface Listener {
        default void overviewChanged() {
        }

        default void conversationChanged(String conversation) {
        }

        default void callChanged(CallView before) {
        }

        default void speakingChanged() {
        }

        default void pictureChanged(String device, String kind) {
        }

        /** Something the person must know, in words. */
        default void told(String text) {
        }

        /** What {@code text} said is over. */
        default void past(String text) {
        }
    }

    public record Asked(Link.PairRequest request, String code) {
    }

    interface Consent {
        void answered(boolean granted, Intent screen);
    }

    @SuppressLint("StaticFieldLeak") // the application's context
    private static PlayersHub hub;

    public final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SharedPreferences saved;
    private final PlayersNotices notices;
    private final CallAudio audio;
    private final Networks networks = new Networks();
    private final List<Listener> listeners = new ArrayList<>();
    private final Map<String, Picture> pictures = new HashMap<>();
    private final Map<String, Asked> requests = new LinkedHashMap<>();
    /** What was typed and not sent, by conversation: its page goes away with the session. */
    private final Map<String, String> drafts = new HashMap<>();
    private Players players;
    private Overview overview = Overview.empty(Overview.State.OFF);
    private CallView call = new CallView();
    private Set<String> speaking = Set.of();
    /** A screen that began before the hub is not here, and its end must not hide another. */
    private final Set<Activity> started = new HashSet<>();
    private boolean streaming;
    private long inviteUntil;
    private String looking = "";
    /** The last conversation without room for a message, and what was said of it: names change, and two people may share one. */
    private String withoutRoom = "", saidOfRoom = "";
    private Consent consent;
    private Intent screenConsent;

    /** Whether this Android can run it at all. */
    public static boolean supported() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.O;
    }

    public static PlayersHub get(Context context) {
        if (hub == null) {
            hub = new PlayersHub((Application) context.getApplicationContext());
        }
        return hub;
    }

    private PlayersHub(Application application) {
        context = application;
        saved = application.getSharedPreferences("players", Context.MODE_PRIVATE);
        notices = new PlayersNotices(this);
        audio = new CallAudio(this);
        application.registerActivityLifecycleCallbacks(new Screens());
    }

    // What the person chose

    public boolean enabled() {
        return saved.getBoolean("enabled", false);
    }

    public String name() {
        String name = saved.getString("name", "");
        if (name.isEmpty()) {
            name = Protocol.cleanName(deviceName());
        }
        return name.isEmpty() ? "Android" : name;
    }

    private String deviceName() {
        String name = Settings.Global.getString(context.getContentResolver(), Settings.Global.DEVICE_NAME);
        return Protocol.cleanName(name == null || name.isEmpty() ? Build.MODEL : name);
    }

    public boolean discoverable() {
        return saved.getBoolean("discoverable", true);
    }

    public int keepDays() {
        return saved.getInt("keep_days", 0);
    }

    public boolean previews() {
        return saved.getBoolean("previews", false);
    }

    public boolean quietInGame() {
        return saved.getBoolean("quiet_in_game", true);
    }

    public boolean reachable() {
        return saved.getBoolean("reachable", false);
    }

    public boolean pushToTalk() {
        return saved.getBoolean("push_to_talk", false);
    }

    public int volume() {
        return saved.getInt("volume", 100);
    }

    public void setName(String name) {
        saved.edit().putString("name", Protocol.cleanName(name)).apply();
        profileChanged();
    }

    public void setDiscoverable(boolean on) {
        saved.edit().putBoolean("discoverable", on).apply();
        profileChanged();
    }

    /** Counts from {@link #profileChanged} on: a wrong choice would delete messages at once. */
    public void setKeepDays(int days) {
        saved.edit().putInt("keep_days", days).apply();
    }

    public void setPreviews(boolean on) {
        saved.edit().putBoolean("previews", on).apply();
    }

    public void setQuietInGame(boolean on) {
        saved.edit().putBoolean("quiet_in_game", on).apply();
    }

    public void setReachable(boolean on) {
        saved.edit().putBoolean("reachable", on).apply();
        settle();
    }

    public void setPushToTalk(boolean on) {
        saved.edit().putBoolean("push_to_talk", on).apply();
        if (on && call.state == CallView.State.ACTIVE) {
            players.setMuted(true); // turned off, the microphone waits for the person to open it
        }
    }

    public void setVolume(int percent) {
        saved.edit().putInt("volume", percent).apply();
        if (players != null && !audio.interrupted()) {
            players.setVoiceVolume(percent / 100.0);
        }
    }

    void profileChanged() {
        if (players != null) {
            players.setProfile(profile());
        }
    }

    private Players.Profile profile() {
        return new Players.Profile(name(), deviceName(), keepDays(), discoverable());
    }

    // Turning on and off

    public void turnOn(String name) {
        SharedPreferences.Editor edit = saved.edit().putBoolean("enabled", true);
        if (name != null) {
            edit.putString("name", Protocol.cleanName(name));
        }
        edit.apply();
        settle();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
            ask(Manifest.permission.POST_NOTIFICATIONS, (granted, screen) -> settle());
        }
    }

    public void turnOff() {
        saved.edit().putBoolean("enabled", false).apply();
        settle();
    }

    /** After a failure. */
    public void tryAgain() {
        close();
        settle();
    }

    /** Without the players and conversations of a damaged file, which stays beside the new one. */
    void startOver() {
        close();
        Store.setAside(Players.file(context));
        settle();
    }

    private boolean onScreen() {
        return !started.isEmpty();
    }

    private boolean inviting() {
        return inviteUntil > System.currentTimeMillis();
    }

    private final Runnable lingered = this::settleNow;

    /** Starts or stops listening, and says in a notification what goes on behind other apps. */
    private void settle() {
        main.removeCallbacks(lingered);
        if (enabled() && players != null && !onScreen() && !wantedBehind()) {
            main.postDelayed(lingered, LINGER_MS);
            keepAlive(); // the microphone and the notification of a call end with it
        } else {
            settleNow();
        }
    }

    private boolean wantedBehind() {
        return call.state != CallView.State.IDLE || inviting() || reachable();
    }

    private void settleNow() {
        boolean wanted = supported() && enabled() && (onScreen() || wantedBehind());
        if (wanted && players == null) {
            players = new Players(context, this, main::post, profile());
            players.setPlaying(streaming);
            players.setVoiceVolume(volume() / 100.0);
            players.start();
            NetworkRequest any = new NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build();
            context.getSystemService(ConnectivityManager.class).registerNetworkCallback(any, networks, main);
        } else if (!wanted && players != null) {
            close();
        }
        keepAlive();
    }

    private void close() {
        if (players != null) {
            players.stop();
            players = null;
            context.getSystemService(ConnectivityManager.class).unregisterNetworkCallback(networks);
        }
        inviteUntil = 0;
        screenConsent = null;
        for (String conversation : overview.last().keySet()) {
            notices.withdraw(conversation);
        }
        requests.clear();
        pictures.clear();
        speaking = Set.of();
        CallView before = call;
        call = new CallView();
        overview = Overview.empty(Overview.State.OFF);
        audio.follow(call);
        notices.call(call);
        each(listener -> listener.callChanged(before));
        each(Listener::overviewChanged);
        keepAlive();
    }

    /** The foreground service exists exactly while something must go on without a screen of the app. */
    private void keepAlive() {
        int types = 0;
        if (players != null) {
            if (call.state == CallView.State.CALLING || call.state == CallView.State.ACTIVE) {
                types = PlayersCallService.CALL;
                if (granted(Manifest.permission.RECORD_AUDIO)) {
                    types |= PlayersCallService.MICROPHONE;
                }
                if (screenConsent != null || pictures.containsKey(key("", Picture.SCREEN))) {
                    types |= PlayersCallService.SCREEN;
                }
            } else if (reachable() || inviting()) {
                types = PlayersCallService.REACHABLE;
            }
        }
        PlayersCallService.hold(this, types, onScreen());
    }

    /** The service runs with {@code types} from now on. */
    void serviceHolds(int types) {
        if (screenConsent != null && (types & PlayersCallService.SCREEN) != 0) {
            Intent used = screenConsent;
            screenConsent = null; // Android accepts it once
            players.openScreen(used);
        }
    }

    /** Android refused to let the service run: what needs it ends, the rest goes on. */
    void serviceRefused() {
        if (screenConsent != null) {
            screenConsent = null;
            tell(R.string.players_screen_failed);
        }
    }

    /** From the notification: the person no longer wants to be reached behind other apps. */
    void stopBeingReachable() {
        saved.edit().putBoolean("reachable", false).apply();
        inviteUntil = 0;
        settle();
        each(Listener::overviewChanged);
    }

    // What the screens read

    public Players players() {
        return players;
    }

    public Overview overview() {
        return overview;
    }

    public CallView call() {
        return call;
    }

    public Set<String> speaking() {
        return speaking;
    }

    public Picture picture(String device, String kind) {
        return pictures.get(key(device, kind));
    }

    public Collection<Asked> requests() {
        return requests.values();
    }

    public CallAudio audio() {
        return audio;
    }

    PlayersNotices notices() {
        return notices;
    }

    public void add(Listener listener) {
        listeners.add(listener);
    }

    public void remove(Listener listener) {
        listeners.remove(listener);
    }

    private interface Said {
        void to(Listener listener);
    }

    private void each(Said said) {
        for (Listener listener : new ArrayList<>(listeners)) {
            said.to(listener);
        }
    }

    void tell(int text) {
        String words = context.getString(text);
        each(listener -> listener.told(words));
    }

    void past(int text) {
        String words = context.getString(text);
        each(listener -> listener.past(words));
    }

    /** A headset came or went: the pages offer what there is. */
    void outputsChanged() {
        each(Listener::overviewChanged);
    }

    private static String key(String device, String kind) {
        return kind + ":" + device;
    }

    String draft(String conversation) {
        return drafts.getOrDefault(conversation, "");
    }

    void keepDraft(String conversation, String text) {
        if (text.isEmpty()) {
            drafts.remove(conversation);
        } else {
            drafts.put(conversation, text);
        }
    }

    /** The conversation in front of the person, "" for none. */
    public void lookAt(String conversation) {
        looking = conversation;
        seen();
    }

    private void seen() {
        if (!looking.isEmpty() && onScreen() && players != null) {
            notices.withdraw(looking);
            if (overview.unread().getOrDefault(looking, 0) > 0) {
                players.markSeen(looking);
            }
        }
    }

    public void setStreaming(boolean streaming) {
        this.streaming = streaming;
        if (players != null) {
            players.setPlaying(streaming);
        }
    }

    boolean streaming() {
        return streaming;
    }

    // Invitations

    /** Null without a network others can reach. */
    public void invite(Players.Answer<Protocol.Invite> answer) {
        if (players != null) {
            players.invite(invite -> {
                if (invite != null) {
                    // The person sends it through another app: it must still be answered meanwhile.
                    inviteUntil = invite.expires() * 1000;
                    main.postDelayed(this::settle, Players.INVITE_SECONDS * 1000L + 1000);
                }
                answer.with(invite);
            });
        }
    }

    public void revoke(String invite) {
        inviteUntil = 0;
        if (players != null) {
            players.revoke(invite);
        }
        settle();
    }

    public void answerPair(String device, boolean accept) {
        if (requests.remove(device) != null && players != null) {
            players.answerPair(device, accept);
            if (accept) {
                inviteUntil = 0;
            }
            notices.withdrawRequest();
            each(Listener::overviewChanged);
            settle();
        }
    }

    // The call

    public void startCall(String conversation, boolean video) {
        withMicrophone(() -> {
            if (overview.group(conversation) != null) {
                players.callGroup(conversation, video);
            } else {
                players.call(conversation, video);
            }
            if (pushToTalk() || !granted(Manifest.permission.RECORD_AUDIO)) {
                players.setMuted(true);
            }
        });
    }

    public void answerCall(boolean microphone) {
        if (!microphone) {
            players.acceptCall(false);
            return;
        }
        withMicrophone(() -> players.acceptCall(!pushToTalk() && granted(Manifest.permission.RECORD_AUDIO)));
    }

    /** Asks for the microphone the first time. Without it the call goes on, muted. */
    private void withMicrophone(Runnable work) {
        if (granted(Manifest.permission.RECORD_AUDIO)) {
            work.run();
            return;
        }
        ask(Manifest.permission.RECORD_AUDIO, (granted, screen) -> {
            if (players != null) {
                work.run();
            }
        });
    }

    public void setMuted(boolean muted) {
        if (call.state != CallView.State.ACTIVE) {
            return;
        }
        if (!muted && audio.interrupted()) {
            tell(R.string.players_sound_taken);
            return;
        }
        if (muted || granted(Manifest.permission.RECORD_AUDIO)) {
            players.setMuted(muted);
            return;
        }
        ask(Manifest.permission.RECORD_AUDIO, (granted, screen) -> {
            if (granted) {
                keepAlive();
                setMuted(pushToTalk());
            } else {
                tell(R.string.players_microphone_denied);
            }
        });
    }

    public void setCamera(boolean on) {
        if (call.state != CallView.State.ACTIVE) {
            return;
        }
        if (!on || granted(Manifest.permission.CAMERA)) {
            players.setCamera(on);
            return;
        }
        ask(Manifest.permission.CAMERA, (granted, screen) -> {
            if (granted) {
                setCamera(true);
            } else {
                tell(R.string.players_camera_denied);
            }
        });
    }

    /** The camera for a moment, to read an invitation. */
    void withCamera(Players.Answer<Boolean> answer) {
        if (granted(Manifest.permission.CAMERA)) {
            answer.with(true);
        } else {
            ask(Manifest.permission.CAMERA, (granted, screen) -> answer.with(granted));
        }
    }

    /** Android asks which app or whether the whole screen; the picture then arrives for this person only. */
    public void chooseScreen() {
        ask(null, (granted, screen) -> {
            if (granted && call.state == CallView.State.ACTIVE) {
                screenConsent = screen;
                keepAlive();
            }
        });
    }

    public void stopScreen() {
        screenConsent = null;
        if (players != null) {
            players.stopPresenting();
        }
    }

    boolean granted(String permission) {
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    /** One question at a time; {@code permission} null asks for the screen. */
    private void ask(String permission, Consent answered) {
        consent = answered;
        context.startActivity(new Intent(context, PlayersConsentActivity.class).putExtra(PlayersConsentActivity.PERMISSION, permission)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_USER_ACTION | Intent.FLAG_ACTIVITY_NO_ANIMATION));
    }

    void consented(boolean granted, Intent screen) {
        Consent asked = consent;
        consent = null;
        if (asked != null) {
            asked.answered(granted, screen);
        }
    }

    // Players.Window

    @Override
    public void overviewChanged(Overview overview) {
        if (players == null) {
            return;
        }
        this.overview = overview;
        seen();
        each(Listener::overviewChanged);
    }

    @Override
    public void conversationChanged(String conversation) {
        if (players != null) {
            each(listener -> listener.conversationChanged(conversation));
        }
    }

    @Override
    public void messageArrived(ChatMessage message) {
        String conversation = message.conversation();
        if (players == null || conversation.equals(looking) && onScreen() || overview.quiet().contains(conversation) || streaming && quietInGame()) {
            return;
        }
        notices.message(message, overview.nameOf(conversation), previews());
    }

    @Override
    public void callChanged(CallView view) {
        if (players == null) {
            return;
        }
        CallView before = call;
        call = view;
        audio.follow(view);
        if (view.state == CallView.State.ACTIVE && before.state == CallView.State.CALLING && view.video && onScreen()) {
            setCamera(true); // who called with the camera chose it; who answers turns on their own
        }
        if (view.state == CallView.State.IDLE) {
            screenConsent = null;
            int ended = PlayersWords.callEnded(view.ended);
            if (before.state == CallView.State.RINGING && (view.ended.equals("missed") || view.ended.equals("cancelled"))) {
                String missed = context.getString(R.string.players_missed, before.withName);
                each(listener -> listener.told(missed));
                if (!onScreen()) {
                    notices.missed(missed, before.group.isEmpty() ? before.host : before.group);
                }
            } else if (before.state != CallView.State.IDLE && ended != 0) {
                tell(ended);
            }
        }
        notices.call(view);
        settle();
        each(listener -> listener.callChanged(before));
    }

    @Override
    public void speakingChanged(Set<String> speaking) {
        if (players != null) {
            this.speaking = speaking;
            each(Listener::speakingChanged);
        }
    }

    @Override
    public void pictureChanged(String device, String kind, Picture picture) {
        if (players == null) {
            return;
        }
        if (picture == null) {
            pictures.remove(key(device, kind));
        } else {
            pictures.put(key(device, kind), picture);
        }
        if (device.isEmpty() && kind.equals(Picture.SCREEN)) {
            keepAlive();
        }
        each(listener -> listener.pictureChanged(device, kind));
    }

    @Override
    public void sourceEnded(String kind, String reason) {
        if (players != null) {
            tell(PlayersWords.sourceProblem(kind, reason));
        }
    }

    @Override
    public void storageFailed() {
        tell(R.string.players_storage_failed);
    }

    @Override
    public void noRoom(String conversation) {
        String words = context.getString(R.string.players_no_room, overview.nameOf(conversation));
        withoutRoom = conversation;
        saidOfRoom = words;
        each(listener -> listener.told(words));
    }

    /** What was said of an earlier attempt to write there is over. */
    void noRoomOver(String conversation) {
        if (conversation.equals(withoutRoom)) {
            each(listener -> listener.past(saidOfRoom));
        }
    }

    @Override
    public void pairAsked(Link.PairRequest request, String code) {
        requests.put(request.id(), new Asked(request, code));
        if (!onScreen() || streaming) {
            notices.request(request.name());
        }
        each(Listener::overviewChanged);
    }

    @Override
    public void pairGone(String device) {
        if (requests.remove(device) != null) {
            notices.withdrawRequest();
            each(Listener::overviewChanged);
        }
    }

    // What Android tells

    private final class Screens implements Application.ActivityLifecycleCallbacks {
        @Override
        public void onActivityStarted(Activity activity) {
            started.add(activity);
            settle();
            seen();
        }

        @Override
        public void onActivityStopped(Activity activity) {
            if (!started.remove(activity)) {
                return;
            }
            if (!onScreen() && call.camera && !activity.isChangingConfigurations()) {
                players.setCamera(false); // nobody films this person behind another app
            }
            settle();
        }

        @Override
        public void onActivityCreated(Activity activity, Bundle state) {
        }

        @Override
        public void onActivityResumed(Activity activity) {
        }

        @Override
        public void onActivityPaused(Activity activity) {
        }

        @Override
        public void onActivitySaveInstanceState(Activity activity, Bundle state) {
        }

        @Override
        public void onActivityDestroyed(Activity activity) {
        }
    }

    private final class Networks extends ConnectivityManager.NetworkCallback {
        private final Runnable settled = () -> {
            if (players != null) {
                LimeLog.info("Players: the networks changed");
                players.networkChanged();
            }
        };

        private void changed() {
            main.removeCallbacks(settled);
            main.postDelayed(settled, NETWORK_SETTLES_MS);
        }

        @Override
        public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
            changed();
        }

        @Override
        public void onLost(Network network) {
            changed();
        }
    }
}
