package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import com.limelight.R;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** The messages of one player or group. Text is data: never markup, never a link that opens by itself. */
@TargetApi(26)
final class ConversationPage extends Page {
    private static final int PAGE = 60;

    private final String conversation;
    private final ListView list;
    private final Messages messages = new Messages();
    private final TextView closed, quote, empty;
    private final LinearLayout line, quoteLine, invited;
    private final EditText field;
    private final ImageButton send;
    private ImageButton voice, video;
    private int limit = PAGE;
    private boolean all, reading, sending, canWrite;
    private ChatMessage answered;

    ConversationPage(PlayersView players, String conversation) {
        super(players);
        this.conversation = conversation;
        LinearLayout column = Look.column(context);
        view = column;

        list = new ListView(context);
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        list.setItemsCanFocus(true);
        list.setTranscriptMode(AbsListView.TRANSCRIPT_MODE_NORMAL);
        list.setStackFromBottom(true);
        list.setClipToPadding(false);
        list.setPadding(0, Look.dp(context, 8), 0, Look.dp(context, 8));
        list.setContentDescription(context.getString(R.string.players_messages));
        list.setAdapter(messages);
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView view, int state) {
            }

            @Override
            public void onScroll(AbsListView view, int first, int visible, int total) {
                if (first == 0 && total >= limit && !all && !reading) {
                    limit += PAGE;
                    read();
                }
            }
        });
        empty = Look.quiet(context, context.getString(R.string.players_no_messages));
        FrameLayout middle = new FrameLayout(context);
        middle.addView(list);
        middle.addView(empty, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        list.setEmptyView(empty);
        column.addView(middle, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        int side = Look.dp(context, 12);
        closed = Look.quiet(context, "");
        closed.setPadding(side, side, side, side);
        column.addView(closed);
        invited = Look.line(context);
        invited.setPadding(side, 0, side, side);
        invited.addView(Look.plain(context, R.string.players_refuse, view -> hub.players().answerGroup(conversation, false)), Look.rest());
        LinearLayout.LayoutParams beside = Look.rest();
        beside.setMarginStart(side);
        invited.addView(Look.main(context, R.string.players_join_group, view -> hub.players().answerGroup(conversation, true)), beside);
        column.addView(invited);

        quoteLine = Look.line(context);
        quoteLine.setPadding(side, 0, 0, 0);
        quote = Look.oneLine(Look.quiet(context, ""));
        quoteLine.addView(quote, Look.rest());
        quoteLine.addView(Look.icon(context, R.drawable.ic_close, R.string.players_do_not_reply, view -> reply(null)));
        quoteLine.setVisibility(View.GONE);
        column.addView(quoteLine);

        line = Look.line(context);
        line.setGravity(Gravity.BOTTOM);
        line.setPadding(side, Look.dp(context, 4), Look.dp(context, 4), Look.dp(context, 8));
        field = Look.field(context, R.string.players_write, Integer.MAX_VALUE);
        // Enter sends, and long messages still wrap: Android offers both only this way.
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT);
        field.setSingleLine(false);
        field.setHorizontallyScrolling(false);
        field.setMaxLines(5);
        field.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_FULLSCREEN | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        field.setOnEditorActionListener((view, action, event) -> {
            if (event == null || event.getAction() == KeyEvent.ACTION_DOWN && !event.isShiftPressed()) {
                send();
                return true;
            }
            return false;
        });
        send = Look.icon(context, R.drawable.ic_send, R.string.players_send, view -> send());
        field.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable text) {
                typed();
            }
        });
        field.setText(hub.draft(conversation));
        field.setSelection(field.length());
        line.addView(field, Look.rest());
        line.addView(send);
        column.addView(line);
        typed();
    }

    @Override
    CharSequence title() {
        return hub.overview().nameOf(conversation);
    }

    @Override
    CharSequence subtitle() {
        Overview overview = hub.overview();
        Overview.PlayerView player = overview.player(conversation);
        Group group = overview.group(conversation);
        if (player != null) {
            String presence = context.getString(PlayersWords.presence(player));
            return player.player().device().isEmpty() || player.player().device().equals(player.player().name()) ? presence : context.getString(R.string.players_joined_by_dot, player.player().device(), presence);
        }
        return group == null || group.members().isEmpty() ? "" : context.getResources().getQuantityString(R.plurals.players_people, group.members().size(), group.members().size());
    }

    @Override
    String conversation() {
        return conversation;
    }

    @Override
    void addActions(LinearLayout actions) {
        voice = Look.icon(context, R.drawable.ic_call, R.string.players_call, view -> call(false));
        video = Look.icon(context, R.drawable.ic_camera, R.string.players_call_with_camera, view -> call(true));
        actions.addView(voice);
        actions.addView(video);
        actions.addView(Look.icon(context, R.drawable.ic_more, R.string.players_details, view -> players.open(
                hub.overview().group(conversation) != null ? new GroupPage(players, conversation) : new PersonPage(players, conversation))));
        changed();
    }

    private void call(boolean withCamera) {
        hub.startCall(conversation, withCamera);
        players.hideKeyboard();
    }

    @Override
    void callChanged(CallView before) {
        changed();
        if (before.state == CallView.State.IDLE && hub.call().state == CallView.State.CALLING) {
            players.showCall();
        }
    }

    @Override
    void changed() {
        Overview overview = hub.overview();
        Overview.PlayerView player = overview.player(conversation);
        Group group = overview.group(conversation);
        if (player == null && group == null) {
            players.post(() -> players.leave(this));
            return;
        }
        int why = 0;
        boolean canCall;
        if (player != null) {
            why = player.player().blocked() ? R.string.players_is_blocked : 0;
            canCall = player.canTalk() && why == 0;
        } else {
            why = switch (group.state()) {
                case Group.INVITED -> R.string.players_group_invited;
                case Group.JOINING -> R.string.players_group_joining;
                case Group.ENDED -> R.string.players_group_ended;
                default -> 0;
            };
            Overview.PlayerView owner = overview.player(group.owner());
            if (why == 0 && owner != null && owner.player().blocked()) {
                why = R.string.players_keeper_blocked;
            }
            canCall = why == 0 && (group.owner().equals(overview.myId()) || owner != null && owner.online());
        }
        closed.setVisibility(why != 0 ? View.VISIBLE : View.GONE);
        if (why != 0) {
            boolean names = why == R.string.players_group_invited || why == R.string.players_keeper_blocked;
            closed.setText(names ? context.getString(why, overview.nameOf(group.owner())) : context.getString(why));
        }
        if (canWrite != (why == 0)) {
            canWrite = why == 0;
            messages.notifyDataSetChanged();
        }
        line.setVisibility(why != 0 ? View.GONE : View.VISIBLE);
        invited.setVisibility(group != null && group.state().equals(Group.INVITED) ? View.VISIBLE : View.GONE);
        if (voice != null) {
            boolean ready = canCall && hub.call().state == CallView.State.IDLE;
            for (ImageButton button : new ImageButton[]{voice, video}) {
                button.setEnabled(ready);
                button.setAlpha(ready ? 1 : 0.4f);
            }
        }
        if (messages.shown == null) {
            read();
        }
    }

    @Override
    void conversationChanged(String changed) {
        if (changed.equals(conversation)) {
            read();
        }
    }

    private void read() {
        reading = true;
        hub.players().read(conversation, 0, limit, found -> {
            reading = false;
            all = found.size() < limit;
            tellNew(found);
            messages.show(found);
        });
    }

    /** A screen reader says what arrived while the conversation is open. */
    private void tellNew(List<ChatMessage> found) {
        if (messages.shown == null || !list.isShown()) {
            return;
        }
        long known = messages.shown.isEmpty() ? 0 : messages.shown.get(messages.shown.size() - 1).seq();
        for (ChatMessage message : found) {
            if (message.seq() > known && !message.author().isEmpty()) {
                list.announceForAccessibility(context.getString(R.string.players_said, message.authorName(), message.text()));
            }
        }
    }

    private void typed() {
        hub.keepDraft(conversation, field.getText().toString());
        String text = Protocol.cleanText(field.getText().toString());
        boolean tooLong = text.codePointCount(0, text.length()) > Protocol.MAX_TEXT;
        boolean ready = !text.isEmpty() && !tooLong && !sending;
        send.setEnabled(ready);
        send.setAlpha(ready ? 1 : 0.4f);
        field.setError(tooLong ? context.getString(R.string.players_too_long) : null);
    }

    private void send() {
        if (!send.isEnabled() || line.getVisibility() != View.VISIBLE) {
            return;
        }
        String text = field.getText().toString();
        sending = true;
        typed();
        hub.noRoomOver(conversation);
        hub.players().write(conversation, text, answered != null ? answered.id() : "", kept -> sent(text, kept));
    }

    /** Takes what was sent out of the field, but not what was typed after it; keeps all of it when it is stored nowhere. */
    private void sent(String text, boolean kept) {
        sending = false;
        if (kept) {
            reply(null);
            if (field.getText().toString().startsWith(text)) {
                field.getText().delete(0, text.length());
            }
            list.setSelection(messages.getCount());
        }
        typed();
    }

    private void reply(ChatMessage message) {
        answered = message;
        quoteLine.setVisibility(message != null ? View.VISIBLE : View.GONE);
        if (message != null) {
            quote.setText(context.getString(R.string.players_reply_to, message.text().replaceAll("\\s+", " ")));
            field.requestFocus();
        }
    }

    @Override
    boolean back() {
        if (answered != null) {
            reply(null);
            return true;
        }
        return false;
    }

    private final class Messages extends BaseAdapter {
        List<ChatMessage> shown;
        private final Map<String, ChatMessage> byId = new HashMap<>();

        /** Earlier messages come in above the one that is being read. */
        void show(List<ChatMessage> found) {
            if (found.equals(shown)) {
                return;
            }
            long first = shown != null && !shown.isEmpty() ? shown.get(0).seq() : -1;
            int added = 0;
            while (first >= 0 && added < found.size() && found.get(added).seq() != first) {
                added++;
            }
            boolean older = first >= 0 && added > 0 && added < found.size() && found.get(found.size() - 1).seq() == shown.get(shown.size() - 1).seq();
            int at = list.getFirstVisiblePosition();
            View top = list.getChildAt(0);
            shown = found;
            byId.clear();
            for (ChatMessage message : found) {
                byId.put(message.id(), message);
            }
            notifyDataSetChanged();
            if (older) {
                list.setSelectionFromTop(at + added, top != null ? top.getTop() : 0);
            }
        }

        @Override
        public int getCount() {
            return shown == null ? 0 : shown.size();
        }

        @Override
        public Object getItem(int position) {
            return shown.get(position);
        }

        @Override
        public long getItemId(int position) {
            return shown.get(position).seq();
        }

        @Override
        public boolean hasStableIds() {
            return true;
        }

        @Override
        public boolean isEnabled(int position) {
            return false; // the buttons inside are what can be used
        }

        @Override
        public boolean areAllItemsEnabled() {
            return false;
        }

        private String day(ChatMessage message) {
            return DateUtils.formatDateTime(context, message.at(), DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_YEAR);
        }

        @Override
        public View getView(int position, View old, ViewGroup parent) {
            Row row = old != null ? (Row) old.getTag() : new Row();
            ChatMessage message = shown.get(position);
            String day = day(message);
            row.show(message, position == 0 || !day(shown.get(position - 1)).equals(day) ? day : "", byId.get(message.replyTo()));
            return row.view;
        }
    }

    private final class Row {
        final LinearLayout view = Look.column(context), bubble = Look.column(context);
        final TextView day = Look.quiet(context, ""), author = Look.oneLine(Look.text(context, "", 13, R.color.brp_accent_text)),
                quoted = Look.oneLine(Look.quiet(context, "")), text = Look.text(context, "", 16, R.color.brp_text), foot = Look.text(context, "", 12, R.color.brp_text_secondary);
        final View again;
        ChatMessage message;

        Row() {
            view.setTag(this);
            int side = Look.dp(context, 12);
            view.setPadding(side, Look.dp(context, 3), side, Look.dp(context, 3));
            day.setTextAlignment(View.TEXT_ALIGNMENT_GRAVITY);
            day.setGravity(Gravity.CENTER_HORIZONTAL);
            day.setPadding(0, Look.dp(context, 10), 0, Look.dp(context, 8));
            view.addView(day, Look.wide());
            bubble.setPadding(side, Look.dp(context, 8), Look.dp(context, 4), Look.dp(context, 2));
            quoted.setPadding(Look.dp(context, 8), 0, 0, 0);
            text.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
            text.setTextIsSelectable(true);
            text.setPaddingRelative(0, 0, Look.dp(context, 8), 0);
            bubble.addView(author);
            bubble.addView(quoted);
            bubble.addView(text);
            LinearLayout below = Look.line(context);
            below.addView(foot, Look.rest());
            again = Look.icon(context, R.drawable.ic_send, R.string.players_try_again, pressed -> {
                hub.noRoomOver(conversation);
                hub.players().writeAgain(message.seq());
            });
            below.addView(again);
            below.addView(Look.icon(context, R.drawable.ic_reply, R.string.players_reply, pressed -> reply(message)));
            bubble.addView(below, Look.wide());
            view.addView(bubble);
        }

        void show(ChatMessage message, String newDay, ChatMessage answered) {
            this.message = message;
            boolean mine = message.author().isEmpty();
            day.setText(newDay);
            day.setVisibility(newDay.isEmpty() ? View.GONE : View.VISIBLE);
            author.setText(message.authorName());
            author.setVisibility(mine || hub.overview().group(conversation) == null ? View.GONE : View.VISIBLE);
            quoted.setVisibility(message.replyTo().isEmpty() ? View.GONE : View.VISIBLE);
            quoted.setText(answered != null ? answered.text().replaceAll("\\s+", " ") : context.getString(R.string.players_earlier_message));
            text.setText(message.text());
            String time = DateUtils.formatDateTime(context, message.at(), DateUtils.FORMAT_SHOW_TIME);
            foot.setText(mine ? context.getString(R.string.players_joined_by_dot, time, context.getString(PlayersWords.messageState(message))) : time);
            again.setVisibility(canWrite && mine && message.state().equals(Store.FAILED) ? View.VISIBLE : View.GONE);
            bubble.setBackground(Look.filled(context, mine ? R.color.brp_chip : R.color.brp_surface_elevated, 16));
            LinearLayout.LayoutParams place = Look.small();
            place.gravity = mine ? Gravity.END : Gravity.START;
            place.setMarginStart(mine ? Look.dp(context, 40) : 0);
            place.setMarginEnd(mine ? 0 : Look.dp(context, 40));
            bubble.setLayoutParams(place);
            text.setContentDescription(context.getString(R.string.players_said, mine ? context.getString(R.string.players_you) : message.authorName(), message.text()));
        }
    }
}
