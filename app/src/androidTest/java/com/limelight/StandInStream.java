package com.limelight;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import com.limelight.binding.PlatformBinding;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.NvConnectionListener;
import com.limelight.nvstream.StreamConfiguration;
import com.limelight.nvstream.av.audio.AudioRenderer;
import com.limelight.nvstream.av.video.VideoDecoderRenderer;
import com.limelight.nvstream.http.ComputerDetails;
import com.limelight.nvstream.jni.MoonBridge;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** A game's stream without a computer: it is "connected" at once, and writes down what would be sent. */
public final class StandInStream extends NvConnection implements Application.ActivityLifecycleCallbacks {
    public final List<String> sent = new CopyOnWriteArrayList<>();
    public volatile Game game;
    private final Application application;

    private StandInStream(Context context) {
        super(context, new ComputerDetails.AddressTuple("127.0.0.1", 9), 0, "0", new StreamConfiguration.Builder().build(), PlatformBinding.getCryptoProvider(context), null);
        application = (Application) context.getApplicationContext();
    }

    /** Opens the real stream screen on this connection. */
    public static StandInStream open(Instrumentation instrumentation) {
        Context context = instrumentation.getTargetContext();
        StandInStream stream = new StandInStream(context);
        stream.application.registerActivityLifecycleCallbacks(stream);
        context.startActivity(new Intent(context, Game.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(Game.EXTRA_HOST, "127.0.0.1").putExtra(Game.EXTRA_PORT, 9).putExtra(Game.EXTRA_UNIQUEID, "0")
                .putExtra(Game.EXTRA_APP_ID, 1).putExtra(Game.EXTRA_APP_NAME, "Lab game")
                .putExtra(Game.EXTRA_PC_UUID, "00000000-0000-0000-0000-000000000000").putExtra(Game.EXTRA_PC_NAME, "Lab computer"));
        return stream;
    }

    public boolean connected() {
        return game != null && game.connected;
    }

    @Override
    public void onActivityPostCreated(Activity activity, Bundle state) {
        if (activity instanceof Game created) {
            application.unregisterActivityLifecycleCallbacks(this);
            created.conn = this;
            game = created;
        }
    }

    @Override
    public void start(AudioRenderer audio, VideoDecoderRenderer video, NvConnectionListener listener) {
        listener.connectionStarted();
    }

    @Override
    public void stop() {
    }

    @Override
    public void sendKeyboardInput(short key, byte direction, byte modifier, byte flags) {
        sent.add((direction == com.limelight.nvstream.input.KeyboardPacket.KEY_DOWN ? "down " : "up ") + (char) (key & 0xFF));
    }

    @Override
    public void sendUtf8Text(String text) {
        sent.add("text " + text);
    }

    @Override
    public int sendTouchEvent(byte type, int pointer, float x, float y, float pressure, float major, float minor, short rotation) {
        if (type != MoonBridge.LI_TOUCH_EVENT_CANCEL_ALL) {
            sent.add("touch " + type);
        }
        return 0;
    }

    @Override
    public void onActivityCreated(Activity activity, Bundle state) {
    }

    @Override
    public void onActivityStarted(Activity activity) {
    }

    @Override
    public void onActivityResumed(Activity activity) {
    }

    @Override
    public void onActivityPaused(Activity activity) {
    }

    @Override
    public void onActivityStopped(Activity activity) {
    }

    @Override
    public void onActivitySaveInstanceState(Activity activity, Bundle state) {
    }

    @Override
    public void onActivityDestroyed(Activity activity) {
    }
}
