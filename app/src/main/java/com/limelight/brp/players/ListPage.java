package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.limelight.R;

import java.util.ArrayList;
import java.util.List;

/** Who can be talked with, the latest conversation first, and who wants to come in. */
@TargetApi(26)
final class ListPage extends Page {
    private final LinearLayout asked, rows;
    private Overview drawn;
    private List<PlayersHub.Asked> drawnRequests = List.of();

    ListPage(PlayersView players) {
        super(players);
        LinearLayout column = scrolling();
        asked = Look.column(context);
        rows = Look.column(context);
        column.addView(asked);
        column.addView(Look.main(context, R.string.players_invite, view -> players.open(new InvitePage(players))), Look.above(context, 4));
        column.addView(Look.plain(context, R.string.players_use_invite, view -> players.open(new UseInvitePage(players, ""))), Look.above(context, 8));
        column.addView(rows, Look.above(context, 12));
    }

    @Override
    CharSequence title() {
        return context.getString(R.string.players_title);
    }

    @Override
    void addActions(LinearLayout actions) {
        actions.addView(Look.icon(context, R.drawable.ic_add, R.string.players_new_group, view -> players.open(new GroupPage(players, ""))));
        actions.addView(Look.icon(context, R.drawable.ic_settings, R.string.players_settings, view -> players.open(new SettingsPage(players))));
    }

    @Override
    void changed() {
        List<PlayersHub.Asked> requests = new ArrayList<>(hub.requests());
        if (!requests.equals(drawnRequests)) {
            List<PlayersHub.Asked> before = drawnRequests;
            drawnRequests = requests;
            asked.removeAllViews();
            for (PlayersHub.Asked request : requests) {
                asked.addView(request(request), Look.above(context, 8));
                if (!before.contains(request)) {
                    asked.announceForAccessibility(words(request) + " " + String.join(" ", request.code().split("")));
                }
            }
        }
        Overview overview = hub.overview();
        if (overview.equals(drawn)) {
            return;
        }
        drawn = overview;
        List<String> conversations = new ArrayList<>();
        for (Overview.PlayerView player : overview.players()) {
            conversations.add(player.player().id());
        }
        for (Group group : overview.groups()) {
            conversations.add(group.id());
        }
        conversations.sort((one, two) -> {
            ChatMessage first = overview.last().get(one), second = overview.last().get(two);
            int later = Long.compare(second != null ? second.stored() : 0, first != null ? first.stored() : 0);
            return later != 0 ? later : overview.nameOf(one).compareToIgnoreCase(overview.nameOf(two));
        });
        View focused = rows.getFocusedChild();
        Object kept = focused != null ? focused.getTag() : null;
        rows.removeAllViews();
        for (String conversation : conversations) {
            View row = row(overview, conversation);
            row.setTag(conversation);
            rows.addView(row, Look.above(context, 8));
            if (conversation.equals(kept)) {
                row.requestFocus();
            }
        }
        if (conversations.isEmpty()) {
            TextView nobody = Look.quiet(context, context.getString(R.string.players_nobody));
            nobody.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
            rows.addView(nobody, Look.above(context, 24));
        }
    }

    private String words(PlayersHub.Asked asked) {
        return context.getString(R.string.players_accept_player, asked.request().name(), asked.request().device());
    }

    /** Both screens show the same digits, so that nobody comes in with someone else's invitation. */
    private View request(PlayersHub.Asked asked) {
        LinearLayout card = Look.column(context);
        card.setBackground(Look.card(context));
        int pad = Look.dp(context, 16);
        card.setPadding(pad, pad, pad, pad);
        TextView who = Look.text(context, words(asked), 16, R.color.brp_text);
        card.addView(who);
        card.addView(digits(context, asked.code()), Look.above(context, 8));
        LinearLayout buttons = Look.line(context);
        String device = asked.request().id();
        buttons.addView(Look.plain(context, R.string.players_refuse, view -> hub.answerPair(device, false)), Look.rest());
        LinearLayout.LayoutParams second = Look.rest();
        second.setMarginStart(Look.dp(context, 8));
        buttons.addView(Look.main(context, R.string.players_accept, view -> hub.answerPair(device, true)), second);
        card.addView(buttons, Look.above(context, 12));
        return card;
    }

    static TextView digits(android.content.Context context, String code) {
        TextView digits = Look.text(context, code, 30, R.color.brp_text);
        digits.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        digits.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        digits.setTextDirection(View.TEXT_DIRECTION_LTR);
        digits.setContentDescription(spoken(code));
        return digits;
    }

    /** One digit after the other, not as a number. */
    static String spoken(String code) {
        return String.join(" ", code.replace(" ", "").split(""));
    }

    private View row(Overview overview, String conversation) {
        Overview.PlayerView player = overview.player(conversation);
        LinearLayout row = Look.line(context);
        row.setBackground(context.getDrawable(R.drawable.brp_card));
        int pad = Look.dp(context, 14);
        row.setPadding(pad, Look.dp(context, 10), pad, Look.dp(context, 10));
        row.setMinimumHeight(Look.dp(context, 64));
        row.setFocusable(true);
        row.setOnClickListener(view -> players.openAlone(new ConversationPage(players, conversation)));
        LinearLayout words = Look.column(context);
        TextView name = Look.oneLine(Look.text(context, overview.nameOf(conversation), 17, R.color.brp_text));
        name.setTypeface(Typeface.DEFAULT_BOLD);
        words.addView(name);
        String about;
        if (player != null) {
            about = context.getString(PlayersWords.presence(player));
            if (overview.sameName(player.player())) {
                about = context.getString(R.string.players_joined_by_dot, player.player().device(), about);
            }
        } else {
            Group group = overview.group(conversation);
            about = group.state().equals(Group.INVITED) ? context.getString(R.string.players_group_invited, overview.nameOf(group.owner()))
                    : context.getResources().getQuantityString(R.plurals.players_people, group.members().size(), group.members().size());
        }
        TextView state = Look.quiet(context, about); // whole: it says why someone cannot be reached
        if (player != null && player.online() && !player.player().blocked()) {
            state.setTextColor(context.getColor(R.color.brp_status_online));
        }
        words.addView(state);
        ChatMessage last = overview.last().get(conversation);
        if (last != null) {
            String text = last.author().isEmpty() ? context.getString(R.string.players_you_wrote, last.text()) : last.text();
            words.addView(Look.oneLine(Look.quiet(context, text.replaceAll("\\s+", " "))));
        }
        row.addView(words, Look.rest());
        int unread = overview.unread().getOrDefault(conversation, 0);
        if (unread > 0) {
            TextView count = Look.text(context, String.format(java.util.Locale.getDefault(), "%d", Math.min(unread, 99)), 13, R.color.brp_on_primary);
            count.setTypeface(Typeface.DEFAULT_BOLD);
            count.setGravity(Gravity.CENTER);
            count.setMinWidth(Look.dp(context, 26));
            count.setPadding(Look.dp(context, 8), Look.dp(context, 4), Look.dp(context, 8), Look.dp(context, 4));
            count.setBackground(Look.filled(context, R.color.brp_primary, 13));
            count.setContentDescription(context.getResources().getQuantityString(R.plurals.players_unread, unread, unread));
            LinearLayout.LayoutParams beside = Look.small();
            beside.setMarginStart(Look.dp(context, 10));
            row.addView(count, beside);
        }
        return row;
    }
}
