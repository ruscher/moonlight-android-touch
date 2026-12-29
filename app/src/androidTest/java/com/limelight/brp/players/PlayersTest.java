package com.limelight.brp.players;

import static com.limelight.brp.players.Device.until;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.Manifest;
import android.database.sqlite.SQLiteDatabase;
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

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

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

    /** {@code device} again, after its program was closed. */
    private Device back(Device device) {
        Device back = new Device(device.name, device.overview.port());
        devices.add(back);
        return back.start();
    }

    /** A group of Ana's that Bia and Caio are in. */
    private static String group(Device ana, Device bia, Device caio) {
        ana.befriend(bia);
        ana.befriend(caio);
        ana.players.createGroup("Friday", List.of(bia.id(), caio.id()));
        for (Device guest : List.of(bia, caio)) {
            until("the invitation arrives", () -> guest.overview.groups().size() == 1);
            guest.players.answerGroup(guest.overview.groups().get(0).id(), true);
        }
        String group = ana.overview.groups().get(0).id();
        until("everyone is in", () -> bia.overview.group(group).members().size() == 3 && caio.overview.group(group).members().size() == 3);
        return group;
    }

    private static void inState(Device device, String group, String state) {
        until(device.name + " is " + state, 30, () -> device.overview.group(group) != null && device.overview.group(group).state().equals(state));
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

    /** Given up while the other device is still being reached, which here waits for it. */
    @Test
    public void anInvitationGivenUpAsksNobody() throws Exception {
        Device ana = device("Ana"), bia = device("Bia");
        Protocol.Invite invite = Protocol.Invite.fromUri(ana.invitation());
        List<String> done = new CopyOnWriteArrayList<>();
        try (ServerSocket between = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            String address = "127.0.0.1:" + between.getLocalPort();
            bia.players.acceptInvite(new Protocol.Invite(invite.id(), invite.secret(), invite.device(), "Ana", List.of(address), invite.expires()).toUri(), new Players.Redeemed() {
                @Override
                public void waiting(String name, String code) {
                }

                @Override
                public void done(String device, String reason) {
                    done.add(device);
                }
            });
            try (Socket near = between.accept(); Socket far = new Socket("127.0.0.1", ana.overview.port())) {
                bia.players.cancelInvite();
                SystemClock.sleep(500);
                carry(near, far);
                carry(far, near);
                SystemClock.sleep(3000);
            }
        }
        assertTrue("nobody is asked", ana.asked.isEmpty() && done.isEmpty() && bia.overview.players().isEmpty());
    }

    private static void carry(Socket from, Socket to) {
        new Thread(() -> {
            byte[] some = new byte[4096];
            try {
                for (int read = from.getInputStream().read(some); read >= 0; read = from.getInputStream().read(some)) {
                    to.getOutputStream().write(some, 0, read);
                }
                to.shutdownOutput();
            } catch (IOException e) {
                // One of the two ends closed: nothing more to carry.
            }
        }).start();
    }

    @Test
    public void aSlowStrangerIsNotWaitedFor() throws IOException {
        Device ana = device("Ana");
        try (Socket stranger = new Socket(InetAddress.getLoopbackAddress(), ana.overview.port())) {
            stranger.getOutputStream().write(new byte[]{22, 3, 1, 32, 0}); // a TLS record of 8 KB begins
            stranger.setSoTimeout(1000);
            long until = SystemClock.elapsedRealtime() + 15_000;
            boolean open = true;
            while (open && SystemClock.elapsedRealtime() < until) {
                try {
                    stranger.getOutputStream().write(1);
                    open = stranger.getInputStream().read() >= 0;
                } catch (SocketTimeoutException e) {
                    continue;
                } catch (IOException e) {
                    open = false;
                }
            }
            assertFalse("its place is free again", open);
        }
    }

    /** Android's own parser follows brackets that its other quotes and its comments hide. */
    @Test
    public void hiddenNestingIsRefused() {
        String deep = "[".repeat(60_000);
        for (String start : new String[]{"{'\"':", "{//\"\n\"t\":", "{/*\"*/\"t\":", "{#\"\n\"t\":", "{\"t\":[a\",", "{\"t\":"}) {
            assertThrows(start, Protocol.Refused.class, () -> Protocol.decode((start + deep).getBytes(StandardCharsets.UTF_8)));
        }
    }

    @Test
    public void aDamagedFileIsToldAndKeptWhenStartingOver() throws IOException {
        Device dora = new Device("Dora");
        devices.add(dora);
        dora.forget();
        byte[] damaged = "not a database ".repeat(1000).getBytes(StandardCharsets.UTF_8);
        Files.write(dora.file.toPath(), damaged);
        dora.players.start();
        until("it is told", () -> dora.overview.state() == Overview.State.DAMAGED);
        assertArrayEquals(damaged, Files.readAllBytes(dora.file.toPath()));

        Store.setAside(dora.file);
        Device again = new Device("Dora");
        devices.add(again);
        again.start();
        File aside = new File(dora.file.getPath() + ".damaged");
        assertArrayEquals(damaged, Files.readAllBytes(aside.toPath()));
        assertTrue(aside.delete());
    }

    @Test
    public void aSearchThatNeverBeganCanEnd() {
        Loop loop = new Loop();
        new Discovery(InstrumentationRegistry.getInstrumentation().getTargetContext(), loop, "0".repeat(64), 1, (start, address) -> {
        }).stop();
        loop.close();
    }

    @Test
    public void onlyWhatChangedLooksNew() {
        Device ana = device("Ana"), bia = device("Bia");
        ana.befriend(bia);
        until("her abilities are known", () -> ana.overview.player(bia.id()).canTalk());
        Overview before = ana.overview;
        ana.players.setQuiet(bia.id(), true);
        until("she is quiet", () -> ana.overview.quiet().contains(bia.id()));
        assertEquals(before.players(), ana.overview.players());
    }

    @Test
    public void messagesArriveOnceAndWaitForWhoIsAway() {
        Device ana = device("Ana"), bia = device("Bia");
        ana.befriend(bia);
        String text = "Olá 👋🏽 שלום\n<b>not bold</b>";
        ana.write(bia.id(), text, "");
        until("it is delivered", () -> ana.messages(bia.id()).get(0).state().equals("delivered"));
        assertEquals(text, bia.arrived.get(0).text());
        bia.write(ana.id(), "answer", bia.arrived.get(0).id());
        until("the answer arrives", () -> !ana.arrived.isEmpty());
        assertEquals(ana.messages(bia.id()).get(0).id(), ana.arrived.get(0).replyTo());

        List<Boolean> kept = new CopyOnWriteArrayList<>();
        ana.players.write(bia.id(), "x".repeat(Protocol.MAX_TEXT + 1), "", kept::add);
        until("too long is told", () -> !kept.isEmpty());
        assertFalse("and never cut", kept.get(0) || ana.messages(bia.id()).size() > 2);

        int port = bia.overview.port();
        bia.stop();
        until("she is away", () -> !ana.online(bia.id()));
        ana.write(bia.id(), "for later", "");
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
            ana.write(bia.id(), "message " + i, "");
        }
        Device back = new Device("Bia", port);
        devices.add(back);
        back.start();
        until("she is back", 30, () -> ana.online(bia.id()));
        ana.write(bia.id(), "and one more", "");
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
        bia.write(ana.id(), "still there?", "");
        bia.players.networkChanged();
        until("it waits", () -> bia.messages(ana.id()).size() == 1);
        until("she is gone from the list", () -> ana.overview.players().isEmpty());
        assertTrue(ana.arrived.isEmpty());
    }

    @Test
    public void groupsPassMessagesOnAndForgetRemovedMembers() {
        Device ana = device("Ana"), bia = device("Bia"), caio = device("Caio");
        String group = group(ana, bia, caio);
        bia.write(group, "hello all", "");
        until("it reaches both", () -> !ana.arrived.isEmpty() && !caio.arrived.isEmpty());
        assertEquals("Bia", caio.arrived.get(0).authorName());
        ana.players.removeFromGroup(group, caio.id());
        until("he is out", () -> caio.overview.group(group).state().equals(Group.ENDED));
        ana.write(group, "without Caio", "");
        until("it reaches Bia", () -> bia.arrived.size() == 1);
        assertEquals(1, caio.arrived.size());
    }

    @Test
    public void aRemovedMemberCanComeBack() {
        Device ana = device("Ana"), bia = device("Bia"), caio = device("Caio");
        String group = group(ana, bia, caio);
        bia.write(group, "before", "");
        until("it reaches Caio", () -> caio.arrived.size() == 1);
        ana.players.removeFromGroup(group, caio.id());
        inState(caio, group, Group.ENDED);
        ana.players.inviteToGroup(group, List.of(caio.id()));
        inState(caio, group, Group.INVITED);
        caio.players.answerGroup(group, false);
        inState(caio, group, Group.ENDED);

        caio.stop();
        until("he is away", () -> !ana.online(caio.id()));
        ana.players.inviteToGroup(group, List.of(caio.id()));
        Device again = back(caio);
        inState(again, group, Group.INVITED);
        again.players.answerGroup(group, true);
        inState(again, group, Group.JOINED);
        assertEquals("what was said while in the group stays", "before", again.messages(group).get(0).text());

        again.stop();
        until("he is away", () -> !ana.online(caio.id()));
        ana.players.removeFromGroup(group, caio.id());
        ana.players.inviteToGroup(group, List.of(caio.id()));
        inState(back(again), group, Group.INVITED);
    }

    @Test
    public void anInvitationToAGroupOutlivesARestart() {
        Device ana = device("Ana"), bia = device("Bia");
        ana.befriend(bia);
        ana.players.createGroup("Friday", List.of(bia.id()));
        until("the invitation arrives", () -> bia.overview.groups().size() == 1);
        String group = bia.overview.groups().get(0).id();
        ana.stop();
        until("she is away", () -> !bia.online(ana.id()));
        bia.players.answerGroup(group, true);
        back(ana);
        inState(bia, group, Group.JOINED);
    }

    /** A new group of {@code keeper} that asks {@code guest} to join. */
    private static String invited(Device keeper, Device guest) {
        keeper.players.createGroup("Friday", List.of(guest.id()));
        until("the invitation arrives", () -> guest.overview.groups().size() == 1);
        return guest.overview.groups().get(0).id();
    }

    /** What was announced at the connection came before this message. */
    private static void reach(Device sender, Device receiver) {
        int before = receiver.arrived.size();
        sender.write(receiver.id(), "still here?", "");
        until("a message arrives", 30, () -> receiver.arrived.size() > before);
    }

    @Test
    public void aRefusedGroupDoesNotAskAgain() {
        Device ana = device("Ana"), bia = device("Bia");
        ana.befriend(bia);
        String group = invited(ana, bia);
        ana.stop();
        until("she is away", () -> !bia.online(ana.id()));
        bia.players.answerGroup(group, false);
        until("it is gone", () -> bia.overview.groups().isEmpty());
        bia.stop();
        Device guest = back(bia), again = back(ana);
        reach(again, guest);
        assertTrue(guest.overview.groups().isEmpty());
        again.players.inviteToGroup(group, List.of(guest.id()));
        inState(guest, group, Group.INVITED);
    }

    @Test
    public void aWithdrawnInvitationLeavesNoRefusal() {
        Device ana = device("Ana"), bia = device("Bia");
        ana.befriend(bia);
        String group = invited(ana, bia);
        ana.stop();
        until("she is away", () -> !bia.online(ana.id()));
        bia.players.answerGroup(group, false);
        until("it is gone", () -> bia.overview.groups().isEmpty());
        bia.stop();
        Device again = back(ana);
        again.players.block(bia.id(), true);
        again.players.block(bia.id(), false);
        Device guest = back(bia);
        reach(again, guest);
        again.players.inviteToGroup(group, List.of(guest.id()));
        inState(guest, group, Group.INVITED);
    }

    @Test
    public void aMemberWhoLeftHearsOfANewInvitation() {
        Device ana = device("Ana"), bia = device("Bia"), caio = device("Caio");
        String group = group(ana, bia, caio);
        ana.stop();
        until("she is away", () -> !bia.online(ana.id()));
        bia.players.leaveGroup(group);
        until("it is gone", () -> bia.overview.groups().isEmpty());
        bia.stop();
        Device again = back(ana);
        again.players.removeFromGroup(group, bia.id());
        again.players.inviteToGroup(group, List.of(bia.id()));
        inState(back(bia), group, Group.INVITED);
    }

    @Test
    public void blockingWithdrawsAnInvitationAndSettlesWhatWaited() {
        Device ana = device("Ana"), bia = device("Bia");
        ana.befriend(bia);
        ana.players.createGroup("Friday", List.of(bia.id()));
        until("the invitation arrives", () -> bia.overview.groups().size() == 1);
        String group = bia.overview.groups().get(0).id();
        bia.stop();
        until("she is away", () -> !ana.online(bia.id()));
        ana.write(bia.id(), "are you there?", "");
        ana.players.block(bia.id(), true);
        until("it was not sent", () -> ana.messages(bia.id()).get(0).state().equals(Store.FAILED));
        ana.players.block(bia.id(), false);
        ana.players.writeAgain(ana.messages(bia.id()).get(0).seq());
        Device again = back(bia);
        until("it arrives", 30, () -> again.arrived.size() == 1);
        again.players.answerGroup(group, true);
        until("the group is over", () -> again.overview.group(group) == null);
        assertEquals(1, ana.overview.group(group).members().size());
    }

    @Test
    public void aMemberAwayForTooLongDoesNotSilenceTheGroup() {
        Device ana = device("Ana"), bia = device("Bia"), caio = device("Caio");
        String group = group(ana, bia, caio);
        caio.stop();
        until("he is away", () -> !ana.online(caio.id()));
        for (int i = 0; i < Store.MAX_QUEUED; i++) {
            ana.write(caio.id(), "message " + i, "");
        }
        ana.players.write(caio.id(), "one too many", "", kept -> assertTrue(kept));
        until("there is no room", 30, () -> ana.full.equals(List.of(caio.id())));
        List<ChatMessage> page = ana.messages(caio.id());
        ana.players.writeAgain(page.get(page.size() - 1).seq());
        until("there is still none", () -> ana.full.size() == 2);
        ana.write(group, "from Ana", "");
        bia.write(group, "from Bia", "");
        until("the others go on", () -> bia.arrived.size() == 1 && ana.arrived.size() == 1);
        until("Caio missed it", () -> ana.messages(group).get(0).state().equals(Store.MISSED));
        Device again = back(caio);
        until("he gets what waited", 60, () -> again.arrived.size() == Store.MAX_QUEUED);
    }

    @Test
    public void nobodyLeftInTheGroupIsNoFullQueue() {
        Device ana = device("Ana"), bia = device("Bia"), caio = device("Caio");
        String group = group(ana, bia, caio);
        bia.stop();
        caio.stop();
        until("they are away", () -> !ana.online(bia.id()) && !ana.online(caio.id()));
        ana.write(group, "too late", "");
        ana.players.removeFromGroup(group, bia.id());
        ana.players.removeFromGroup(group, caio.id());
        until("nobody will have it", () -> ana.messages(group).get(0).state().equals(Store.FAILED));
        ana.players.writeAgain(ana.messages(group).get(0).seq());
        until("nobody is missing it", () -> ana.messages(group).get(0).state().equals(Store.DELIVERED));
        assertEquals(List.of(), ana.full);
    }

    /** Players is off, so both conversations have the same words: an empty name. */
    @Test
    public void aNamesakeDoesNotEndTheNoticeOfAFullQueue() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync(() -> {
            PlayersHub hub = PlayersHub.get(InstrumentationRegistry.getInstrumentation().getTargetContext());
            assumeTrue("only where nobody uses Players", !hub.enabled());
            List<String> past = new ArrayList<>();
            PlayersHub.Listener listener = new PlayersHub.Listener() {
                @Override
                public void past(String text) {
                    past.add(text);
                }
            };
            hub.add(listener);
            try {
                hub.noRoom("one");
                hub.noRoomOver("two");
                assertEquals(List.of(), past);
                hub.noRoomOver("one");
                assertEquals(1, past.size());
            } finally {
                hub.remove(listener);
            }
        });
    }

    @Test
    public void aMemberIsToldApartFromWhoNeverGetsAMessage() {
        Device ana = device("Ana"), bia = device("Bia"), caio = device("Caio");
        String group = group(ana, bia, caio);
        caio.stop();
        until("he is away", () -> !ana.online(caio.id()));
        ana.write(group, "to both", "");
        until("Bia has it", () -> ana.messages(group).get(0).state().equals(Store.PARTLY));
        ana.players.removeFromGroup(group, caio.id());
        until("nobody else will get it", () -> ana.messages(group).get(0).state().equals(Store.DELIVERED));
        bia.players.block(ana.id(), true);
        until("she is blocked", () -> bia.overview.player(ana.id()).player().blocked());
        List<Boolean> kept = new java.util.concurrent.CopyOnWriteArrayList<>();
        bia.players.write(group, "anyone?", "", kept::add);
        until("it is refused", () -> !kept.isEmpty());
        assertEquals(List.of(false), kept);
    }

    @Test
    public void aShorterTimeToKeepMessagesCountsAtOnce() {
        Device ana = device("Ana"), bia = device("Bia");
        ana.befriend(bia);
        ana.write(bia.id(), "old", "");
        until("it arrives", () -> bia.arrived.size() == 1);
        try (SQLiteDatabase file = SQLiteDatabase.openDatabase(bia.file.getPath(), null, SQLiteDatabase.OPEN_READWRITE)) {
            file.execSQL("UPDATE messages SET stored=stored-" + 31L * 24 * 60 * 60 * 1000);
        }
        bia.changed.clear();
        bia.players.setProfile(new Players.Profile("Bia", "phone", 30, false));
        until("its page is told", () -> bia.changed.contains(ana.id()));
        assertTrue(bia.messages(ana.id()).isEmpty());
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
        String group = group(ana, bia, caio);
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
