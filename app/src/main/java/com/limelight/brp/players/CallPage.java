package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.limelight.R;
import com.limelight.brp.ui.FlowLayout;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The call: who is in it, what they show, and the few buttons that matter during a game. */
@TargetApi(26)
final class CallPage extends Page {
    private final TextView state;
    private final FlowLayout people, buttons, cameras;
    private final LinearLayout theirs, mine, sound;
    private final Button mute, talk, camera, turn, present, listen, answer, decline, leave;
    private final Map<String, Person> shown = new HashMap<>();
    private final Set<String> audience = new LinkedHashSet<>();
    private boolean talking;
    private String theirsDrawn = "", mineDrawn = "", soundDrawn = "";

    CallPage(PlayersView players) {
        super(players);
        LinearLayout column = scrolling();
        state = Look.quiet(context, "");
        state.setTextSize(16);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        column.addView(state);
        theirs = Look.column(context);
        column.addView(theirs, Look.above(context, 8));
        people = new FlowLayout(context);
        column.addView(people, Look.above(context, 8));
        cameras = new FlowLayout(context);
        column.addView(cameras, Look.above(context, 8));
        mine = Look.column(context);
        column.addView(mine, Look.above(context, 8));

        buttons = new FlowLayout(context);
        answer = add(Look.action(context, R.drawable.ic_call, R.string.players_answer, false, view -> players.answer()));
        listen = add(Look.action(context, R.drawable.ic_listen, R.string.players_only_listen, false, view -> hub.answerCall(false)));
        decline = add(Look.action(context, R.drawable.ic_call_end, R.string.players_decline, true, view -> hub.players().declineCall()));
        mute = add(Look.action(context, R.drawable.ic_microphone, R.string.players_mute, false, view -> hub.setMuted(!hub.call().muted)));
        talk = add(Look.action(context, R.drawable.ic_microphone_off, R.string.players_hold_to_talk, false, null));
        camera = add(Look.action(context, R.drawable.ic_camera, R.string.players_camera_on, false, view -> hub.setCamera(!hub.call().camera)));
        turn = add(Look.action(context, R.drawable.ic_switch_camera, R.string.players_switch_camera, false, view -> hub.players().switchCamera()));
        present = add(Look.action(context, R.drawable.ic_show_screen, R.string.players_show_screen, false, view -> {
            if (hub.call().presenting) {
                hub.stopScreen();
            } else {
                hub.chooseScreen();
            }
        }));
        leave = add(Look.action(context, R.drawable.ic_call_end, R.string.players_leave_call, true, view -> hub.players().leaveCall()));
        holdToTalk();
        column.addView(buttons, Look.above(context, 12));
        sound = Look.column(context);
        column.addView(sound);
        show();
    }

    private Button add(Button button) {
        buttons.addView(button);
        return button;
    }

    @Override
    CharSequence title() {
        CallView call = hub.call();
        return call.withDevice.isEmpty() || !sameName(call.withName) ? call.withName : context.getString(R.string.players_joined_by_dot, call.withName, call.withDevice);
    }

    private boolean sameName(String name) {
        int count = 0;
        for (Overview.PlayerView view : hub.overview().players()) {
            count += view.player().name().equalsIgnoreCase(name) ? 1 : 0;
        }
        return count > 1;
    }

    // Push to talk: open only while something is really held

    private void holdToTalk() {
        talk.setOnTouchListener((view, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                talk(true);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                talk(false);
            }
            return true;
        });
        talk.setOnKeyListener((view, key, event) -> {
            if (key != KeyEvent.KEYCODE_SPACE && key != KeyEvent.KEYCODE_ENTER && key != KeyEvent.KEYCODE_DPAD_CENTER && key != KeyEvent.KEYCODE_BUTTON_A) {
                return false;
            }
            if (event.getRepeatCount() == 0) {
                talk(event.getAction() == KeyEvent.ACTION_DOWN);
            }
            return true;
        });
        talk.setOnFocusChangeListener((view, focused) -> {
            if (!focused) {
                talk(false);
            }
        });
        // TalkBack cannot hold: its double tap opens the microphone and closes it again.
        talk.setOnClickListener(view -> talk(!talking));
    }

    private void talk(boolean on) {
        if (on != talking) {
            talking = on;
            talk.setPressed(on);
            hub.setMuted(!on);
        }
    }

    @Override
    void lostFocus() {
        talk(false);
    }

    @Override
    void left() {
        talk(false);
    }

    // What the call looks like now

    @Override
    void changed() {
        show();
    }

    @Override
    void callChanged(CallView before) {
        if (hub.call().state == CallView.State.IDLE) {
            talking = false;
            players.post(() -> players.leave(this));
            return;
        }
        show();
        CallView call = hub.call();
        CallView.Member presenter = call.presenting ? null : call.member(call.presenter);
        if (presenter != null && !before.presenter.equals(call.presenter)) {
            theirs.announceForAccessibility(context.getString(R.string.players_is_showing, presenter.name()));
        }
        if (!before.viewers.containsAll(call.viewers)) {
            mine.announceForAccessibility(audienceNow(call));
        }
    }

    @Override
    void speakingChanged() {
        showPeople();
    }

    private static void visible(View view, boolean on) {
        view.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    private void show() {
        CallView call = hub.call();
        boolean active = call.state == CallView.State.ACTIVE, ringing = call.state == CallView.State.RINGING, push = hub.pushToTalk();
        state.setText(PlayersWords.callState(context, call));
        visible(answer, ringing);
        visible(listen, ringing);
        visible(decline, ringing);
        visible(mute, active && !push);
        visible(talk, active && push);
        visible(camera, active);
        visible(turn, active && call.camera);
        visible(present, active && hub.picture("", Picture.SCREEN) == null || call.presenting);
        visible(leave, !ringing);
        Look.say(mute, call.muted ? R.drawable.ic_microphone_off : R.drawable.ic_microphone, call.muted ? R.string.players_unmute : R.string.players_mute);
        Look.say(talk, call.muted ? R.drawable.ic_microphone_off : R.drawable.ic_microphone, call.muted ? R.string.players_hold_to_talk : R.string.players_they_hear_you);
        Look.say(camera, R.drawable.ic_camera, call.camera ? R.string.players_camera_off : R.string.players_camera_on);
        Look.say(present, R.drawable.ic_show_screen, call.presenting ? R.string.players_stop_presenting : R.string.players_show_screen);
        Look.say(leave, R.drawable.ic_call_end, active ? R.string.players_leave_call : R.string.players_cancel);
        showPeople();
        showCameras();
        showTheirs();
        showMine();
        showSound(active);
        players.titles();
    }

    private final class Person {
        final LinearLayout view = Look.line(context);
        final TextView name = Look.oneLine(Look.text(context, "", 15, R.color.brp_text)), about = Look.quiet(context, "");
        private boolean ringed = true;
        private Button remove;

        Person(CallView.Member member) {
            int side = Look.dp(context, 14);
            view.setPadding(side, Look.dp(context, 8), side, Look.dp(context, 8));
            view.setFocusable(true);
            LinearLayout words = Look.column(context);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            name.setMaxWidth(Look.dp(context, 180));
            words.addView(name);
            words.addView(about);
            view.addView(words);
            if (member != null) {
                LinearLayout.LayoutParams place = Look.small();
                place.setMarginStart(Look.dp(context, 8));
                remove = Look.confirmed(context, R.string.players_remove, R.string.players_tap_again, () -> hub.players().removeFromCall(member.id()));
                visible(remove, false);
                view.addView(remove, place);
            }
            ring(false);
        }

        private void ring(boolean on) {
            if (on != ringed) {
                ringed = on;
                view.setBackground(Look.ring(context, on));
            }
        }

        void show(String who, int words, boolean speaking) {
            name.setText(who);
            about.setText(words);
            about.setTextColor(context.getColor(speaking ? R.color.brp_status_online : R.color.brp_text_secondary));
            ring(speaking);
            if (remove != null) { // with one other person, leaving does the same
                visible(remove, hub.call().members.size() > 1 && hub.call().host.equals(hub.overview().myId()));
            }
        }
    }

    private Person person(String id, CallView.Member member) {
        Person person = shown.get(id);
        if (person == null) {
            person = new Person(member);
            shown.put(id, person);
            people.addView(person.view);
        }
        return person;
    }

    private void showPeople() {
        CallView call = hub.call();
        boolean active = call.state == CallView.State.ACTIVE;
        for (String id : new ArrayList<>(shown.keySet())) {
            if (!active || !id.isEmpty() && call.member(id) == null) {
                people.removeView(shown.remove(id).view);
            }
        }
        if (!active) {
            return;
        }
        boolean heard = hub.speaking().contains("") && !call.muted;
        person("", null).show(context.getString(R.string.players_you), call.muted ? R.string.players_muted : heard ? R.string.players_speaking : R.string.players_microphone_on, heard);
        for (CallView.Member member : call.members) {
            boolean speaking = hub.speaking().contains(member.id()) && !member.muted();
            int words = !member.joined() ? R.string.players_ringing
                    : member.away() || member.link() == CallView.LinkState.FAILED ? R.string.players_reconnecting
                    : member.link() == CallView.LinkState.UNREACHABLE ? R.string.players_unreachable
                    : member.link() != CallView.LinkState.CONNECTED ? R.string.players_connecting
                    : member.muted() ? R.string.players_muted
                    : speaking ? R.string.players_speaking : R.string.players_microphone_on;
            person(member.id(), member).show(member.name(), words, speaking);
        }
    }

    // Pictures

    @Override
    void pictureChanged(String device, String kind) {
        if (kind.equals(Picture.SCREEN) && !device.isEmpty()) {
            theirsDrawn = "";
        } else if (kind.equals(Picture.SCREEN)) {
            mineDrawn = "";
        }
        show();
    }

    private void showCameras() {
        CallView call = hub.call();
        List<String> wanted = new ArrayList<>();
        if (call.camera && hub.picture("", Picture.CAMERA) != null) {
            wanted.add("");
        }
        for (CallView.Member member : call.members) {
            if (member.camera() && member.joined() && hub.picture(member.id(), Picture.CAMERA) != null) {
                wanted.add(member.id());
            }
        }
        List<Object> now = new ArrayList<>();
        for (int i = 0; i < cameras.getChildCount(); i++) {
            now.add(cameras.getChildAt(i).getTag());
        }
        List<Object> pictures = new ArrayList<>();
        for (String device : wanted) {
            pictures.add(hub.picture(device, Picture.CAMERA));
        }
        if (now.equals(pictures)) {
            return;
        }
        cameras.removeAllViews();
        cameras.setChildWidth(Look.dp(context, 150));
        for (String device : wanted) {
            Picture picture = hub.picture(device, Picture.CAMERA);
            PictureView view = new PictureView(context, picture, Look.dp(context, 200));
            view.setTag(picture);
            String name = device.isEmpty() ? context.getString(R.string.players_you) : call.member(device).name();
            view.setContentDescription(context.getString(R.string.players_camera_of, name));
            cameras.addView(view);
        }
    }

    /** What someone else shows. It is received only while this person watches. */
    private void showTheirs() {
        CallView call = hub.call();
        CallView.Member presenter = call.presenting ? null : call.member(call.presenter);
        Picture picture = presenter != null && call.watching ? hub.picture(presenter.id(), Picture.SCREEN) : null;
        String wanted = presenter == null ? "none" : presenter.id() + call.watching + System.identityHashCode(picture);
        if (wanted.equals(theirsDrawn)) {
            return;
        }
        theirsDrawn = wanted;
        theirs.removeAllViews();
        if (presenter == null) {
            return;
        }
        String words = context.getString(R.string.players_is_showing, presenter.name());
        TextView who = Look.text(context, words, 16, R.color.brp_text);
        theirs.addView(who);
        FlowLayout row = new FlowLayout(context);
        if (picture != null) {
            PictureView view = new PictureView(context, picture, Look.dp(context, 320));
            view.setContentDescription(words);
            view.setOnClickListener(pressed -> players.open(new PicturePage(players, presenter.id(), words)));
            LinearLayout.LayoutParams place = Look.above(context, 8);
            place.gravity = Gravity.CENTER_HORIZONTAL;
            theirs.addView(view, place);
            row.addView(Look.main(context, R.string.players_enlarge, pressed -> players.open(new PicturePage(players, presenter.id(), words))));
            row.addView(Look.plain(context, R.string.players_stop_watching, pressed -> hub.players().watch(false)));
        } else {
            row.addView(Look.main(context, R.string.players_watch, pressed -> hub.players().watch(true)));
        }
        theirs.addView(row, Look.above(context, 8));
    }

    private String audienceNow(CallView call) {
        List<String> names = new ArrayList<>();
        for (String viewer : call.viewers) {
            CallView.Member member = call.member(viewer);
            if (member != null) {
                names.add(member.name());
            }
        }
        return names.isEmpty() ? context.getString(R.string.players_presenting_nobody) : context.getString(R.string.players_presenting_to, String.join(", ", names));
    }

    /** This person's own screen: first only here, then for who may watch. */
    private void showMine() {
        CallView call = hub.call();
        Picture picture = hub.picture("", Picture.SCREEN);
        StringBuilder wanted = new StringBuilder().append(System.identityHashCode(picture)).append(call.presenting).append(call.viewers).append(call.presenter);
        for (CallView.Member member : call.members) {
            wanted.append(member.id()).append(member.joined());
        }
        if (wanted.toString().equals(mineDrawn)) {
            return;
        }
        mineDrawn = wanted.toString();
        mine.removeAllViews();
        mine.setBackground(null);
        if (picture == null) {
            audience.clear();
            return;
        }
        int pad = Look.dp(context, 14);
        mine.setPadding(pad, pad, pad, pad);
        mine.setBackground(Look.card(context));
        if (call.presenting) {
            mine.addView(Look.text(context, audienceNow(call), 15, R.color.brp_text));
        } else {
            TextView look = Look.text(context, context.getString(R.string.players_look_first), 17, R.color.brp_text);
            look.setTypeface(Typeface.DEFAULT_BOLD);
            Look.headingFor(look);
            mine.addView(look);
            PictureView preview = new PictureView(context, picture, Look.dp(context, 200));
            preview.setContentDescription(context.getString(R.string.players_what_others_see));
            LinearLayout.LayoutParams place = Look.above(context, 8);
            place.gravity = Gravity.CENTER_HORIZONTAL;
            mine.addView(preview, place);
            mine.addView(Look.body(context, R.string.players_screen_warning), Look.above(context, 8));
            mine.post(() -> mine.requestRectangleOnScreen(new android.graphics.Rect(0, 0, mine.getWidth(), mine.getHeight())));
            CallView.Member presenter = call.member(call.presenter);
            if (presenter != null) {
                mine.addView(Look.quiet(context, context.getString(R.string.players_takes_place, presenter.name())), Look.above(context, 8));
            }
        }
        List<CallView.Member> joined = new ArrayList<>();
        for (CallView.Member member : call.members) {
            if (member.joined()) {
                joined.add(member);
            }
        }
        Button start = Look.main(context, R.string.players_start_showing, pressed -> show(joined));
        if (joined.size() > 1) {
            TextView who = Look.heading(context, R.string.players_who_may_watch);
            mine.addView(who);
            if (audience.isEmpty()) {
                joined.forEach(member -> audience.add(member.id()));
            }
            for (CallView.Member member : joined) {
                CheckBox box = new CheckBox(context);
                box.setText(member.name());
                box.setTextSize(16);
                box.setTextColor(context.getColor(R.color.brp_text));
                box.setMinHeight(Look.dp(context, 48));
                box.setChecked(audience.contains(member.id()));
                box.setOnCheckedChangeListener((view, on) -> {
                    if (on) {
                        audience.add(member.id());
                    } else {
                        audience.remove(member.id());
                    }
                    if (hub.call().presenting) {
                        show(joined);
                    } else {
                        start.setEnabled(!audience.isEmpty());
                    }
                });
                mine.addView(box, Look.wide());
            }
        }
        if (!call.presenting) {
            mine.addView(start, Look.above(context, 12));
            mine.addView(Look.plain(context, R.string.players_cancel, pressed -> hub.stopScreen()), Look.above(context, 8));
        }
    }

    /** Who joins later sees it too only when nobody was left out. */
    private void show(List<CallView.Member> joined) {
        boolean everyone = joined.size() < 2 || audience.size() >= joined.size();
        hub.players().present(everyone ? null : new ArrayList<>(audience));
    }

    // Sound, and who else to call in

    private void showSound(boolean active) {
        CallView call = hub.call();
        List<Overview.PlayerView> others = new ArrayList<>();
        if (active && call.host.equals(hub.overview().myId()) && call.members.size() < Protocol.MAX_IN_CALL - 1) {
            for (Overview.PlayerView view : hub.overview().players()) {
                if (view.canTalk() && !view.player().blocked() && call.member(view.player().id()) == null) {
                    others.add(view);
                }
            }
        }
        StringBuilder wanted = new StringBuilder().append(active).append(hub.audio().outputs());
        others.forEach(view -> wanted.append(view.player().id()));
        if (wanted.toString().equals(soundDrawn)) {
            return;
        }
        soundDrawn = wanted.toString();
        sound.removeAllViews();
        if (!active) {
            return;
        }
        if (!others.isEmpty()) {
            sound.addView(Look.heading(context, R.string.players_call_in));
            for (Overview.PlayerView view : others) {
                Button button = Look.plain(context, R.string.players_call, pressed -> hub.players().addToCall(view.player().id()));
                button.setText(context.getString(R.string.players_joined_by_dot, view.player().name(), view.player().device()));
                sound.addView(button, Look.above(context, 8));
            }
        }
        sound.addView(Look.heading(context, R.string.players_sound_of_call));
        SettingsPage.sound(context, hub, sound, this::show);
    }

    /** What someone shows, as large as the view. It is only looked at: nothing done here reaches their device. */
    private static final class PicturePage extends Page {
        private final String device;
        private final String words;
        private final FrameLayout place;
        private Picture picture;

        PicturePage(PlayersView players, String device, String words) {
            super(players);
            this.device = device;
            this.words = words;
            place = new FrameLayout(context);
            place.setBackgroundColor(0xFF000000);
            view = place;
        }

        @Override
        CharSequence title() {
            return words;
        }

        @Override
        boolean fills() {
            return true;
        }

        @Override
        void changed() {
            CallView call = hub.call();
            Picture now = call.watching && call.presenter.equals(device) ? hub.picture(device, Picture.SCREEN) : null;
            if (now == null) {
                players.post(() -> players.leave(this));
                return;
            }
            if (now == picture) {
                return;
            }
            picture = now;
            place.removeAllViews();
            PictureView shown = new PictureView(context, now, 0);
            shown.allowZoom();
            shown.setContentDescription(words);
            place.addView(shown, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            LinearLayout corner = Look.line(context);
            corner.setBackground(Look.filled(context, R.color.brp_window, 24));
            android.widget.ImageButton mute = Look.icon(context, R.drawable.ic_microphone, R.string.players_mute, pressed -> hub.setMuted(!hub.call().muted));
            mute.setTag("mute");
            corner.addView(mute);
            corner.addView(Look.icon(context, R.drawable.ic_close, R.string.players_smaller, pressed -> players.back()));
            FrameLayout.LayoutParams at = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
            int margin = Look.dp(context, 12);
            at.setMargins(margin, margin, margin, margin);
            place.addView(corner, at);
            showMute();
        }

        private void showMute() {
            android.widget.ImageButton mute = place.findViewWithTag("mute");
            if (mute != null) {
                boolean muted = hub.call().muted;
                mute.setVisibility(hub.pushToTalk() ? View.GONE : View.VISIBLE);
                Look.picture(mute, muted ? R.drawable.ic_microphone_off : R.drawable.ic_microphone, muted ? R.string.players_unmute : R.string.players_mute);
            }
        }

        @Override
        void callChanged(CallView before) {
            changed();
            showMute();
        }

        @Override
        void pictureChanged(String device, String kind) {
            changed();
        }
    }
}
