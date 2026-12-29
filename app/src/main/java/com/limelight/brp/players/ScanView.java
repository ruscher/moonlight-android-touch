package com.limelight.brp.players;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import android.view.TextureView;

import com.google.zxing.BinaryBitmap;
import com.google.zxing.ChecksumException;
import com.google.zxing.FormatException;
import com.google.zxing.NotFoundException;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.limelight.LimeLog;
import com.limelight.R;

import java.util.List;

/** Looks for one invitation in what the camera sees. The camera is open only while this is on screen. */
@TargetApi(26)
final class ScanView extends TextureView implements TextureView.SurfaceTextureListener {
    private static final int WIDTH = 1280, HEIGHT = 960, SIDE = 720, EVERY_MS = 200;

    interface Found {
        /** Null: the camera could not be used. */
        void link(String link);
    }

    private final Found found;
    private final HandlerThread thread = new HandlerThread("Players scan");
    private Handler work;
    private CameraDevice camera;
    private Surface surface;
    private boolean over, busy;

    ScanView(Context context, Found found) {
        super(context);
        this.found = found;
        setContentDescription(context.getString(R.string.players_scanning));
        setSurfaceTextureListener(this);
    }

    private void end(String link) {
        if (!over) {
            over = true;
            post(() -> found.link(link));
        }
    }

    @SuppressLint("MissingPermission") // whoever shows this view asked for the camera
    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        thread.start();
        work = new Handler(thread.getLooper());
        texture.setDefaultBufferSize(WIDTH, HEIGHT);
        surface = new Surface(texture);
        CameraManager cameras = getContext().getSystemService(CameraManager.class);
        try {
            String chosen = null;
            for (String id : cameras.getCameraIdList()) {
                Integer facing = cameras.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                if (chosen == null || facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    chosen = id;
                }
            }
            if (chosen == null) {
                end(null);
                return;
            }
            shape(width, height);
            cameras.openCamera(chosen, new Opened(), getHandler());
        } catch (CameraAccessException | SecurityException e) {
            LimeLog.warning("Players: the camera could not be opened: " + e);
            end(null);
        }
    }

    /** The picture of the camera arrives upright but stretched to the view: show it in its shape, filling the square. */
    private void shape(int width, int height) {
        int rotation = getDisplay().getRotation();
        boolean upright = rotation == Surface.ROTATION_0 || rotation == Surface.ROTATION_180;
        Matrix matrix = new Matrix();
        float middleX = width / 2f, middleY = height / 2f, longer = (float) WIDTH / HEIGHT;
        matrix.setScale(upright ? 1 : longer, upright ? longer : 1, middleX, middleY);
        matrix.postRotate(switch (rotation) {
            case Surface.ROTATION_90 -> 270;
            case Surface.ROTATION_180 -> 180;
            case Surface.ROTATION_270 -> 90;
            default -> 0;
        }, middleX, middleY);
        setTransform(matrix);
    }

    private final class Opened extends CameraDevice.StateCallback {
        @Override
        public void onOpened(CameraDevice opened) {
            if (work == null) {
                opened.close();
                return;
            }
            camera = opened;
            try {
                CaptureRequest.Builder request = opened.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                request.addTarget(surface);
                request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                opened.createCaptureSession(List.of(surface), new CameraCaptureSession.StateCallback() {
                    @Override
                    public void onConfigured(CameraCaptureSession session) {
                        try {
                            session.setRepeatingRequest(request.build(), null, null);
                            postDelayed(look, EVERY_MS);
                        } catch (CameraAccessException | IllegalStateException e) {
                            end(null);
                        }
                    }

                    @Override
                    public void onConfigureFailed(CameraCaptureSession session) {
                        end(null);
                    }
                }, getHandler());
            } catch (CameraAccessException | IllegalStateException e) {
                end(null);
            }
        }

        @Override
        public void onDisconnected(CameraDevice closed) {
            closed.close();
            end(null);
        }

        @Override
        public void onError(CameraDevice closed, int error) {
            closed.close();
            end(null);
        }
    }

    private final Runnable look = new Runnable() {
        @Override
        public void run() {
            if (over || work == null) {
                return;
            }
            postDelayed(this, EVERY_MS);
            Bitmap picture = busy ? null : getBitmap(SIDE, SIDE);
            if (picture != null) {
                busy = true;
                work.post(() -> {
                    String link = read(picture);
                    post(() -> {
                        busy = false;
                        if (link != null) {
                            end(link);
                        }
                    });
                });
            }
        }
    };

    /** Null unless there is an invitation in it: any other code is left alone. */
    static String read(Bitmap picture) {
        int width = picture.getWidth(), height = picture.getHeight();
        int[] pixels = new int[width * height];
        picture.getPixels(pixels, 0, width, 0, 0, width, height);
        picture.recycle();
        try {
            String text = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(width, height, pixels)))).getText();
            return text.startsWith(Protocol.Invite.PREFIX) ? text : null;
        } catch (NotFoundException | ChecksumException | FormatException e) {
            return null;
        }
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        over = true;
        removeCallbacks(look);
        work = null;
        thread.quitSafely();
        if (camera != null) {
            camera.close();
            camera = null;
        }
        if (surface != null) {
            surface.release();
        }
        return true;
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
        shape(width, height);
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {
    }
}
