package com.limelight.brp.players;

import static com.limelight.brp.players.Device.until;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.Manifest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.SystemClock;

import androidx.test.platform.app.InstrumentationRegistry;

import com.limelight.brp.players.CallView.State;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** Two players' sessions on one phone: real keys, TLS, databases and WebRTC. */
public class PlayersTest {
    private final List<Device> devices = new ArrayList<>();

    @Before
    public void supported() {
        assumeTrue(Build.VERSION.SDK_INT >= 26);
        Device.allow(Manifest.permission.RECORD_AUDIO);
    }

    @After
    public void stop() {
        for (Device device : devices) {
            device.stop();
            device.forget();
        }
    }

    private Device device(String name) {
        Device device = new Device(name);
        device.forget();
        devices.add(device);
        return device.start();
    }

    @Test
    public void invitationsWorkOnceAndOnlyForTheirOwnDevice() throws Exception {
        Device ana = device("Ana"), bia = device("Bia"), caio = device("Caio");
        String uri = ana.invitation();
        Protocol.Invite invite = Protocol.Invite.fromUri(uri), other = Protocol.Invite.fromUri(caio.invitation());
        assertEquals("refused: unknown", bia.redeem(new Protocol.Invite(invite.id(), "guess", invite.device(), "Ana", invite.addresses(), invite.expires()).toUri()));
        assertEquals("refused: interrupted", bia.redeem(new Protocol.Invite(invite.id(), invite.secret(), invite.device(), "Ana", other.addresses(), invite.expires()).toUri()));
        assertTrue(ana.asked.isEmpty() && caio.asked.isEmpty());
        ana.befriend(bia);
        assertEquals("Bia", ana.overview.player(bia.id()).player().name());
        String revoked = ana.invitation();
        ana.players.revoke(Protocol.Invite.fromUri(revoked).id());
        assertEquals("refused: unknown", caio.redeem(revoked));
        assertEquals("one friend each", 1, ana.overview.players().size());
    }

    @Test
    public void messagesArriveOnceAndWaitForWhoIsAway() {
        Device ana = device("Ana"), bia = device("Bia");
        ana.befriend(bia);
        String text = "Olá 👋🏽 שלום\n<b>not bold</b>";
        ana.players.write(bia.id(), text, "");
        until("it is delivered", () -> ana.messages(bia.id()).get(0).state().equals("delivered"));
        assertEquals(text, bia.arrived.get(0).text());
        bia.players.write(ana.id(), "answer", bia.arrived.get(0).id());
        until("the answer arrives", () -> !ana.arrived.isEmpty());
        assertEquals(ana.messages(bia.id()).get(0).id(), ana.arrived.get(0).replyTo());

        int port = bia.overview.port();
        bia.stop();
        until("she is away", () -> !ana.online(bia.id()));
        ana.players.write(bia.id(), "for later", "");
        until("it waits", () -> ana.messages(bia.id()).size() == 3);
        assertEquals("waiting", ana.messages(bia.id()).get(2).state());
        Device back = new Device("Bia", port);
        devices.add(back);
        back.start();
        until("it is delivered", 30, () -> ana.messages(bia.id()).get(2).state().equals("delivered"));
        assertEquals(1, back.arrived.size());
        assertEquals(3, back.messages(ana.id()).size());
    }

    @Test
    public void aLongAbsenceLosesAndReordersNothing() {
        Device ana = device("Ana"), bia = device("Bia");
        ana.befriend(bia);
        int port = bia.overview.port();
        bia.stop();
        until("she is away", () -> !ana.online(bia.id()));
        List<String> said = new ArrayList<>();
        for (int i = 1; i < Store.MAX_QUEUED; i++) {
            said.add("message " + i);
            ana.players.write(bia.id(), "message " + i, "");
        }
        Device back = new Device("Bia", port);
        devices.add(back);
        back.start();
        until("she is back", 30, () -> ana.online(bia.id()));
        ana.players.write(bia.id(), "and one more", "");
        said.add("and one more");
        until("everything arrives", 60, () -> back.arrived.size() >= said.size());
        List<String> arrived = new ArrayList<>();
        for (ChatMessage message : back.arrived) {
            arrived.add(message.text());
        }
        assertEquals(said, arrived);
    }

    @Test
    public void aRemovedPlayerIsShutOut() {
        Device ana = device("Ana"), bia = device("Bia");
        ana.befriend(bia);
        ana.players.removePlayer(bia.id());
        until("she is told", () -> "removed".equals(bia.overview.player(ana.id()).problem()));
        bia.players.write(ana.id(), "still there?", "");
        bia.players.networkChanged();
        until("it waits", () -> bia.messages(ana.id()).size() == 1);
        until("she is gone from the list", () -> ana.overview.players().isEmpty());
        assertTrue(ana.arrived.isEmpty());
    }

    @Test
    public void groupsPassMessagesOnAndForgetRemovedMembers() {
        Device ana = device("Ana"), bia = device("Bia"), caio = device("Caio");
        ana.befriend(bia);
        ana.befriend(caio);
        ana.players.createGroup("Friday", List.of(bia.id(), caio.id()));
        for (Device guest : List.of(bia, caio)) {
            until("the invitation arrives", () -> guest.overview.groups().size() == 1);
            guest.players.answerGroup(guest.overview.groups().get(0).id(), true);
        }
        String group = ana.overview.groups().get(0).id();
        until("everyone is in", () -> bia.overview.group(group).members().size() == 3 && caio.overview.group(group).members().size() == 3);
        bia.players.write(group, "hello all", "");
        until("it reaches both", () -> !ana.arrived.isEmpty() && !caio.arrived.isEmpty());
        assertEquals("Bia", caio.arrived.get(0).authorName());
        ana.players.removeFromGroup(group, caio.id());
        until("he is out", () -> caio.overview.group(group).state().equals(Group.ENDED));
        ana.players.write(group, "without Caio", "");
        until("it reaches Bia", () -> bia.arrived.size() == 1);
        assertEquals(1, caio.arrived.size());
    }

    @Test
    public void callsConnectAgainAndAgain() {
        Device ana = device("Ana"), bia = device("Bia");
        ana.befriend(bia);
        for (int round = 0; round < 3; round++) {
            Device caller = round % 2 == 0 ? ana : bia, callee = round % 2 == 0 ? bia : ana;
            caller.players.call(callee.id(), false);
            until("it rings", () -> callee.call.state == State.RINGING);
            callee.players.acceptCall(true);
            until("they are connected", 30, () -> caller.connected(callee.id()) && callee.connected(caller.id()));
            callee.players.setMuted(true);
            until("the mute is seen", () -> caller.call.members.get(0).muted());
            // Both share one microphone here, which older versions give to one recorder at a time.
            assertTrue(!caller.call.muted || Build.VERSION.SDK_INT < 29);
            caller.players.leaveCall();
            until("it is over", () -> caller.call.state == State.IDLE && callee.call.state == State.IDLE);
            assertEquals("ended", callee.call.ended);
        }
        assertTrue("the conversation goes on", ana.online(bia.id()));
    }

    @Test
    public void aMutedMicrophoneStaysClosed() {
        Device ana = device("Ana"), bia = device("Bia");
        ana.befriend(bia);
        ana.players.call(bia.id(), false);
        until("it rings", () -> bia.call.state == State.RINGING);
        ana.players.setMuted(true);
        bia.players.acceptCall(false);
        until("they are connected", 30, () -> ana.connected(bia.id()) && bia.connected(ana.id()));
        SystemClock.sleep(500);
        assertEquals(0, recorders());
        bia.players.setMuted(false);
        until("it opens", () -> recorders() == 1);
        bia.players.setMuted(true);
        until("it closes", () -> recorders() == 0);
    }

    /** Newer versions let two recorders share the microphone, so there it cannot be taken. */
    @Test
    public void aTakenMicrophoneCanBeTriedAgain() {
        assumeTrue(Build.VERSION.SDK_INT < 29);
        Device ana = device("Ana"), bia = device("Bia");
        ana.befriend(bia);
        AudioRecord other = new AudioRecord(MediaRecorder.AudioSource.MIC, 8000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, 8000);
        other.startRecording();
        try {
            ana.players.call(bia.id(), false);
            until("it rings", () -> bia.call.state == State.RINGING);
            bia.players.acceptCall(false);
            until("they are connected", 30, () -> ana.connected(bia.id()) && bia.connected(ana.id()));
            until("she goes on without it", () -> ana.call.muted);
            ana.players.setMuted(false);
            until("it fails again", () -> ana.ended.size() == 2);
            assertTrue(ana.call.muted);
        } finally {
            other.release();
        }
        ana.players.setMuted(false);
        until("it opens", () -> recorders() == 1);
        assertEquals(State.ACTIVE, ana.call.state);
    }

    @Test
    public void oneLeavesAndTheOthersGoOnTalking() {
        assumeTrue("three microphones in one phone", Build.VERSION.SDK_INT >= 29);
        Device ana = device("Ana"), bia = device("Bia"), caio = device("Caio");
        ana.befriend(bia);
        ana.befriend(caio);
        ana.players.createGroup("Friday", List.of(bia.id(), caio.id()));
        for (Device guest : List.of(bia, caio)) {
            until("the invitation arrives", () -> guest.overview.groups().size() == 1);
            guest.players.answerGroup(guest.overview.groups().get(0).id(), true);
        }
        String group = ana.overview.groups().get(0).id();
        until("everyone is in", () -> bia.overview.group(group).members().size() == 3 && caio.overview.group(group).members().size() == 3);
        ana.players.callGroup(group, false);
        for (Device guest : List.of(bia, caio)) {
            until("it rings", () -> guest.call.state == State.RINGING);
            guest.players.acceptCall(true);
        }
        until("they are connected", 30, () -> ana.connected(bia.id()) && ana.connected(caio.id()) && bia.connected(caio.id()));
        until("each one records", () -> recorders() == 3);
        caio.players.leaveCall();
        until("he is out", () -> ana.call.joinedCount() == 2 && bia.call.joinedCount() == 2);
        until("two go on", () -> recorders() == 2);
        assertTrue(ana.connected(bia.id()) && bia.connected(ana.id()));
    }

    private static int recorders() {
        return InstrumentationRegistry.getInstrumentation().getTargetContext().getSystemService(AudioManager.class)
                .getActiveRecordingConfigurations().size();
    }
}
