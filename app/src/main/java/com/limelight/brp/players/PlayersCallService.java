package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.app.ForegroundServiceStartNotAllowedException;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import com.limelight.LimeLog;

/** Keeps a call, or being reachable, alive behind other apps, always with its notification. */
@TargetApi(26)
public final class PlayersCallService extends Service {
    static final int CALL = 1, MICROPHONE = 2, SCREEN = 4, REACHABLE = 8;
    static final String ACTION_MUTE = "mute", ACTION_LEAVE = "leave", ACTION_DECLINE = "decline",
            ACTION_STOP_PRESENTING = "stop-presenting", ACTION_UNREACHABLE = "unreachable";
    private static final String HOLD = "hold";

    private static int held;
    private static boolean starting;
    private static PlayersCallService running;

    private PowerManager.WakeLock awake;

    /** {@code types} 0 ends it. Android lets it start, or take the microphone, only while the app is on screen. */
    static void hold(PlayersHub hub, int types, boolean onScreen) {
        if (types == held) {
            return;
        }
        boolean mayStart = onScreen || Build.VERSION.SDK_INT < Build.VERSION_CODES.S;
        if (running == null && !starting && types != 0 && !mayStart) {
            return; // tried again when the app is back on screen
        }
        held = types;
        if (running != null) {
            if (types == 0) {
                running.leave();
            } else {
                running.enter(hub);
            }
        } else if (!starting && types != 0) {
            starting = true;
            hub.context.startForegroundService(new Intent(hub.context, PlayersCallService.class).setAction(HOLD));
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        PlayersHub hub = PlayersHub.get(this);
        String action = intent != null ? intent.getAction() : null;
        if (HOLD.equals(action)) {
            starting = false;
            running = this;
            enter(hub); // promised to Android, even when the call ended meanwhile
        } else if (action != null && hub.players() != null) {
            switch (action) {
                case ACTION_MUTE -> hub.setMuted(!hub.call().muted);
                case ACTION_LEAVE -> hub.players().leaveCall();
                case ACTION_DECLINE -> hub.players().declineCall();
                case ACTION_STOP_PRESENTING -> hub.stopScreen();
                case ACTION_UNREACHABLE -> hub.stopBeingReachable();
                default -> {
                }
            }
        }
        if (held == 0) {
            leave();
        }
        return START_NOT_STICKY;
    }

    private void enter(PlayersHub hub) {
        int types = held != 0 ? held : REACHABLE;
        if (!foreground(hub, types)) {
            // The microphone or the screen may not be used from here now: the call goes on by listening.
            types &= ~(MICROPHONE | SCREEN);
            held = types; // asked for again when the app is back on screen
            hub.serviceRefused();
            if (!foreground(hub, types)) {
                held = 0;
                leave();
                return;
            }
        }
        if ((types & CALL) != 0 && awake == null) {
            awake = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BigRemotePlay:call");
            awake.acquire(12 * 60 * 60 * 1000L);
        } else if ((types & CALL) == 0) {
            sleep();
        }
        hub.serviceHolds(types);
    }

    /** False when Android does not allow it from here now. */
    private boolean foreground(PlayersHub hub, int types) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(PlayersNotices.SERVICE, hub.notices().service());
            return true;
        }
        int android = 0;
        if ((types & CALL) != 0) {
            android |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
        }
        if ((types & MICROPHONE) != 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
        }
        if ((types & SCREEN) != 0) {
            android |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
        }
        if ((types & REACHABLE) != 0) {
            android |= ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING;
        }
        try {
            startForeground(PlayersNotices.SERVICE, hub.notices().service(), android);
            return true;
        } catch (SecurityException e) {
            LimeLog.warning("Players: the call's service was limited: " + e.getMessage());
        } catch (IllegalStateException e) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !(e instanceof ForegroundServiceStartNotAllowedException)) {
                throw e;
            }
            LimeLog.warning("Players: Android does not let the call's service run now");
        }
        return false;
    }

    private void leave() {
        running = null;
        sleep();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void sleep() {
        if (awake != null) {
            awake.release();
            awake = null;
        }
    }

    /** The app was swiped away: that ends a call, and only a chosen "stay reachable" outlives it. */
    @Override
    public void onTaskRemoved(Intent root) {
        PlayersHub hub = PlayersHub.get(this);
        if (hub.players() != null && hub.call().state != CallView.State.IDLE) {
            hub.players().leaveCall();
        }
    }

    @Override
    public void onDestroy() {
        if (running == this) {
            running = null;
            held = 0;
        }
        sleep();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
