package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.limelight.R;

import java.util.LinkedHashSet;
import java.util.Set;

/** A group: a new one with {@code id} "", or who is in it and who else to invite. */
@TargetApi(26)
final class GroupPage extends Page {
    private final String id;
    private final LinearLayout column;
    private final Set<String> chosen = new LinkedHashSet<>();
    private Group drawn;

    GroupPage(PlayersView players, String id) {
        super(players);
        this.id = id;
        column = scrolling();
        if (id.isEmpty()) {
            create();
        }
    }

    @Override
    CharSequence title() {
        return id.isEmpty() ? context.getString(R.string.players_new_group) : hub.overview().nameOf(id);
    }

    private void create() {
        EditText name = Look.field(context, R.string.players_group_name, Protocol.MAX_NAME);
        name.setSingleLine(true);
        column.addView(name, Look.above(context, 8));
        Button make = Look.main(context, R.string.players_create_group, view -> {
            hub.players().createGroup(name.getText().toString(), chosen);
            players.hideKeyboard();
            players.leave(this);
        });
        Runnable ready = () -> make.setEnabled(!chosen.isEmpty() && !Protocol.cleanName(name.getText().toString()).isEmpty());
        name.addTextChangedListener(new After(ready));
        candidates(null, ready);
        column.addView(Look.quiet(context, context.getString(R.string.players_group_keeper_text)), Look.above(context, 12));
        column.addView(make, Look.above(context, 16));
        ready.run();
    }

    private static final class After implements android.text.TextWatcher {
        private final Runnable work;

        After(Runnable work) {
            this.work = work;
        }

        @Override
        public void beforeTextChanged(CharSequence text, int start, int count, int after) {
        }

        @Override
        public void onTextChanged(CharSequence text, int start, int before, int count) {
        }

        @Override
        public void afterTextChanged(android.text.Editable text) {
            work.run();
        }
    }

    private boolean candidates(Group group, Runnable changed) {
        boolean any = false;
        for (Overview.PlayerView view : hub.overview().players()) {
            Player player = view.player();
            if (player.blocked() || group != null && group.member(player.id()) != null) {
                continue;
            }
            if (!any) {
                column.addView(Look.heading(context, R.string.players_who_to_invite));
                any = true;
            }
            CheckBox box = new CheckBox(context);
            box.setText(context.getString(R.string.players_joined_by_dot, player.name(), player.device()));
            box.setTextSize(16);
            box.setTextColor(context.getColor(R.color.brp_text));
            box.setMinHeight(Look.dp(context, 48));
            box.setOnCheckedChangeListener((button, on) -> {
                if (on) {
                    chosen.add(player.id());
                } else {
                    chosen.remove(player.id());
                }
                changed.run();
            });
            column.addView(box, Look.wide());
        }
        return any;
    }

    @Override
    void changed() {
        if (id.isEmpty()) {
            return;
        }
        Overview overview = hub.overview();
        Group group = overview.group(id);
        if (group == null) {
            players.post(() -> players.leave(this));
            return;
        }
        if (group.equals(drawn)) {
            return;
        }
        drawn = group;
        chosen.clear();
        column.removeAllViews();
        boolean mine = group.owner().equals(overview.myId());
        column.addView(Look.heading(context, R.string.players_members));
        for (Group.Member member : group.members()) {
            LinearLayout row = Look.line(context);
            row.setMinimumHeight(Look.dp(context, 56));
            LinearLayout words = Look.column(context);
            boolean me = member.id().equals(overview.myId());
            words.addView(Look.oneLine(Look.text(context, me ? context.getString(R.string.players_you) : member.name(), 16, R.color.brp_text)));
            TextView about = Look.oneLine(Look.quiet(context, member.id().equals(group.owner()) ? context.getString(R.string.players_keeps_group) : member.device()));
            words.addView(about);
            row.addView(words, Look.rest());
            if (mine && !me) {
                row.addView(Look.confirmed(context, R.string.players_remove, R.string.players_tap_again, () -> hub.players().removeFromGroup(id, member.id())));
            }
            column.addView(row, Look.wide());
        }
        boolean joined = group.state().equals(Group.JOINED);
        if (mine && joined) {
            Button more = Look.main(context, R.string.players_send_invite, view -> {
                hub.players().inviteToGroup(id, new LinkedHashSet<>(chosen));
                players.leave(this);
            });
            more.setEnabled(false);
            if (candidates(group, () -> more.setEnabled(!chosen.isEmpty()))) {
                column.addView(more, Look.above(context, 8));
            }
        }
        PersonPage.conversation(this, column, id);
        column.addView(Look.confirmed(context, R.string.players_leave_group, R.string.players_tap_again, () -> hub.players().leaveGroup(id)), Look.above(context, 24));
        TextView what = Look.quiet(context, context.getString(mine ? R.string.players_leave_own_text : R.string.players_leave_text));
        what.setVisibility(joined ? View.VISIBLE : View.GONE);
        column.addView(what, Look.above(context, 8));
    }
}
