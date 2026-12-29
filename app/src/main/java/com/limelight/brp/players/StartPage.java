package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.view.Gravity;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.limelight.R;

/** Before Players is on: what it is, the person's name, and one button. */
@TargetApi(26)
final class StartPage extends Page {
    final Overview.State state;

    StartPage(PlayersView players, Overview overview) {
        super(players);
        state = overview.state();
        LinearLayout column = scrolling();
        switch (state) {
            case STARTING -> {
                column.setGravity(Gravity.CENTER);
                ProgressBar waiting = new ProgressBar(context);
                waiting.setContentDescription(context.getString(R.string.players_starting));
                column.addView(waiting, Look.small());
            }
            case FAILED, UNREADABLE, DAMAGED -> {
                column.addView(Look.heading(context, R.string.players_failed));
                if (state != Overview.State.FAILED) {
                    column.addView(Look.body(context, state == Overview.State.DAMAGED ? R.string.players_damaged : R.string.players_storage_failed));
                }
                column.addView(Look.main(context, R.string.players_try_again, view -> hub.tryAgain()), Look.above(context, 16));
                if (state == Overview.State.DAMAGED) {
                    column.addView(Look.confirmed(context, R.string.players_start_over, R.string.players_tap_again, hub::startOver), Look.above(context, 8));
                }
                column.addView(Look.confirmed(context, R.string.players_turn_off, R.string.players_tap_again, hub::turnOff), Look.above(context, 8));
            }
            default -> welcome(column);
        }
    }

    private void welcome(LinearLayout column) {
        TextView what = Look.text(context, context.getString(R.string.players_welcome), 22, R.color.brp_text);
        Look.headingFor(what);
        column.addView(what);
        column.addView(Look.body(context, R.string.players_welcome_text), Look.above(context, 12));
        column.addView(Look.heading(context, R.string.players_your_name));
        EditText name = Look.field(context, R.string.players_your_name, Protocol.MAX_NAME);
        name.setSingleLine(true);
        name.setText(hub.name());
        name.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        column.addView(name, Look.wide());
        column.addView(Look.main(context, R.string.players_turn_on, view -> {
            players.hideKeyboard();
            hub.turnOn(name.getText().toString());
        }), Look.above(context, 16));
        column.addView(Look.quiet(context, context.getString(R.string.players_welcome_note)), Look.above(context, 16));
    }

    @Override
    CharSequence title() {
        return context.getString(R.string.players_title);
    }
}
