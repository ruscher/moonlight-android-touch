package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.RingtoneManager;

import com.limelight.R;

/** The notifications: a call that rings or goes on, a message, someone who uses an invitation. */
@TargetApi(26)
final class PlayersNotices {
    static final int SERVICE = 7100;
    private static final int RINGING = 7101, REQUEST = 7102, MESSAGE = 7103, SUMMARY = 7104;
    private static final String CALLS = "players-calls", ONGOING = "players-ongoing", MESSAGES = "players-messages";

    private final PlayersHub hub;
    private final Context context;
    private final NotificationManager manager;
    private String rings = "";

    PlayersNotices(PlayersHub hub) {
        this.hub = hub;
        this.context = hub.context;
        this.manager = context.getSystemService(NotificationManager.class);
    }

    /** Again before each use: the names follow the language of the phone. */
    private Notification.Builder builder(String channel) {
        NotificationChannel calls = new NotificationChannel(CALLS, context.getString(R.string.players_channel_calls), NotificationManager.IMPORTANCE_HIGH);
        calls.setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build());
        calls.enableVibration(true);
        manager.createNotificationChannel(calls);
        manager.createNotificationChannel(new NotificationChannel(ONGOING, context.getString(R.string.players_channel_ongoing), NotificationManager.IMPORTANCE_LOW));
        manager.createNotificationChannel(new NotificationChannel(MESSAGES, context.getString(R.string.players_channel_messages), NotificationManager.IMPORTANCE_DEFAULT));
        return new Notification.Builder(context, channel).setSmallIcon(R.drawable.ic_players).setColor(context.getColor(R.color.brp_primary));
    }

    private PendingIntent open(String conversation, String action, int code) {
        Intent intent = new Intent(context, PlayersActivity.class).setAction(action).putExtra(PlayersActivity.CONVERSATION, conversation)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(context, code, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification.Action action(int words, String action) {
        Intent intent = new Intent(context, PlayersCallService.class).setAction(action);
        PendingIntent pending = PendingIntent.getService(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(null, context.getString(words), pending).build();
    }

    /** What the service shows while it runs. */
    Notification service() {
        CallView call = hub.call();
        Notification.Builder builder = builder(ONGOING).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false);
        if (call.state == CallView.State.IDLE || call.state == CallView.State.RINGING) {
            return builder.setContentTitle(context.getString(R.string.players_reachable_now)).setContentText(context.getString(R.string.players_reachable_text))
                    .setContentIntent(open("", Intent.ACTION_VIEW, 0)).addAction(action(R.string.players_reachable_stop, PlayersCallService.ACTION_UNREACHABLE)).build();
        }
        builder.setCategory(Notification.CATEGORY_CALL).setContentTitle(call.withName)
                .setContentText(call.presenting ? context.getString(R.string.players_presenting_notice) : PlayersWords.callState(context, call))
                .setContentIntent(open("", PlayersActivity.ACTION_CALL, 1));
        if (call.state == CallView.State.ACTIVE) {
            builder.addAction(action(call.muted ? R.string.players_unmute : R.string.players_mute, PlayersCallService.ACTION_MUTE));
        }
        if (call.presenting) {
            builder.addAction(action(R.string.players_stop_presenting, PlayersCallService.ACTION_STOP_PRESENTING));
        }
        return builder.addAction(action(call.state == CallView.State.ACTIVE ? R.string.players_leave_call : R.string.players_cancel, PlayersCallService.ACTION_LEAVE)).build();
    }

    /** Follows the call. During a stream the ring is on the stream itself, without a sound over the game. */
    void call(CallView call) {
        if (call.state != CallView.State.RINGING || hub.streaming()) {
            manager.cancel(RINGING);
            rings = "";
        } else if (!rings.equals(call.call)) { // said again, Android takes it away from over the other apps
            rings = call.call;
            String conversation = call.group.isEmpty() ? call.host : call.group;
            Notification ring = builder(CALLS).setCategory(Notification.CATEGORY_CALL).setOngoing(true).setOnlyAlertOnce(true)
                    .setContentTitle(call.withName).setContentText(context.getString(R.string.players_is_calling))
                    .setContentIntent(open(conversation, PlayersActivity.ACTION_CALL, 1))
                    .addAction(action(R.string.players_decline, PlayersCallService.ACTION_DECLINE))
                    // Answering opens the app: Android gives the microphone only to what is on screen.
                    .addAction(new Notification.Action.Builder(null, context.getString(R.string.players_answer), open(conversation, PlayersActivity.ACTION_ANSWER, 2)).build())
                    .build();
            ring.flags |= Notification.FLAG_INSISTENT;
            manager.notify(RINGING, ring);
        }
        if (call.state == CallView.State.CALLING || call.state == CallView.State.ACTIVE) {
            for (android.service.notification.StatusBarNotification shown : manager.getActiveNotifications()) {
                if (shown.getId() == SERVICE) {
                    manager.notify(SERVICE, service());
                }
            }
        }
    }

    void message(ChatMessage message, String conversationName, boolean preview) {
        String title = message.authorName().equals(conversationName) || conversationName.isEmpty()
                ? message.authorName() : context.getString(R.string.players_author_in_group, message.authorName(), conversationName);
        // Nobody else at this phone reads the message unless the person asked for that.
        String text = preview ? message.text() : context.getString(R.string.players_new_message);
        manager.notify(message.conversation(), MESSAGE, builder(MESSAGES).setGroup(MESSAGES).setCategory(Notification.CATEGORY_MESSAGE).setAutoCancel(true)
                .setContentTitle(title).setContentText(text).setWhen(message.stored()).setShowWhen(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(open(message.conversation(), Intent.ACTION_VIEW, message.conversation().hashCode())).build());
        summarize();
    }

    /**
     * Messages are one bundle with a summary of ours. Without it Android makes its own bundle of everything
     * the app shows, an incoming call too, and a call inside a bundle neither rings nor shows over other apps.
     */
    private void summarize() {
        manager.notify(SUMMARY, builder(MESSAGES).setGroup(MESSAGES).setGroupSummary(true).setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
                .setAutoCancel(true).setContentTitle(context.getString(R.string.players_title)).setContentText(context.getString(R.string.players_messages))
                .setContentIntent(open("", Intent.ACTION_VIEW, 0)).build());
    }

    void missed(String words, String conversation) {
        manager.notify(conversation, MESSAGE, builder(MESSAGES).setGroup(MESSAGES).setCategory(Notification.CATEGORY_MISSED_CALL).setAutoCancel(true)
                .setContentTitle(words).setContentIntent(open(conversation, Intent.ACTION_VIEW, conversation.hashCode())).build());
        summarize();
    }

    void withdraw(String conversation) {
        cancel(conversation, MESSAGE);
    }

    private void cancel(String tag, int id) {
        manager.cancel(tag, id);
        for (android.service.notification.StatusBarNotification shown : manager.getActiveNotifications()) {
            boolean gone = shown.getId() == id && java.util.Objects.equals(shown.getTag(), tag);
            if (!gone && (shown.getId() == REQUEST || shown.getId() == MESSAGE)) {
                return;
            }
        }
        manager.cancel(SUMMARY);
    }

    void request(String name) {
        manager.notify(REQUEST, builder(MESSAGES).setGroup(MESSAGES).setAutoCancel(true).setContentTitle(context.getString(R.string.players_wants_to_connect, name))
                .setContentText(context.getString(R.string.players_check_digits)).setContentIntent(open("", Intent.ACTION_VIEW, 0)).build());
        summarize();
    }

    void withdrawRequest() {
        cancel(null, REQUEST);
    }
}
