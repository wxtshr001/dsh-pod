package io.github.localsensorbridge;

import android.annotation.SuppressLint;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.view.Surface;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

final class MediaCameraInput implements AutoCloseable {
    private final HandlerThread thread = new HandlerThread("phonehw-camera-stream");
    private final Handler handler;
    private final CompletableFuture<Void> started = new CompletableFuture<>();
    private volatile boolean closing;
    private volatile boolean active;
    private CameraDevice camera; // Owned by the callback handler.
    private CameraCaptureSession session;

    MediaCameraInput(CameraManager manager, String id, Surface target, int fps) throws Exception {
        this(manager, id, target, fps, CameraDevice.TEMPLATE_RECORD, null);
    }

    @SuppressLint("MissingPermission") // MediaFeatures checks CAMERA on the foreground service first.
    MediaCameraInput(CameraManager manager, String id, Surface target, int fps, int template,
                     Consumer<Handler> prepareTarget) throws Exception {
        Range<Integer>[] ranges = manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        Range<Integer> range = chooseRate(ranges, fps);
        thread.start();
        handler = new Handler(thread.getLooper());
        boolean success = false;
        try {
            if (prepareTarget != null) prepareTarget.accept(handler);
            manager.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice opened) {
                    if (closing) {
                        opened.close();
                        return;
                    }
                    camera = opened;
                    configure(opened, target, range, template);
                }

                @Override
                public void onDisconnected(CameraDevice opened) {
                    opened.close();
                    failed("camera_disconnected");
                }

                @Override
                public void onError(CameraDevice opened, int error) {
                    opened.close();
                    failed("camera_open_failed_" + error);
                }
            }, handler);
            started.get(8, TimeUnit.SECONDS);
            success = true;
        } catch (TimeoutException error) {
            throw new SensorServer.ApiException(504, "camera_video_start_timeout");
        } catch (ExecutionException error) {
            if (error.getCause() instanceof SensorServer.ApiException failure) throw failure;
            throw new SensorServer.ApiException(503, "camera_video_start_failed");
        } catch (CameraAccessException error) {
            throw new SensorServer.ApiException(503, "camera_open_failed");
        } finally {
            if (!success) close();
        }
    }

    private static Range<Integer> chooseRate(Range<Integer>[] ranges, int fps) {
        if (ranges == null) return null;
        Range<Integer> chosen = null;
        for (Range<Integer> range : ranges) {
            if (!range.contains(fps)) continue;
            if (chosen == null || range.getUpper() < chosen.getUpper()
                    || (range.getUpper().equals(chosen.getUpper()) && range.getLower() > chosen.getLower())) {
                chosen = range;
            }
        }
        return chosen;
    }

    private void configure(CameraDevice opened, Surface target, Range<Integer> range, int template) {
        try {
            SessionConfiguration configuration = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    List.of(new OutputConfiguration(target)), handler::post, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession configured) {
                    if (closing) {
                        configured.close();
                        return;
                    }
                    session = configured;
                    try {
                        CaptureRequest.Builder request = opened.createCaptureRequest(template);
                        request.addTarget(target);
                        if (range != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range);
                        configured.setRepeatingRequest(request.build(), null, handler);
                        active = true;
                        started.complete(null);
                    } catch (CameraAccessException | IllegalArgumentException | IllegalStateException error) {
                        failed("camera_video_request_failed");
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession configured) {
                    configured.close();
                    failed("camera_video_configuration_failed");
                }
            });
            opened.createCaptureSession(configuration);
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException error) {
            failed("camera_video_configuration_failed");
        }
    }

    private void failed(String message) {
        active = false;
        started.completeExceptionally(new SensorServer.ApiException(503, message));
    }

    boolean active() {
        return active;
    }

    @Override
    public void close() {
        closing = true;
        active = false;
        handler.post(() -> {
            if (session != null) session.close();
            if (camera != null) camera.close();
            thread.quitSafely();
        });
        try {
            thread.join(800);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
