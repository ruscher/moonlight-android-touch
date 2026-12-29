package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.widget.LinearLayout;

import com.limelight.R;

/** One player: which device it is, how to be sure of it, and what this person decides about it. */
@TargetApi(26)
final class PersonPage extends Page {
    private final String device;
    private final LinearLayout column;
    private Overview.PlayerView drawn;

    PersonPage(PlayersView players, String device) {
        super(players);
        this.device = device;
        column = scrolling();
    }

    @Override
    CharSequence title() {
        return hub.overview().nameOf(device);
    }

    @Override
    void changed() {
        Overview overview = hub.overview();
        Overview.PlayerView view = overview.player(device);
        if (view == null) {
            players.post(() -> players.leave(this));
            return;
        }
        if (view.equals(drawn)) {
            return;
        }
        drawn = view;
        Player player = view.player();
        column.removeAllViews();
        fact(R.string.players_device, player.device().isEmpty() ? player.platform() : player.device());
        fact(R.string.players_state, context.getString(PlayersWords.presence(view)));
        column.addView(Look.heading(context, R.string.players_digits));
        column.addView(ListPage.digits(context, Protocol.safetyCode(overview.myId(), device)));
        column.addView(Look.quiet(context, context.getString(R.string.players_digits_text)));
        conversation(this, column, device);
        if (!player.blocked()) {
            others(overview, player);
        }
        column.addView(player.blocked() ? Look.plain(context, R.string.players_unblock, pressed -> hub.players().block(device, false))
                : Look.confirmed(context, R.string.players_block, R.string.players_block_again, () -> hub.players().block(device, true)), Look.above(context, 24));
        column.addView(Look.confirmed(context, R.string.players_remove, R.string.players_remove_again, () -> hub.players().removePlayer(device)), Look.above(context, 8));
        column.addView(Look.quiet(context, context.getString(R.string.players_remove_text)), Look.above(context, 8));
    }

    private void fact(int what, String value) {
        column.addView(Look.heading(context, what));
        column.addView(Look.text(context, value, 16, R.color.brp_text));
    }

    /** Devices of one person ring together. */
    private void others(Overview overview, Player player) {
        boolean first = true;
        for (Overview.PlayerView other : overview.players()) {
            if (other.player().id().equals(device) || other.player().blocked()) {
                continue;
            }
            if (first) {
                column.addView(Look.heading(context, R.string.players_same_person));
                column.addView(Look.quiet(context, context.getString(R.string.players_same_person_text)));
                first = false;
            }
            String name = context.getString(R.string.players_joined_by_dot, other.player().name(), other.player().device());
            android.widget.Switch same = Look.toggle(context, R.string.players_same_person, other.player().person().equals(player.person()),
                    (toggle, on) -> hub.players().samePerson(on ? device : other.player().id(), on ? other.player().id() : ""));
            same.setText(name);
            column.addView(same, Look.wide());
        }
    }

    /** What can be done with the messages of any conversation. */
    static void conversation(Page page, LinearLayout column, String conversation) {
        column.addView(Look.heading(page.context, R.string.players_messages));
        column.addView(Look.toggle(page.context, R.string.players_mute_notifications, page.hub.overview().quiet().contains(conversation),
                (toggle, on) -> page.hub.players().setQuiet(conversation, on)), Look.wide());
        column.addView(Look.confirmed(page.context, R.string.players_clear, R.string.players_clear_again, () -> page.hub.players().clear(conversation)), Look.above(page.context, 8));
    }
}
