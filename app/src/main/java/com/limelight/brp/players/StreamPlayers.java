package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.view.ContextThemeWrapper;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.limelight.R;

/**
 * Players over a game: a small pill with the microphone and who speaks, a banner when
 * someone calls, and the panel, which one tap on the game closes. While the panel is
 * open nothing typed or touched reaches the computer.
 */
@TargetApi(26)
public final class StreamPlayers implements PlayersHub.Listener, PlayersView.Host {
    public interface Stream {
        /** Releases everything held on the computer and keeps input here. */
        void suspendInput();

        void resumeInput();

        /** The call or the messages changed. */
        void playersChanged();
    }

    private static final int PANEL_DP = 380;

    private final Activity activity;
    private final FrameLayout parent;
    private final Stream stream;
    private final PlayersHub hub;
    private Context dark;
    private FrameLayout scrim;
    private PlayersView panel;
    private LinearLayout pill, banner;
    private ImageButton mute;
    private TextView words, caller;
    private boolean open, visible;
    private int softInput;

    public StreamPlayers(Activity activity, FrameLayout parent, Stream stream) {
        this.activity = activity;
        this.parent = parent;
        this.stream = stream;
        this.hub = PlayersHub.get(activity);
        build();
        hub.add(this);
        hub.setStreaming(true);
    }

    /** The stream is over; a call goes on. */
    public void end() {
        closeNow();
        hub.remove(this);
        hub.setStreaming(false);
        parent.removeView(pill);
        parent.removeView(banner);
    }

    private void build() {
        Configuration night = new Configuration();
        night.uiMode = Configuration.UI_MODE_NIGHT_YES;
        ContextThemeWrapper wrapper = new ContextThemeWrapper(activity, R.style.AppTheme);
        wrapper.applyOverrideConfiguration(night);
        dark = wrapper;

        pill = Look.line(dark);
        pill.setBackground(Look.filled(dark, R.color.brp_window, 24));
        pill.setAlpha(0.88f);
        mute = Look.icon(dark, R.drawable.ic_microphone, R.string.players_mute, view -> hub.setMuted(!hub.call().muted));
        mute.setFocusable(false); // the controller goes on playing
        pill.addView(mute);
        words = Look.oneLine(Look.text(dark, "", 14, R.color.brp_text));
        words.setMaxWidth(Look.dp(dark, 180));
        words.setMinHeight(Look.dp(dark, 48));
        words.setGravity(Gravity.CENTER_VERTICAL);
        words.setPadding(Look.dp(dark, 14), 0, Look.dp(dark, 14), 0);
        words.setOnClickListener(view -> open(hub.call().state != CallView.State.IDLE ? null : ""));
        words.setFocusable(false);
        pill.addView(words);
        pill.setVisibility(View.GONE);
        FrameLayout.LayoutParams corner = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        corner.setMargins(0, Look.dp(dark, 8), 0, 0);
        corner.setMarginEnd(Look.dp(dark, 16));
        parent.addView(pill, corner);

        banner = Look.line(dark);
        banner.setBackground(Look.filled(dark, R.color.brp_window, 20));
        banner.setElevation(Look.dp(dark, 8));
        banner.setPadding(Look.dp(dark, 16), Look.dp(dark, 8), Look.dp(dark, 8), Look.dp(dark, 8));
        banner.setClickable(true);
        caller = Look.text(dark, "", 16, R.color.brp_text);
        caller.setTypeface(Typeface.DEFAULT_BOLD);
        caller.setMaxWidth(Look.dp(dark, 200));
        banner.addView(caller);
        for (Button button : new Button[]{
                Look.danger(dark, R.string.players_decline, view -> hub.players().declineCall()),
                Look.main(dark, R.string.players_answer, view -> hub.answerCall(true))}) {
            button.setFocusable(false);
            LinearLayout.LayoutParams place = Look.small();
            place.setMarginStart(Look.dp(dark, 8));
            banner.addView(button, place);
        }
        banner.setVisibility(View.GONE);
        FrameLayout.LayoutParams top = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        top.topMargin = Look.dp(dark, 40);
        parent.addView(banner, top);
    }

    /** Texts, sizes and room changed (rotation, language, font). */
    public void rebuild() {
        closeNow();
        parent.removeView(pill);
        parent.removeView(banner);
        build();
        show();
    }

    /** False in picture-in-picture and before the stream is up. */
    public void setVisible(boolean visible) {
        this.visible = visible;
        if (!visible) {
            closeNow();
        }
        show();
    }

    // The panel

    public boolean isOpen() {
        return open;
    }

    /** {@code conversation}: "" for the list, null for the call. */
    public void open(String conversation) {
        if (open || !visible) {
            return;
        }
        open = true;
        stream.suspendInput();
        softInput = activity.getWindow().getAttributes().softInputMode;
        // The panel makes its own room for the keyboard; the picture of the game must not move.
        activity.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        scrim = new FrameLayout(dark);
        scrim.setContentDescription(dark.getString(R.string.players_back_to_game));
        scrim.setOnClickListener(view -> close());
        parent.addView(scrim, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        panel = new PlayersView(dark, this);
        panel.setClickable(true);
        panel.setElevation(Look.dp(dark, 12));
        scrim.addView(panel, place(false));
        if (conversation == null) {
            panel.showCall();
        } else if (!conversation.isEmpty()) {
            panel.showConversation(conversation);
        }
        scrim.bringToFront();
        panel.requestFocus();
        show();
    }

    private FrameLayout.LayoutParams place(boolean all) {
        int room = parent.getWidth(), wanted = Look.dp(dark, PANEL_DP);
        int width = all || room > 0 && room - wanted < Look.dp(dark, 96) ? ViewGroup.LayoutParams.MATCH_PARENT : wanted;
        return new FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END);
    }

    @Override
    public void close() {
        closeNow();
    }

    public void closeNow() {
        if (!open) {
            return;
        }
        open = false;
        panel.hideKeyboard();
        parent.removeView(scrim);
        scrim = null;
        panel = null;
        activity.getWindow().setSoftInputMode(softInput);
        stream.resumeInput();
        show();
    }

    public void back() {
        if (open) {
            panel.back();
        }
    }

    @Override
    public Activity activity() {
        return activity;
    }

    @Override
    public void fill(boolean all) {
        if (panel != null && panel.getParent() != null) {
            panel.setLayoutParams(place(all));
        }
    }

    @Override
    public boolean overGame() {
        return true;
    }

    // The pill and the banner

    private void show() {
        CallView call = hub.call();
        boolean ringing = call.state == CallView.State.RINGING, active = call.state == CallView.State.ACTIVE;
        boolean here = visible && !open;
        boolean ringsNow = here && ringing;
        boolean appears = ringsNow && banner.getVisibility() != View.VISIBLE;
        caller.setText(ringing ? dark.getString(R.string.players_calls_you, call.withName) : "");
        banner.setVisibility(ringsNow ? View.VISIBLE : View.GONE);
        if (appears) {
            banner.bringToFront();
            banner.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            banner.announceForAccessibility(caller.getText());
        }

        int unread = hub.overview().unreadCount();
        String text;
        if (!hub.requests().isEmpty()) {
            text = dark.getString(R.string.players_wants_to_connect, hub.requests().iterator().next().request().name());
        } else if (active || call.state == CallView.State.CALLING) {
            String speakers = PlayersView.speakers(hub);
            text = call.presenting ? dark.getString(R.string.players_presenting_notice)
                    : !speakers.isEmpty() ? dark.getString(R.string.players_speaking_now, speakers) : PlayersWords.callState(dark, call);
        } else {
            text = unread > 0 ? dark.getResources().getQuantityString(R.plurals.players_unread, unread, unread) : "";
        }
        if (active && unread > 0) {
            text = dark.getString(R.string.players_joined_by_dot, text, dark.getResources().getQuantityString(R.plurals.players_unread, unread, unread));
        }
        words.setText(text);
        mute.setVisibility(active && !hub.pushToTalk() ? View.VISIBLE : View.GONE);
        words.setPaddingRelative(Look.dp(dark, mute.getVisibility() == View.VISIBLE ? 2 : 14), 0, Look.dp(dark, 14), 0);
        Look.picture(mute, call.muted ? R.drawable.ic_microphone_off : R.drawable.ic_microphone, call.muted ? R.string.players_unmute : R.string.players_mute);
        boolean shown = here && !ringing && !text.isEmpty();
        if (shown && pill.getVisibility() != View.VISIBLE) {
            pill.bringToFront();
        }
        pill.setVisibility(shown ? View.VISIBLE : View.GONE);
    }

    @Override
    public void overviewChanged() {
        show();
        stream.playersChanged();
    }

    @Override
    public void callChanged(CallView before) {
        show();
        stream.playersChanged();
    }

    @Override
    public void speakingChanged() {
        show();
    }

    @Override
    public void told(String text) {
        if (!open && visible) {
            android.widget.Toast.makeText(activity, text, android.widget.Toast.LENGTH_LONG).show();
        }
    }
}
