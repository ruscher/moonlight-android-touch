package com.limelight.brp.players;

import org.webrtc.EglBase;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSink;

/**
 * Someone's camera or screen. A view shows it by asking for its frames, and may do so
 * before the first one arrives and after the last one: it never touches the track.
 */
public final class Picture implements VideoSink {
    public static final String CAMERA = "camera", SCREEN = "screen";

    public final EglBase.Context context;
    private VideoSink shown;

    Picture(EglBase.Context context) {
        this.context = context;
    }

    /** Sends the frames to {@code sink}, or nowhere with null. After this returns the former sink gets none. */
    public synchronized void showOn(VideoSink sink) {
        shown = sink;
    }

    @Override
    public synchronized void onFrame(VideoFrame frame) {
        if (shown != null) {
            shown.onFrame(frame);
        }
    }
}
