package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;
import android.graphics.Typeface;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.limelight.R;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Everything of Players in one view: in a screen of its own, or beside a game. It moves
 * between pages by itself and opens no window, so a game under it is never paused.
 */
@TargetApi(26)
public final class PlayersView extends LinearLayout implements PlayersHub.Listener {
    /** From this width on the list stays beside the conversation. */
    private static final int TWO_PANES_DP = 720;

    public interface Host {
        Activity activity();

        /** Back from the first page, or "back to the game". */
        void close();

        /** A picture asks for all the room there is. */
        void fill(boolean all);

        boolean overGame();
    }

    final PlayersHub hub;
    final Host host;
    private final Context context;
    private final LinearLayout head, strip, notice, panes;
    private final TextView title, subtitle, noticeText, stripTitle, stripState;
    private final ImageButton back, close, stripMute;
    private final View stripAnswer, stripDecline;
    private final LinearLayout actions;
    private final FrameLayout side, room;
    private final Deque<Page> pages = new ArrayDeque<>();
    private Page list, shown;
    /** Asked for before the session was ready. */
    private Runnable wanted;
    private boolean tight, wide;

    public PlayersView(Context context, Host host) {
        super(context);
        this.context = context;
        this.host = host;
        this.hub = PlayersHub.get(context);
        setOrientation(VERTICAL);
        setBackgroundColor(context.getColor(R.color.brp_window));

        head = Look.line(context);
        head.setPadding(Look.dp(context, 4), Look.dp(context, 4), Look.dp(context, 4), Look.dp(context, 4));
        head.setMinimumHeight(Look.dp(context, 56));
        back = Look.icon(context, R.drawable.ic_back, R.string.players_back, view -> back());
        head.addView(back);
        LinearLayout words = Look.column(context);
        title = Look.oneLine(Look.text(context, "", 20, R.color.brp_text));
        title.setTypeface(Typeface.DEFAULT_BOLD);
        Look.headingFor(title);
        subtitle = Look.oneLine(Look.quiet(context, ""));
        words.addView(title);
        words.addView(subtitle);
        LayoutParams wordsRoom = Look.rest();
        wordsRoom.setMarginStart(Look.dp(context, 8));
        head.addView(words, wordsRoom);
        actions = Look.line(context);
        head.addView(actions);
        close = Look.icon(context, R.drawable.ic_close, host.overGame() ? R.string.players_back_to_game : R.string.players_close, view -> host.close());
        head.addView(close);
        addView(head);

        notice = Look.line(context);
        notice.setBackgroundColor(context.getColor(R.color.brp_chip));
        noticeText = Look.text(context, "", 14, R.color.brp_text);
        noticeText.setPadding(Look.dp(context, 16), Look.dp(context, 10), 0, Look.dp(context, 10));
        notice.addView(noticeText, Look.rest());
        notice.addView(Look.icon(context, R.drawable.ic_close, R.string.players_close_notice, view -> closeNotice()));
        notice.setVisibility(GONE);
        addView(notice);

        strip = Look.line(context);
        strip.setPadding(Look.dp(context, 16), Look.dp(context, 4), Look.dp(context, 4), Look.dp(context, 4));
        strip.setBackground(Look.filled(context, R.color.brp_surface_elevated, 0));
        strip.setOnClickListener(view -> showCall());
        LinearLayout stripWords = Look.column(context);
        stripTitle = Look.oneLine(Look.text(context, "", 15, R.color.brp_text));
        stripTitle.setTypeface(Typeface.DEFAULT_BOLD);
        stripState = Look.oneLine(Look.quiet(context, ""));
        stripWords.addView(stripTitle);
        stripWords.addView(stripState);
        strip.addView(stripWords, Look.rest());
        stripDecline = Look.icon(context, R.drawable.ic_call_end, R.string.players_decline, view -> hub.players().declineCall());
        stripAnswer = Look.icon(context, R.drawable.ic_call, R.string.players_answer, view -> answer());
        stripMute = Look.icon(context, R.drawable.ic_microphone, R.string.players_mute, view -> hub.setMuted(!hub.call().muted));
        strip.addView(stripDecline);
        strip.addView(stripAnswer);
        strip.addView(stripMute);
        addView(strip);

        panes = new LinearLayout(context);
        side = new FrameLayout(context);
        room = new FrameLayout(context);
        panes.addView(side, new LayoutParams(Look.dp(context, 320), ViewGroup.LayoutParams.MATCH_PARENT));
        panes.addView(room, new LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));
        addView(panes, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setOnApplyWindowInsetsListener((view, insets) -> {
            setPadding(0, 0, 0, below(insets));
            room();
            return insets;
        });
        overviewChanged();
    }

    /** What the keyboard, or the bar of the system, covers. */
    private static int below(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return insets.getInsets(WindowInsets.Type.ime() | WindowInsets.Type.navigationBars()).bottom;
        }
        return insets.getSystemWindowInsetBottom();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        hub.add(this);
        overviewChanged();
        callChanged(hub.call());
        look();
        requestApplyInsets();
    }

    @Override
    protected void onDetachedFromWindow() {
        hub.remove(this);
        hub.lookAt("");
        super.onDetachedFromWindow();
    }

    @Override
    public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused && shown != null) {
            shown.lostFocus();
        }
        look();
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        boolean two = width >= Look.dp(context, TWO_PANES_DP) && !host.overGame();
        if (two != wide) {
            wide = two;
            post(this::arrange);
        }
        post(this::room);
    }

    // Pages

    private Page top() {
        return pages.peek();
    }

    void open(Page page) {
        pages.push(page);
        arrange();
    }

    /** Goes to the first page and opens {@code page} from there. */
    void openAlone(Page page) {
        while (pages.size() > 1) {
            pages.pop();
        }
        open(page);
    }

    /** False when there was nowhere to go back to. */
    public boolean back() {
        hideKeyboard();
        if (top() != null && top().back()) {
            return true;
        }
        if (pages.size() <= 1) {
            host.close();
            return false;
        }
        pages.pop();
        arrange();
        return true;
    }

    /** Whether Back stays inside. */
    public boolean canGoBack() {
        return pages.size() > 1;
    }

    void leave(Page page) {
        if (pages.remove(page)) {
            arrange();
        }
    }

    /** Puts the page on top where it belongs, and the list beside it when there is room. */
    private void arrange() {
        Page top = top();
        boolean two = wide && list != null && pages.peekLast() == list;
        side.setVisibility(two ? VISIBLE : GONE);
        side.removeAllViews();
        if (shown != null && shown != top) {
            shown.left();
        }
        room.removeAllViews();
        if (two) {
            put(side, list);
            list.changed();
        }
        if (top != null && !(two && top == list)) {
            put(room, top);
            top.changed();
        } else if (two) {
            TextView choose = Look.quiet(context, context.getString(R.string.players_choose));
            room.addView(choose, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        }
        shown = top;
        actions.removeAllViews();
        if (top != null) {
            top.addActions(actions);
        }
        titles();
        back.setVisibility(pages.size() > 1 || !host.overGame() ? VISIBLE : GONE);
        close.setVisibility(host.overGame() ? VISIBLE : GONE);
        boolean all = top != null && top.fills();
        host.fill(all);
        frame();
        look();
    }

    /** A phone on its side leaves two lines above the keyboard: they are for what is written. */
    private void room() {
        int left = getHeight() - getPaddingBottom();
        boolean now = getPaddingBottom() > Look.dp(context, 100) && left < Look.dp(context, 240);
        if (now != tight && getHeight() > 0) {
            tight = now;
            frame();
        }
    }

    /** What stands around the page. */
    private void frame() {
        boolean all = tight || shown != null && shown.fills();
        head.setVisibility(all ? GONE : VISIBLE);
        notice.setVisibility(all || noticeText.length() == 0 ? GONE : VISIBLE);
        showStrip();
    }

    private static void put(FrameLayout place, Page page) {
        if (page.view.getParent() instanceof ViewGroup old) {
            old.removeView(page.view);
        }
        place.addView(page.view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    void titles() {
        Page top = top();
        title.setText(top != null ? top.title() : "");
        CharSequence below = top != null ? top.subtitle() : "";
        subtitle.setText(below);
        subtitle.setVisibility(below.length() == 0 ? GONE : VISIBLE);
    }

    private void look() {
        hub.lookAt(isAttachedToWindow() && hasWindowFocus() ? conversation() : "");
    }

    void hideKeyboard() {
        context.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(getWindowToken(), 0);
    }

    // What others open here

    public void showConversation(String conversation) {
        if (conversation.isEmpty()) {
            return;
        }
        if (list == null) {
            wanted = () -> showConversation(conversation);
        } else if (!(top() instanceof ConversationPage page && page.conversation().equals(conversation))
                && (hub.overview().player(conversation) != null || hub.overview().group(conversation) != null)) {
            openAlone(new ConversationPage(this, conversation));
        }
    }

    public void showCall() {
        if (list == null) {
            wanted = this::showCall;
        } else if (hub.call().state != CallView.State.IDLE && !(top() instanceof CallPage)) {
            open(new CallPage(this));
        }
    }

    boolean showsCall() {
        return shown instanceof CallPage;
    }

    public void showInvitation(String link) {
        if (list == null) {
            wanted = () -> showInvitation(link);
        } else {
            openAlone(new UseInvitePage(this, link));
        }
    }

    /** What the page for an invitation holds, null when it is not on screen. */
    String invitation() {
        return shown instanceof UseInvitePage page ? page.link() : null;
    }

    void answer() {
        hub.answerCall(true);
        showCall();
    }

    /** The conversation on screen, "" for none. */
    String conversation() {
        return shown != null ? shown.conversation() : "";
    }

    Context context() {
        return context;
    }

    private void closeNotice() {
        noticeText.setText("");
        notice.setVisibility(GONE);
    }

    void tell(int words) {
        told(context.getString(words));
    }

    // PlayersHub.Listener

    @Override
    public void overviewChanged() {
        Overview overview = hub.overview();
        if (overview.state() == Overview.State.ON) {
            if (list == null) {
                pages.clear();
                list = new ListPage(this);
                open(list);
                if (wanted != null) {
                    Runnable open = wanted;
                    wanted = null;
                    open.run();
                }
                return;
            }
        } else if (list != null || pages.isEmpty() || ((StartPage) top()).state != overview.state()) {
            list = null;
            pages.clear();
            open(new StartPage(this, overview));
            return;
        }
        if (list != null && side.getVisibility() == VISIBLE) {
            list.changed();
        }
        if (top() != null) {
            top().changed();
        }
        titles();
        look();
    }

    @Override
    public void conversationChanged(String conversation) {
        if (top() != null) {
            top().conversationChanged(conversation);
        }
    }

    @Override
    public void callChanged(CallView before) {
        if (before.state == CallView.State.IDLE) {
            closeNotice(); // about the call before
        }
        for (Page page : new java.util.ArrayList<>(pages)) {
            page.callChanged(before);
        }
        showStrip();
        titles();
    }

    @Override
    public void speakingChanged() {
        if (top() != null) {
            top().speakingChanged();
        }
        showStrip();
    }

    @Override
    public void pictureChanged(String device, String kind) {
        if (top() != null) {
            top().pictureChanged(device, kind);
        }
    }

    @Override
    public void told(String text) {
        noticeText.setText(text);
        frame();
        announceForAccessibility(text); // a live region says nothing when its view only now appears
    }

    @Override
    public void past(String text) {
        if (text.contentEquals(noticeText.getText())) {
            closeNotice();
        }
    }

    /** The call, while another page is open. */
    private void showStrip() {
        CallView call = hub.call();
        boolean ringing = call.state == CallView.State.RINGING;
        strip.setVisibility(call.state == CallView.State.IDLE || shown instanceof CallPage || shown != null && shown.fills() || tight && !ringing ? GONE : VISIBLE);
        stripTitle.setText(call.withName);
        stripState.setText(state(call));
        stripAnswer.setVisibility(ringing ? VISIBLE : GONE);
        stripDecline.setVisibility(ringing ? VISIBLE : GONE);
        stripMute.setVisibility(call.state == CallView.State.ACTIVE && !hub.pushToTalk() ? VISIBLE : GONE);
        Look.picture(stripMute, call.muted ? R.drawable.ic_microphone_off : R.drawable.ic_microphone, call.muted ? R.string.players_unmute : R.string.players_mute);
    }

    private String state(CallView call) {
        String speakers = speakers(hub);
        return speakers.isEmpty() ? PlayersWords.callState(context, call) : context.getString(R.string.players_speaking_now, speakers);
    }

    /** The names of the others who speak now. */
    static String speakers(PlayersHub hub) {
        StringBuilder names = new StringBuilder();
        for (CallView.Member member : hub.call().members) {
            if (hub.speaking().contains(member.id()) && !member.muted()) {
                names.append(names.length() > 0 ? ", " : "").append(member.name());
            }
        }
        return names.toString();
    }
}
