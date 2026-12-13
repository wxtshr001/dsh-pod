package io.github.localsensorbridge;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Size;
import android.view.Surface;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Owns the latest available camera frame and lets the capture callback replace it independently. */
final class RawCameraFrames implements AutoCloseable {
    private final Object lock = new Object();
    private final ImageReader reader;
    private final boolean sensorUsesBoottime;
    private Frame latest;
    private IOException failure;
    private boolean closed;

    RawCameraFrames(Size size, boolean sensorUsesBoottime) {
        // Leave two acquisition slots available while the consumer and latest frame each hold one.
        reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 4);
        this.sensorUsesBoottime = sensorUsesBoottime;
    }

    Surface surface() {
        return reader.getSurface();
    }

    void start(Handler handler) {
        reader.setOnImageAvailableListener(this::onImageAvailable, handler);
    }

    private void onImageAvailable(ImageReader source) {
        synchronized (lock) {
            if (closed || failure != null) return;
            Image image = null;
            try {
                image = source.acquireLatestImage();
                if (image == null) return;
                long timestamp = sensorUsesBoottime ? image.getTimestamp() : SystemClock.elapsedRealtimeNanos();
                if (latest != null) latest.close();
                latest = new Frame(image, timestamp);
            } catch (IllegalStateException | UnsupportedOperationException error) {
                if (image != null) image.close();
                failure = new IOException("camera_frame_acquisition_failed", error);
            }
            lock.notifyAll();
        }
    }

    Frame take(long deadlineNs, BooleanSupplier active) throws IOException, InterruptedException {
        synchronized (lock) {
            while (latest == null && failure == null && !closed && active.getAsBoolean()) {
                long remaining = deadlineNs - System.nanoTime();
                if (remaining <= 0) return null;
                TimeUnit.NANOSECONDS.timedWait(lock, Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)));
            }
            if (failure != null) throw failure;
            if (closed || !active.getAsBoolean()) throw new IOException("camera_frame_capture_stopped");
            Frame result = latest;
            latest = null;
            return result;
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            closed = true;
            reader.setOnImageAvailableListener(null, null);
            if (latest != null) latest.close();
            latest = null;
            reader.close();
            lock.notifyAll();
        }
    }

    record Frame(Image image, long timestampNs) implements AutoCloseable {
        Rect crop() {
            return image.getCropRect();
        }

        void copyI420(Rect expectedCrop, byte[] data) throws IOException {
            Rect crop = crop();
            if (!expectedCrop.equals(crop)) throw new IOException("camera_frame_crop_changed");
            int width = crop.width();
            int height = crop.height();
            int pixels = width * height;
            Image.Plane[] planes = image.getPlanes();
            if (planes == null || planes.length != 3) throw new IOException("camera_frame_planes_unavailable");
            try {
                copyPlane(planes[0], crop.left, crop.top, width, height, data, 0);
                copyPlane(planes[1], crop.left >> 1, crop.top >> 1, width >> 1, height >> 1, data, pixels);
                copyPlane(planes[2], crop.left >> 1, crop.top >> 1, width >> 1, height >> 1, data,
                        pixels + pixels / 4);
            } catch (IllegalArgumentException | IllegalStateException error) {
                throw new IOException("camera_frame_layout_unavailable", error);
            }
        }

        private static void copyPlane(Image.Plane plane, int left, int top, int width, int height,
                                      byte[] data, int offset) {
            Yuv420.copyPlane(plane.getBuffer(), plane.getRowStride(), plane.getPixelStride(),
                    left, top, width, height, data, offset);
        }

        @Override
        public void close() {
            image.close();
        }
    }
}
