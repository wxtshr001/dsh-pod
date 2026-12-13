package io.github.localsensorbridge;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Size;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

final class PhoneSensors {
    private static final int SAMPLE_RATE = 16_000;
    private final Context context;
    private final CameraManager cameras;

    PhoneSensors(Context context) {
        this.context = context;
        this.cameras = context.getSystemService(CameraManager.class);
    }

    String capabilities() throws Failure {
        List<String> facing = new ArrayList<>();
        if (cameraId(false) != null) facing.add("\"back\"");
        if (cameraId(true) != null) facing.add("\"front\"");
        return "{\"cameras\":[" + String.join(",", facing) + "],\"microphone\":"
                + context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_MICROPHONE) + "}";
    }

    private String cameraId(boolean front) throws Failure {
        int lens = front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        try {
            for (String id : cameras.getCameraIdList()) {
                Integer facing = cameras.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == lens) return id;
            }
            return null;
        } catch (CameraAccessException | SecurityException error) {
            throw new Failure("camera_unavailable");
        }
    }

    @SuppressLint("MissingPermission") // The activity grants permission before starting the camera FGS.
    byte[] photo(boolean front) throws Failure, InterruptedException {
        String id = cameraId(front);
        if (id == null) throw new Failure("camera_unavailable");
        Size size;
        try {
            StreamConfigurationMap formats = cameras.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = formats == null ? null : formats.getOutputSizes(ImageFormat.JPEG);
            if (sizes == null || sizes.length == 0) throw new Failure("camera_unavailable");
            Comparator<Size> area = Comparator.comparingLong(s -> (long) s.getWidth() * s.getHeight());
            size = Arrays.stream(sizes)
                    .filter(s -> Math.max(s.getWidth(), s.getHeight()) <= 1920)
                    .max(area).orElseGet(() -> Arrays.stream(sizes).min(area).orElseThrow());
        } catch (CameraAccessException | SecurityException error) {
            throw new Failure("camera_unavailable");
        }

        HandlerThread thread = new HandlerThread("sensor-bridge-camera");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        AtomicBoolean finished = new AtomicBoolean();
        CompletableFuture<byte[]> result = new CompletableFuture<>();
        ImageReader reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.JPEG, 2);
        reader.setOnImageAvailableListener(source -> {
            if (finished.get()) return;
            try (Image image = source.acquireNextImage()) {
                if (image != null) {
                    ByteBuffer buffer = image.getPlanes()[0].getBuffer();
                    byte[] jpeg = new byte[buffer.remaining()];
                    buffer.get(jpeg);
                    result.complete(jpeg);
                }
            }
        }, handler);
        CameraDevice[] opened = new CameraDevice[1]; // Read and written on the camera handler.
        try {
            cameras.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice camera) {
                    if (finished.get()) {
                        camera.close();
                        return;
                    }
                    opened[0] = camera;
                    capture(camera, reader, handler, finished, result);
                }

                @Override
                public void onDisconnected(CameraDevice camera) {
                    camera.close();
                    result.completeExceptionally(new Failure("camera_unavailable"));
                }

                @Override
                public void onError(CameraDevice camera, int error) {
                    onDisconnected(camera);
                }
            }, handler);
            return result.get(8, TimeUnit.SECONDS);
        } catch (CameraAccessException | SecurityException error) {
            throw new Failure("camera_unavailable");
        } catch (ExecutionException error) {
            throw new Failure("camera_capture_failed");
        } catch (TimeoutException error) {
            throw new Failure("camera_timeout");
        } finally {
            finished.set(true);
            handler.post(() -> {
                if (opened[0] != null) opened[0].close();
                reader.close();
                thread.quitSafely();
            });
            if (!Thread.currentThread().isInterrupted()) thread.join(1000);
        }
    }

    @SuppressWarnings("deprecation") // This overload keeps camera callbacks on their dedicated handler.
    private static void capture(CameraDevice camera, ImageReader reader, Handler handler,
                                AtomicBoolean finished, CompletableFuture<byte[]> result) {
        try {
            camera.createCaptureSession(List.of(reader.getSurface()), new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession session) {
                    if (finished.get()) {
                        session.close();
                        return;
                    }
                    try {
                        CaptureRequest.Builder request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
                        request.addTarget(reader.getSurface());
                        session.capture(request.build(), null, handler);
                    } catch (CameraAccessException | IllegalStateException error) {
                        result.completeExceptionally(error);
                    }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession session) {
                    result.completeExceptionally(new Failure("camera_capture_failed"));
                }
            }, handler);
        } catch (CameraAccessException | IllegalStateException error) {
            result.completeExceptionally(error);
        }
    }

    @SuppressLint("MissingPermission") // The activity grants permission before starting the microphone FGS.
    byte[] record(int seconds) throws Failure, InterruptedException {
        int channels = AudioFormat.CHANNEL_IN_MONO;
        int encoding = AudioFormat.ENCODING_PCM_16BIT;
        int minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, channels, encoding);
        if (minimum <= 0) throw new Failure("microphone_unavailable");
        AudioRecord recorder;
        try {
            recorder = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, channels, encoding, minimum * 2);
        } catch (IllegalArgumentException | SecurityException error) {
            throw new Failure("microphone_unavailable");
        }
        try {
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) throw new Failure("microphone_unavailable");
            recorder.startRecording();
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new Failure("microphone_unavailable");
            }
            byte[] bytes = new byte[44 + SAMPLE_RATE * 2 * seconds];
            ByteBuffer wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            wav.position(44);
            short[] samples = new short[1024];
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds + 3);
            while (wav.hasRemaining()) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (System.nanoTime() > deadline) throw new Failure("microphone_timeout");
                int count = recorder.read(samples, 0, Math.min(samples.length, wav.remaining() / 2),
                        AudioRecord.READ_NON_BLOCKING);
                if (count < 0) throw new Failure("microphone_read_failed");
                if (count == 0) Thread.sleep(10);
                for (int i = 0; i < count; i++) wav.putShort(samples[i]);
            }
            writeWavHeader(bytes);
            return bytes;
        } catch (IllegalStateException | SecurityException error) {
            throw new Failure("microphone_unavailable");
        } finally {
            try {
                if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) recorder.stop();
            } finally {
                recorder.release();
            }
        }
    }

    private static void writeWavHeader(byte[] bytes) {
        ByteBuffer header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        header.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(bytes.length - 8);
        header.put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16);
        header.putShort((short) 1).putShort((short) 1).putInt(SAMPLE_RATE);
        header.putInt(SAMPLE_RATE * 2).putShort((short) 2).putShort((short) 16);
        header.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(bytes.length - 44);
    }

    static final class Failure extends Exception {
        final String code;

        Failure(String code) {
            this.code = code;
        }
    }
}
