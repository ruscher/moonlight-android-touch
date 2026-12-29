package com.limelight.brp.players;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.limelight.brp.players.CallView.LinkState;
import com.limelight.brp.players.CallView.State;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Several devices in a call, with their messages carried by hand and a clock that jumps. */
public class CallsTest {
    private final Clock clock = new Clock();
    private final ArrayDeque<Runnable> wire = new ArrayDeque<>();
    private final Map<String, Device> devices = new HashMap<>();
    private final Device ana = new Device("a", "Ana", 20), bia = new Device("b", "Bia", 10), caio = new Device("c", "Caio", 10);

    private static final class Clock implements Schedule {
        private double now;
        private final Map<Runnable, Double> waiting = new LinkedHashMap<>();

        @Override
        public Timer later(double seconds, Runnable work) {
            Runnable once = work::run;
            waiting.put(once, now + seconds);
            return () -> waiting.remove(once);
        }

        void pass(double seconds) {
            now += seconds;
            for (Runnable work : new ArrayList<>(waiting.keySet())) {
                if (waiting.getOrDefault(work, Double.MAX_VALUE) <= now) {
                    waiting.remove(work);
                    work.run();
                }
            }
        }
    }

    /** Peers that exchanged an offer and an answer are connected. */
    private final class FakeMedia implements Media {
        CallClient client;
        boolean began, microphone, camera, stopped, silent;
        final Map<String, Long> peers = new HashMap<>();
        Set<String> viewers = Set.of();

        @Override
        public void begin() {
            began = true;
        }

        @Override
        public void end() {
            began = microphone = camera = false;
            peers.clear();
        }

        @Override
        public void addPeer(String peer, boolean offer, long gen) {
            peers.put(peer, gen);
            if (offer) {
                client.mediaSignal(peer, "offer", gen, new JSONObject());
            }
        }

        @Override
        public void removePeer(String peer) {
            peers.remove(peer);
        }

        @Override
        public void signal(String peer, String kind, long gen, JSONObject body) {
            peers.put(peer, gen);
            if (silent) {
                return;
            }
            if (kind.equals("offer")) {
                client.mediaSignal(peer, "answer", gen, new JSONObject());
            }
            client.peerLink(peer, gen, LinkState.CONNECTED);
        }

        @Override
        public void setMicrophone(boolean on) {
            microphone = on;
        }

        @Override
        public void setCamera(boolean on) {
            camera = on;
        }

        @Override
        public void setViewers(Set<String> viewers) {
            this.viewers = viewers;
        }

        @Override
        public void stopScreen() {
            stopped = true;
            viewers = Set.of();
        }
    }

    private final class Device {
        final String id;
        final CallHost.Callee callee;
        final FakeMedia media = new FakeMedia();
        final CallHost host;
        final CallClient client;
        final Set<String> away = new HashSet<>();
        CallView view = new CallView();

        Device(String letter, String name, long rank) {
            id = letter.repeat(64);
            callee = new CallHost.Callee(id, name, "", rank, id);
            host = new CallHost((to, message) -> carry(to, message, true), clock);
            client = new CallClient(id, (to, message) -> carry(to, message, false), media, clock, now -> view = now);
            media.client = client;
            devices.put(id, this);
        }

        private boolean carry(String to, JSONObject message, boolean fromHost) {
            Device other = devices.get(to);
            if (away.contains(to) || other.away.contains(id)) {
                return false;
            }
            String text = message.toString();
            wire.add(() -> {
                try {
                    JSONObject copy = Protocol.decode(text.getBytes(StandardCharsets.UTF_8));
                    if (fromHost) {
                        other.client.said(id, copy, "");
                    } else {
                        other.host.said(id, copy);
                    }
                } catch (Protocol.Refused e) {
                    throw new AssertionError(text, e);
                }
            });
            return true;
        }

        void call(Device... others) {
            List<CallHost.Callee> callees = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            for (Device other : others) {
                callees.add(other.callee);
                ids.add(other.id);
            }
            String call = Players.newId();
            assertTrue(client.calling(call, id, others[0].callee.name(), "", ids, "", false));
            host.start(call, callee, callees, "", false);
        }

        boolean connected(int others) {
            return media.peers.size() == others && view.members.stream().filter(member -> member.link() == LinkState.CONNECTED).count() == others;
        }
    }

    private void run() {
        while (!wire.isEmpty()) {
            wire.poll().run();
        }
    }

    private void apart(Device one, Device other) {
        one.away.add(other.id);
        one.host.offline(other.id);
        one.client.offline(other.id);
        other.host.offline(one.id);
        other.client.offline(one.id);
        run();
    }

    private void together(Device one, Device other) {
        one.away.clear();
        one.client.online(other.id);
        other.client.online(one.id);
        run();
    }

    private void talk(Device... everyone) {
        List<Device> others = new ArrayList<>(List.of(everyone));
        others.remove(ana);
        ana.call(others.toArray(new Device[0]));
        run();
        for (Device other : others) {
            other.client.accept(true);
            run();
        }
    }

    @Test
    public void aCallRingsIsAnsweredAndEnds() {
        ana.call(bia);
        run();
        assertEquals(State.RINGING, bia.view.state);
        assertFalse("nothing is captured before the call is answered", bia.media.began);
        bia.client.accept(true);
        run();
        assertTrue(ana.connected(1) && bia.connected(1));
        assertTrue(ana.media.microphone && bia.media.microphone);
        bia.client.setMuted(true);
        run();
        assertFalse(bia.media.microphone);
        assertTrue(ana.view.members.get(0).muted());
        ana.client.leave();
        run();
        assertEquals("ended", bia.view.ended);
        assertFalse(ana.media.began || bia.media.began);
    }

    @Test
    public void anUnansweredCallSaysWhy() {
        ana.call(bia);
        run();
        bia.client.decline();
        run();
        assertEquals("declined", ana.view.ended);
        ana.call(bia);
        run();
        clock.pass(CallHost.RING_SECONDS + 1);
        run();
        assertEquals("missed", ana.view.ended);
        assertEquals("missed", bia.view.ended);
        ana.away.add(bia.id);
        ana.call(bia);
        run();
        assertEquals("unreachable", ana.view.ended);
    }

    @Test
    public void twoPeopleWhoCallEachOtherGetOneCall() {
        ana.call(bia);
        bia.call(ana);
        run();
        assertEquals(ana.view.call, bia.view.call);
        assertTrue(ana.connected(1) && bia.connected(1));
    }

    @Test
    public void aThirdPersonFindsTheOthersBusyOrIsAdded() {
        talk(ana, bia);
        caio.call(bia);
        run();
        assertEquals("busy", caio.view.ended);
        assertTrue(ana.host.add(ana.view.call, caio.callee));
        run();
        caio.client.accept(true);
        run();
        assertTrue(ana.connected(2) && bia.connected(2) && caio.connected(2));
        ana.host.remove(ana.view.call, caio.id);
        run();
        assertEquals("removed", caio.view.ended);
        assertFalse(caio.media.began);
        assertTrue(ana.connected(1) && bia.connected(1));
    }

    @Test
    public void whenTheHostLeavesTheOthersGoOn() {
        talk(ana, bia, caio);
        ana.client.leave();
        run();
        assertEquals(State.IDLE, ana.view.state);
        assertTrue(bia.connected(1) && caio.connected(1));
    }

    @Test
    public void aShortLossOfTheHostKeepsTheCallAndTheMutedMicrophone() {
        talk(ana, bia);
        bia.client.setMuted(true);
        run();
        apart(ana, bia);
        assertTrue(bia.view.reconnecting);
        clock.pass(CallHost.AWAY_SECONDS - 5);
        together(ana, bia);
        assertFalse(bia.view.reconnecting);
        assertFalse(bia.media.microphone);
        assertTrue(ana.view.members.get(0).muted());
        assertFalse(ana.view.members.get(0).away());
        apart(ana, bia);
        clock.pass(CallHost.AWAY_SECONDS + 1);
        run();
        assertEquals("lost", bia.view.ended);
        assertEquals("ended", ana.view.ended);
    }

    @Test
    public void aFailedConnectionIsMadeAnewFromEitherSide() {
        talk(ana, bia);
        for (Device one : List.of(ana, bia)) {
            Device other = one == ana ? bia : ana;
            long gen = one.media.peers.get(other.id);
            one.client.peerLink(other.id, gen, LinkState.FAILED);
            clock.pass(3);
            run();
            assertTrue(ana.connected(1) && bia.connected(1));
            assertEquals(gen + 1, (long) ana.media.peers.get(bia.id));
            assertEquals(gen + 1, (long) bia.media.peers.get(ana.id));
        }
    }

    @Test
    public void aSilentConnectionIsReportedAndTriedAgain() {
        ana.media.silent = bia.media.silent = true;
        talk(ana, bia);
        assertEquals(LinkState.CONNECTING, ana.view.members.get(0).link());
        clock.pass(21);
        assertEquals(LinkState.UNREACHABLE, ana.view.members.get(0).link());
        assertEquals(LinkState.UNREACHABLE, bia.view.members.get(0).link());
        ana.media.silent = bia.media.silent = false;
        clock.pass(3);
        run();
        assertTrue(ana.connected(1) && bia.connected(1));
        clock.pass(60);
        run();
        assertTrue(ana.connected(1) && bia.connected(1));
    }

    @Test
    public void aScreenReachesOnlyWhoAsksAndIsAllowed() {
        talk(ana, bia, caio);
        bia.client.present(List.of(ana.id));
        run();
        assertEquals(bia.id, ana.view.presenter);
        assertEquals(Set.of(), bia.media.viewers);
        ana.client.watch(true);
        caio.client.watch(true);
        run();
        assertEquals(Set.of(ana.id), bia.media.viewers);
        assertEquals(List.of(ana.id), bia.view.viewers);
        caio.client.present(null);
        run();
        assertTrue("one presenter at a time", bia.media.stopped);
        assertFalse(bia.view.presenting);
        bia.client.stopPresenting(); // late: it ends only what this person shows
        run();
        assertEquals(caio.id, ana.view.presenter);
        assertTrue(caio.view.presenting && !caio.media.stopped);
        caio.client.stopPresenting();
        run();
        assertEquals("", ana.view.presenter);
        assertFalse(ana.view.watching);
        assertTrue(ana.connected(2));
    }

    @Test
    public void someoneIsLeftOutWhileTheHostCannotBeReached() {
        talk(ana, bia);
        bia.client.present(null);
        run();
        ana.client.watch(true);
        run();
        assertEquals(Set.of(ana.id), bia.media.viewers);
        bia.away.add(ana.id);
        bia.client.present(List.of());
        assertEquals(Set.of(), bia.media.viewers);
    }

    @Test
    public void whoLostTheCallEntersItAgain() {
        talk(ana, bia, caio);
        String call = ana.view.call;
        assertTrue("a place that was lost is given back", ana.host.enter(call, caio.callee));
        run();
        assertEquals(call, ana.view.call);
        assertEquals(2, ana.view.members.size());
        assertTrue(ana.connected(1) && bia.connected(1));
        assertFalse(ana.view.member(caio.id).joined());
    }

    @Test
    public void aCallThatOnlyItsLostStarterHadJoinedEnds() {
        ana.call(bia);
        run();
        String call = ana.view.call;
        assertFalse(ana.host.enter(call, ana.callee));
        run();
        assertFalse(ana.host.hosts(call));
        assertEquals("cancelled", bia.view.ended);
    }

    @Test
    public void aScreenShownAgainIsChosenAgain() {
        talk(ana, bia);
        ana.client.present(null);
        run();
        bia.client.watch(true);
        run();
        assertEquals(Set.of(bia.id), ana.media.viewers);
        bia.client.present(null);
        run();
        ana.client.present(null);
        run();
        assertTrue(ana.view.presenting);
        assertFalse(bia.view.watching);
        assertEquals(Set.of(), ana.media.viewers);
        assertEquals(List.of(), ana.view.viewers);
    }

    @Test
    public void lateNewsOfAnEarlierCallChangesNothing() {
        talk(ana, bia);
        String old = ana.view.call;
        ana.client.leave();
        run();
        talk(ana, bia);
        bia.client.said(ana.id, Protocol.of("call.end", "call", old, "reason", "ended"), "");
        bia.client.said(caio.id, Protocol.of("call.end", "call", bia.view.call, "reason", "ended"), "");
        assertEquals(State.ACTIVE, bia.view.state);
        assertTrue(bia.connected(1));
    }
}
