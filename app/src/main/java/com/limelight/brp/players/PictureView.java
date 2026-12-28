package com.limelight.brp.players;

import android.annotation.TargetApi;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.TextureView;

import org.webrtc.EglBase;
import org.webrtc.EglRenderer;
import org.webrtc.GlRectDrawer;
import org.webrtc.VideoFrame;
import org.webrtc.VideoSink;

/** Shows a {@link Picture} whole, in the shape it has. It can be enlarged with two fingers; it never sends a touch anywhere. */
@TargetApi(26)
final class PictureView extends TextureView implements TextureView.SurfaceTextureListener, VideoSink {
    private static final float MOST = 6;

    private final Picture picture;
    private final int maxHeight;
    private final EglRenderer renderer = new EglRenderer("Players");
    private volatile int width = 16, height = 9;
    private ScaleGestureDetector pinch;
    private float lastX, lastY;

    /** {@code maxHeight} 0: as high as there is room. */
    PictureView(Context context, Picture picture, int maxHeight) {
        super(context);
        this.picture = picture;
        this.maxHeight = maxHeight;
        setSurfaceTextureListener(this);
        setOpaque(false);
    }

    void allowZoom() {
        pinch = new ScaleGestureDetector(getContext(), new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                float scale = Math.max(1, Math.min(MOST, getScaleX() * detector.getScaleFactor()));
                setScaleX(scale);
                setScaleY(scale);
                move(0, 0);
                return true;
            }
        });
        setClickable(true);
    }

    private void move(float x, float y) {
        float farX = getWidth() * (getScaleX() - 1) / 2, farY = getHeight() * (getScaleY() - 1) / 2;
        setTranslationX(Math.max(-farX, Math.min(farX, getTranslationX() + x)));
        setTranslationY(Math.max(-farY, Math.min(farY, getTranslationY() + y)));
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (pinch == null) {
            return super.onTouchEvent(event);
        }
        pinch.onTouchEvent(event);
        float x = event.getRawX(), y = event.getRawY();
        if (event.getActionMasked() == MotionEvent.ACTION_MOVE && event.getPointerCount() == 1) {
            move(x - lastX, y - lastY);
        }
        lastX = x;
        lastY = y;
        return true;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int mostWide = MeasureSpec.getSize(widthSpec);
        int mostHigh = MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED ? Integer.MAX_VALUE : MeasureSpec.getSize(heightSpec);
        if (maxHeight > 0) {
            mostHigh = Math.min(mostHigh, maxHeight);
        }
        int wide = mostWide, high = (int) ((long) mostWide * height / width);
        if (high > mostHigh) {
            high = mostHigh;
            wide = (int) ((long) mostHigh * width / height);
        }
        setMeasuredDimension(Math.max(1, wide), Math.max(1, high));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        renderer.init(picture.context, EglBase.CONFIG_PLAIN, new GlRectDrawer());
        picture.showOn(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        picture.stopShowingOn(this);
        renderer.release();
        super.onDetachedFromWindow();
    }

    @Override
    public void onFrame(VideoFrame frame) {
        int wide = frame.getRotatedWidth(), high = frame.getRotatedHeight();
        if (wide != width || high != height) {
            width = wide;
            height = high;
            post(this::requestLayout);
        }
        renderer.onFrame(frame);
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
        renderer.setLayoutAspectRatio((float) width / height);
        renderer.createEglSurface(surface);
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
        renderer.setLayoutAspectRatio((float) width / height);
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        // Android frees the surface when this returns.
        java.util.concurrent.CountDownLatch gone = new java.util.concurrent.CountDownLatch(1);
        renderer.releaseEglSurface(gone::countDown);
        org.webrtc.ThreadUtils.awaitUninterruptibly(gone);
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture surface) {
    }
}
