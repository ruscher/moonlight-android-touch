package com.limelight.brp.players;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Turns the sound of one voice into speaking or silent, without flicker. */
final class Speech {
    private static final double SPEAKING_DB = -45;
    private static final int WINDOW_MS = 100;
    /** Windows of silence before someone is no longer speaking. */
    private static final int HOLD = 4;

    interface Listener {
        void changed(boolean speaking);
    }

    private final Listener listener;
    private double energy;
    private int samples;
    private int silence;
    private boolean speaking;

    Speech(Listener listener) {
        this.listener = listener;
    }

    /** 16-bit samples, of which every fourth is enough to know how loud they are. */
    synchronized void hear(ByteBuffer sound, int samplesPerSecond) {
        ByteBuffer data = sound.duplicate().order(ByteOrder.nativeOrder());
        for (int at = data.position(); at + 1 < data.limit(); at += 8) {
            double sample = data.getShort(at) / 32768.0;
            energy += sample * sample;
            samples += 4;
        }
        if (samples * 1000L >= (long) samplesPerSecond * WINDOW_MS) {
            decide(10 * Math.log10(energy * 4 / samples + 1e-12));
            energy = 0;
            samples = 0;
        }
    }

    synchronized void decide(double decibels) {
        if (decibels >= SPEAKING_DB) {
            silence = 0;
            tell(true);
        } else if (speaking && ++silence >= HOLD) {
            tell(false);
        }
    }

    synchronized void stop() {
        tell(false);
    }

    private void tell(boolean now) {
        if (now != speaking) {
            speaking = now;
            silence = 0;
            listener.changed(now);
        }
    }
}
