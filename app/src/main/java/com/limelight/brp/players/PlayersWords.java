package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.content.Context;
import android.media.AudioDeviceInfo;

import com.limelight.R;

/** What the screens say about a player, a message or a call. No views. */
@TargetApi(26)
public final class PlayersWords {
    private PlayersWords() {
    }

    public static int presence(Overview.PlayerView view) {
        if (view.player().blocked()) {
            return R.string.players_blocked;
        }
        if (view.online()) {
            return R.string.players_online;
        }
        return switch (view.problem()) {
            case "no-route" -> R.string.players_no_route;
            case "removed" -> R.string.players_removed_you;
            case "version" -> R.string.players_needs_update;
            default -> R.string.players_offline;
        };
    }

    public static int messageState(ChatMessage message) {
        return switch (message.state()) {
            case Store.WAITING -> R.string.players_waiting;
            case Store.SENT, Store.PARTLY, Store.MISSED -> R.string.players_sent;
            case Store.DELIVERED -> R.string.players_delivered;
            default -> R.string.players_not_sent;
        };
    }

    public static int pairProblem(String reason) {
        return switch (reason) {
            case "damaged" -> R.string.players_invite_damaged;
            case "newer" -> R.string.players_invite_newer;
            case "version" -> R.string.players_invite_version;
            case "own" -> R.string.players_invite_own;
            case "unknown" -> R.string.players_invite_unknown;
            case "used" -> R.string.players_invite_used;
            case "expired" -> R.string.players_invite_expired;
            case "declined" -> R.string.players_invite_declined;
            case "busy" -> R.string.players_invite_busy;
            case "unsaved" -> R.string.players_storage_failed;
            default -> R.string.players_invite_unreachable;
        };
    }

    /** Why a call ended, 0 when nobody has to be told. */
    static int callEnded(String reason) {
        return switch (reason) {
            case "declined" -> R.string.players_ended_declined;
            case "missed" -> R.string.players_ended_missed;
            case "busy" -> R.string.players_ended_busy;
            case "unreachable" -> R.string.players_ended_unreachable;
            case "elsewhere" -> R.string.players_ended_elsewhere;
            case "removed" -> R.string.players_ended_removed;
            case "full" -> R.string.players_ended_full;
            case "ended", "unknown" -> R.string.players_call_over;
            case "lost" -> R.string.players_ended_lost;
            default -> 0;
        };
    }

    static int sourceProblem(String kind, String reason) {
        if (reason.equals("call-over")) {
            return R.string.players_call_over;
        }
        return switch (kind) {
            case Picture.CAMERA -> reason.equals("missing") ? R.string.players_no_camera : R.string.players_camera_failed;
            case Picture.SCREEN -> reason.equals("failed") ? R.string.players_screen_failed : R.string.players_screen_closed;
            case "speaker" -> R.string.players_speaker_failed;
            default -> R.string.players_microphone_failed;
        };
    }

    public static String callState(Context context, CallView view) {
        if (view.state == CallView.State.CALLING) {
            return context.getString(R.string.players_calling);
        }
        if (view.state == CallView.State.RINGING) {
            return context.getString(R.string.players_is_calling);
        }
        if (view.reconnecting) {
            return context.getString(R.string.players_reconnecting);
        }
        int joined = view.joinedCount();
        return joined == 1 ? context.getString(R.string.players_waiting_for_others)
                : context.getResources().getQuantityString(R.plurals.players_in_the_call, joined, joined);
    }

    public static int output(int type) {
        return switch (type) {
            case AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> R.string.players_output_bluetooth;
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> R.string.players_output_speaker;
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> R.string.players_output_earpiece;
            default -> R.string.players_output_headset;
        };
    }
}
