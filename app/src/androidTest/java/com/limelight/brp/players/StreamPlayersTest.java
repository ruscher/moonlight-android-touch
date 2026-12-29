package com.limelight.brp.players;

import static com.limelight.brp.players.Device.until;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import android.Manifest;
import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import androidx.test.platform.app.InstrumentationRegistry;

import com.limelight.R;
import com.limelight.StandInStream;
import com.limelight.brp.players.CallView.State;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

/** Players over the real stream screen: what reaches the computer, and what never may. */
public class StreamPlayersTest {
    private final Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
    private PlayersHub hub;
    private Device friend;
    private StandInStream stream;

    @Before
    public void play() {
        assumeTrue(Build.VERSION.SDK_INT >= 29);
        Device.allow(Manifest.permission.RECORD_AUDIO);
        instrumentation.runOnMainSync(() -> hub = PlayersHub.get(instrumentation.getTargetContext()));
        assumeTrue("only where nobody uses Players", !hub.enabled());
        instrumentation.runOnMainSync(() -> hub.turnOn("Rafa"));
        friend = new Device("Friend");
        friend.forget();
        friend.start();
        stream = StandInStream.open(instrumentation);
        until("the stream is up", stream::connected);
        until("Players is on", () -> hub.overview().state() == Overview.State.ON);
        String uri = friend.invitation();
        instrumentation.runOnMainSync(() -> hub.players().acceptInvite(uri, new Players.Redeemed() {
            @Override
            public void waiting(String name, String code) {
            }

            @Override
            public void done(String device, String reason) {
            }
        }));
        until("the request arrives", () -> !friend.asked.isEmpty());
        friend.players.answerPair(friend.asked.get(0).id(), true);
        until("they are connected", () -> friend.online(hub.overview().myId()));
        SystemClock.sleep(1500); // the stream hides the bars of the system
    }

    @After
    public void stop() {
        if (friend == null) {
            return;
        }
        instrumentation.runOnMainSync(() -> {
            hub.players().leaveCall();
            hub.players().removePlayer(friend.id());
        });
        until("the friend is forgotten", () -> hub.overview().players().isEmpty());
        instrumentation.runOnMainSync(() -> {
            hub.turnOff();
            stream.game.finish();
        });
        friend.stop();
        friend.forget();
    }

    @Test
    public void aCallLeavesTheGameAlone() throws Exception {
        String me = hub.overview().myId();
        key(KeyEvent.KEYCODE_A);
        assertEquals("the game has the keys", List.of("down A", "up A"), take());

        friend.players.call(me, false);
        until("it rings", () -> hub.call().state == State.RINGING);
        shot("ringing");
        key(KeyEvent.KEYCODE_ENTER);
        assertEquals("ringing takes no key", 2, take().size());
        assertEquals(State.RINGING, hub.call().state);
        tap(R.string.players_answer);
        until("they talk", 30, () -> friend.connected(me));
        assertTrue("the taps stay here", take().isEmpty());
        assertEquals("the friend hears Rafa", false, friend.call.members.get(0).muted());
        shot("in-call");
        tap(R.string.players_mute);
        until("the mute is seen", () -> friend.call.members.get(0).muted());

        instrumentation.sendKeySync(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W));
        assertEquals(List.of("down W"), take());
        friend.write(me, "look behind you", "");
        until("the message arrives", () -> hub.overview().unreadCount() == 1);
        tap(find(view -> view.isShown() && view instanceof TextView label && label.getText().toString().contains("1 new message")));
        tap(R.string.players_back);
        tap("look behind you");
        instrumentation.sendKeySync(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_W));
        assertEquals("what was held is released", List.of("up W"), take());
        shot("panel");
        EditText field = (EditText) find(view -> view instanceof EditText && view.isShown());
        tap(field);
        typeFirst(field);
        key(KeyEvent.KEYCODE_2);
        key(KeyEvent.KEYCODE_ENTER);
        SystemClock.sleep(800);
        shot("typed");
        until("the answer arrives", () -> !friend.arrived.isEmpty());
        assertEquals("42", friend.arrived.get(0).text().trim());
        assertTrue("nothing typed or tapped reaches the computer: " + stream.sent, take().isEmpty());

        key(KeyEvent.KEYCODE_BACK); // the keyboard
        SystemClock.sleep(800);
        tap(R.string.players_back_to_game); // anywhere on the game
        SystemClock.sleep(500);
        key(KeyEvent.KEYCODE_A);
        assertEquals("the game has the keys again", List.of("down A", "up A"), take());

        instrumentation.runOnMainSync(() -> stream.game.finish());
        SystemClock.sleep(1500);
        assertEquals("the call goes on without the game", State.ACTIVE, hub.call().state);
        assertTrue(friend.connected(me));
    }

    @Test
    public void aCallGivenUpIsToldAsMissed() {
        List<String> told = new CopyOnWriteArrayList<>();
        PlayersHub.Listener listener = new PlayersHub.Listener() {
            @Override
            public void told(String text) {
                told.add(text);
            }
        };
        instrumentation.runOnMainSync(() -> hub.add(listener));
        friend.players.call(hub.overview().myId(), false);
        until("it rings", () -> hub.call().state == State.RINGING);
        friend.players.leaveCall();
        until("it is told", () -> told.contains(instrumentation.getTargetContext().getString(R.string.players_missed, "Friend")));
        instrumentation.runOnMainSync(() -> hub.remove(listener));
    }

    @Test
    public void whatWasTypedOutlivesTheSession() {
        AtomicReference<PlayersView> view = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            view.set(new PlayersView(stream.game, new PlayersView.Host() {
                @Override
                public Activity activity() {
                    return stream.game;
                }

                @Override
                public void close() {
                }

                @Override
                public boolean overGame() {
                    return false;
                }

                @Override
                public void fill(boolean all) {
                }
            }));
            stream.game.addContentView(view.get(), new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            view.get().showConversation(friend.id());
        });
        EditText field = field();
        instrumentation.runOnMainSync(() -> field.setText("for later"));
        instrumentation.runOnMainSync(() -> {
            hub.turnOff();
            hub.turnOn(null);
        });
        until("Players is on again", 30, () -> hub.overview().state() == Overview.State.ON);
        instrumentation.runOnMainSync(() -> view.get().showConversation(friend.id()));
        assertEquals("for later", field().getText().toString());
        until("they are connected", 30, () -> friend.online(hub.overview().myId()));
        tap(R.string.players_send);
        until("it arrives", () -> !friend.arrived.isEmpty());
        until("the field is empty", () -> field().length() == 0);
    }

    /** The place to write in the conversation that is open. */
    private EditText field() {
        AtomicReference<View> field = new AtomicReference<>();
        until("a place to write", () -> {
            field.set(find(view -> view instanceof EditText && view.isShown()));
            return field.get() != null;
        });
        return (EditText) field.get();
    }

    @Test
    public void musicLeavesTheCallOn() {
        String me = hub.overview().myId();
        friend.players.call(me, false);
        until("it rings", () -> hub.call().state == State.RINGING);
        tap(R.string.players_answer);
        until("they talk", 30, () -> hub.call().state == State.ACTIVE && friend.connected(me));
        instrumentation.waitForIdleSync();

        AudioManager manager = (AudioManager) instrumentation.getContext().getSystemService(Context.AUDIO_SERVICE);
        List<Integer> told = new CopyOnWriteArrayList<>();
        AudioFocusRequest alarm = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
                .setOnAudioFocusChangeListener(change -> {
                }, new Handler(Looper.getMainLooper())).build();
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, manager.requestAudioFocus(alarm));
        until("an alarm closes the microphone", () -> friend.call.members.get(0).muted());
        AudioFocusRequest music = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setOnAudioFocusChangeListener(told::add, new Handler(Looper.getMainLooper())).build();
        assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, manager.requestAudioFocus(music));
        try {
            until("the call takes the sound back", () -> !told.isEmpty());
            assertEquals("the music only plays softer", AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, (int) told.get(0));
            until("the microphone opens again", () -> !friend.call.members.get(0).muted());
            SystemClock.sleep(500);
            assertFalse("and stays open", friend.call.members.get(0).muted());
            tap(R.string.players_mute);
            until("the mute is seen", () -> friend.call.members.get(0).muted());
            tap(R.string.players_unmute);
            until("and undone", () -> !friend.call.members.get(0).muted());
        } finally {
            manager.abandonAudioFocusRequest(music);
            manager.abandonAudioFocusRequest(alarm);
        }
    }

    private List<String> take() {
        instrumentation.waitForIdleSync();
        List<String> sent = List.copyOf(stream.sent);
        stream.sent.clear();
        return sent;
    }

    /**
     * Types a 4 that stands alone. Android types a key itself when a keyboard that is still starting answers late,
     * and the keyboard types it once more.
     */
    private void typeFirst(EditText field) {
        for (int tries = 0; tries < 10; tries++) {
            key(KeyEvent.KEYCODE_4);
            SystemClock.sleep(3000);
            if (field.getText().toString().equals("4")) {
                return;
            }
            instrumentation.runOnMainSync(() -> field.setText(""));
        }
        fail("the keyboard does not answer in time");
    }

    private void key(int code) {
        instrumentation.sendKeyDownUpSync(code);
    }

    private interface Wanted {
        boolean is(View view);
    }

    private View find(Wanted wanted) {
        AtomicReference<View> found = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> found.set(find(stream.game.getWindow().getDecorView(), wanted)));
        return found.get();
    }

    private static View find(View view, Wanted wanted) {
        if (wanted.is(view)) {
            return view;
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), wanted);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private void tap(int words) {
        tap(instrumentation.getTargetContext().getString(words));
    }

    private void tap(String text) {
        AtomicReference<View> found = new AtomicReference<>();
        until("shown: " + text, () -> {
            found.set(find(view -> view.isShown() && (text.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())
                    || view instanceof TextView label && text.contentEquals(label.getText()))));
            return found.get() != null && found.get().getWidth() > 0;
        });
        tap(found.get());
    }

    private void tap(View view) {
        Rect place = new Rect();
        instrumentation.runOnMainSync(() -> {
            int[] at = new int[2];
            view.getLocationOnScreen(at);
            place.set(at[0], at[1], at[0] + view.getWidth(), at[1] + view.getHeight());
        });
        long now = SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            instrumentation.sendPointerSync(MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, place.centerX(), place.centerY(), 0));
        }
    }

    private void shot(String name) throws Exception {
        if (InstrumentationRegistry.getArguments().getString("shots") == null) {
            return;
        }
        SystemClock.sleep(600);
        Bitmap screen = instrumentation.getUiAutomation().takeScreenshot();
        try (FileOutputStream out = new FileOutputStream(new File(instrumentation.getTargetContext().getExternalFilesDir(null), name + ".png"))) {
            screen.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }
}
