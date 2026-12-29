package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.content.Context;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.SeekBar;
import android.widget.Switch;

import com.limelight.R;

import java.util.List;

@TargetApi(26)
final class SettingsPage extends Page {
    private static final int[] KEEP = {0, 30, 90};
    private static final int[] KEEP_WORDS = {R.string.players_keep_all, R.string.players_keep_30, R.string.players_keep_90};

    private final EditText name;
    private final int kept;

    SettingsPage(PlayersView players) {
        super(players);
        kept = hub.keepDays();
        LinearLayout column = scrolling();
        column.addView(Look.heading(context, R.string.players_your_name));
        name = Look.field(context, R.string.players_your_name, Protocol.MAX_NAME);
        name.setSingleLine(true);
        name.setText(hub.name());
        column.addView(name, Look.wide());
        option(column, R.string.players_discoverable, R.string.players_discoverable_text, hub.discoverable(), hub::setDiscoverable);
        option(column, R.string.players_reachable, R.string.players_reachable_setting_text, hub.reachable(), hub::setReachable);

        column.addView(Look.heading(context, R.string.players_notifications));
        option(column, R.string.players_quiet_in_game, R.string.players_quiet_in_game_text, hub.quietInGame(), hub::setQuietInGame);
        option(column, R.string.players_previews, R.string.players_previews_text, hub.previews(), hub::setPreviews);

        column.addView(Look.heading(context, R.string.players_calls));
        sound(context, hub, column, null);

        column.addView(Look.heading(context, R.string.players_keep));
        column.addView(Look.quiet(context, context.getString(R.string.players_keep_text)));
        RadioGroup keep = new RadioGroup(context);
        for (int i = 0; i < KEEP.length; i++) {
            RadioButton choice = choice(context, context.getString(KEEP_WORDS[i]));
            choice.setId(i + 1);
            keep.addView(choice);
            if (KEEP[i] == hub.keepDays()) {
                keep.check(i + 1);
            }
        }
        keep.setOnCheckedChangeListener((group, id) -> hub.setKeepDays(KEEP[id - 1]));
        column.addView(keep);
        column.addView(Look.confirmed(context, R.string.players_turn_off, R.string.players_tap_again, hub::turnOff), Look.above(context, 24));
    }

    @Override
    CharSequence title() {
        return context.getString(R.string.players_settings);
    }

    @Override
    void lostFocus() {
        saveName(); // the app may be closed from here
    }

    @Override
    void left() {
        saveName();
        if (hub.keepDays() != kept) {
            hub.profileChanged();
        }
    }

    private void saveName() {
        String chosen = Protocol.cleanName(name.getText().toString());
        if (hub.enabled() && !chosen.isEmpty() && !chosen.equals(hub.name())) {
            hub.setName(chosen);
        }
    }

    private interface Chosen {
        void on(boolean on);
    }

    private void option(LinearLayout column, int words, int about, boolean on, Chosen chosen) {
        Switch toggle = Look.toggle(context, words, on, (view, now) -> chosen.on(now));
        column.addView(toggle, Look.above(context, 8));
        column.addView(Look.quiet(context, context.getString(about)));
    }

    private static RadioButton choice(Context context, String words) {
        RadioButton choice = new RadioButton(context);
        choice.setText(words);
        choice.setTextSize(16);
        choice.setTextColor(context.getColor(R.color.brp_text));
        choice.setMinHeight(Look.dp(context, 48));
        return choice;
    }

    /** The volume of the voices, how to talk, and during a call where the voices are heard. */
    static void sound(Context context, PlayersHub hub, LinearLayout column, Runnable changed) {
        column.addView(Look.body(context, R.string.players_volume));
        SeekBar volume = new SeekBar(context);
        volume.setMax(100);
        volume.setProgress(hub.volume());
        volume.setMinimumHeight(Look.dp(context, 48));
        volume.setContentDescription(context.getString(R.string.players_volume));
        volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int percent, boolean byPerson) {
                if (byPerson) {
                    hub.setVolume(percent);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
            }
        });
        column.addView(volume, Look.wide());
        column.addView(Look.quiet(context, context.getString(R.string.players_volume_text)));
        column.addView(Look.toggle(context, R.string.players_push_to_talk, hub.pushToTalk(), (view, on) -> {
            hub.setPushToTalk(on);
            if (changed != null) {
                changed.run();
            }
        }), Look.above(context, 8));
        column.addView(Look.quiet(context, context.getString(R.string.players_push_to_talk_text)));
        List<Integer> outputs = hub.audio().outputs();
        if (hub.call().state == CallView.State.ACTIVE && outputs.size() > 1) {
            column.addView(Look.body(context, R.string.players_voices_play_on), Look.above(context, 12));
            RadioGroup group = new RadioGroup(context);
            for (int type : outputs) {
                RadioButton choice = choice(context, context.getString(PlayersWords.output(type)));
                choice.setId(1000 + type);
                group.addView(choice);
            }
            group.check(1000 + hub.audio().output());
            group.setOnCheckedChangeListener((view, id) -> hub.audio().choose(id - 1000));
            column.addView(group);
        }
    }
}
