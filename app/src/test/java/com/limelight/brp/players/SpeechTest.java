package com.limelight.brp.players;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

public class SpeechTest {
    private final List<Boolean> told = new ArrayList<>();
    private final Speech speech = new Speech(told::add);

    /** A tenth of a second of a square wave, in the ten-millisecond pieces the audio device gives. */
    private void hear(int amplitude) {
        for (int piece = 0; piece < 10; piece++) {
            ByteBuffer sound = ByteBuffer.allocateDirect(960).order(ByteOrder.nativeOrder());
            for (int i = 0; i < 480; i++) {
                sound.putShort((short) (i % 48 < 24 ? amplitude : -amplitude));
            }
            sound.flip();
            speech.hear(sound, 48000);
        }
    }

    @Test
    public void shortPausesDoNotEndSpeech() {
        hear(40);
        assertEquals("a whisper of noise is silence", List.of(), told);
        hear(4000);
        hear(0);
        hear(0);
        hear(4000);
        assertEquals(List.of(true), told);
        for (int i = 0; i < 5; i++) {
            hear(0);
        }
        assertEquals(List.of(true, false), told);
    }
}
