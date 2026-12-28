package com.limelight.brp.players;

import static com.limelight.brp.players.Device.until;
import static org.junit.Assume.assumeNotNull;

import android.Manifest;
import android.app.Instrumentation;
import android.os.Bundle;

import androidx.test.platform.app.InstrumentationRegistry;

import com.limelight.brp.players.CallView.State;

import org.junit.Test;
import org.webrtc.RTCStats;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSink;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A phone that does what the other person writes to it, for tests against another
 * program: {@code tests/players_android_lab.py} of Big Remote Play on Linux runs it
 * with {@code -e invite URI}. Without an invitation it is skipped.
 */
public class LabPhone {
    private static final Set<String> MEASURED = Set.of("kind", "packetsReceived", "packetsSent", "packetsLost", "packetsDiscarded", "bytesReceived", "bytesSent", "jitter",
            "framesDecoded", "framesEncoded", "framesDropped", "framesPerSecond", "audioLevel", "totalAudioEnergy", "concealedSamples", "totalSamplesReceived", "mid");

    private Device phone;
    private String friend;

    @Test
    public void obeys() {
        String invite = InstrumentationRegistry.getArguments().getString("invite");
        assumeNotNull(invite);
        Instrumentation instrumentation = InstrumentationRegistry.getInstrumentation();
        for (String permission : new String[]{Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA}) {
            instrumentation.getUiAutomation().grantRuntimePermission(instrumentation.getTargetContext().getPackageName(), permission);
        }
        phone = new Device("Lab phone");
        phone.forget();
        phone.start();
        try {
            friend = phone.redeem(invite);
            until("connected to " + friend, () -> phone.online(friend));
            for (int next = 0; ; next++) {
                int at = next;
                until("the next order", 120, () -> phone.arrived.size() > at);
                String order = phone.arrived.get(at).text();
                Bundle said = new Bundle();
                said.putString("stream", "order: " + order + "\n");
                instrumentation.sendStatus(0, said);
                if (order.equals("stop")) {
                    return;
                }
                obey(order, phone.arrived.get(at).id());
            }
        } finally {
            phone.stop();
        }
    }

    private void obey(String order, String id) {
        switch (order) {
            case "answer" -> {
                until("it rings", () -> phone.call.state == State.RINGING);
                phone.players.acceptCall(true);
            }
            case "decline" -> {
                until("it rings", () -> phone.call.state == State.RINGING);
                phone.players.declineCall();
            }
            case "call" -> phone.players.call(friend, false);
            case "hang up" -> phone.players.leaveCall();
            case "mute" -> phone.players.setMuted(true);
            case "unmute" -> phone.players.setMuted(false);
            case "camera on" -> phone.players.setCamera(true);
            case "camera off" -> phone.players.setCamera(false);
            case "watch" -> phone.players.watch(true);
            case "who speaks" -> phone.players.write(friend, phone.speaking.contains(friend) ? "you" : "nobody", id);
            case "count screen" -> phone.players.write(friend, count(Picture.SCREEN), id);
            case "count camera" -> phone.players.write(friend, count(Picture.CAMERA), id);
            case "statistics" -> phone.players.statistics(report -> {
                StringBuilder text = new StringBuilder();
                for (RTCStats each : report.getStatsMap().values()) {
                    if (each.getType().equals("inbound-rtp") || each.getType().equals("outbound-rtp") || each.getType().equals("media-source")) {
                        Map<String, Object> now = new TreeMap<>(each.getMembers());
                        now.keySet().retainAll(MEASURED);
                        text.append(each.getType()).append(' ').append(now).append('\n');
                    }
                }
                phone.players.write(friend, text.toString(), id);
            });
            default -> phone.players.write(friend, "heard: " + order, id);
        }
    }

    /** Frames in three seconds and the size of the last one. */
    private String count(String kind) {
        until("a picture", () -> phone.picture(friend, kind) != null);
        AtomicInteger frames = new AtomicInteger();
        String[] size = {""};
        VideoSink sink = (VideoFrame frame) -> {
            frames.incrementAndGet();
            size[0] = frame.getRotatedWidth() + "x" + frame.getRotatedHeight();
        };
        phone.picture(friend, kind).showOn(sink);
        until("the first frame", () -> frames.get() > 0);
        frames.set(0);
        try {
            Thread.sleep(3000);
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
        phone.picture(friend, kind).showOn(null);
        return frames.get() + " " + size[0];
    }
}
