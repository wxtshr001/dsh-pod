package io.github.localsensorbridge;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.util.Size;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

final class MediaFeatures {
    static final ReentrantLock CAMERA_LOCK = new ReentrantLock();
    static final ReentrantLock MICROPHONE_LOCK = new ReentrantLock();
    private static final int AUDIO_RATE = 16_000;
    private static final int MAX_PACKET_BYTES = 4 * 1024 * 1024;
    private final Context context;
    private final CameraManager cameraManager;

    MediaFeatures(Context context) {
        this.context = context;
        cameraManager = context.getSystemService(CameraManager.class);
    }

    JSONObject capabilities(JSONArray errors) throws Exception {
        boolean camera = SensorServer.probe(errors, "media_camera_probe_failed", false,
                () -> context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY));
        boolean microphone = SensorServer.probe(errors, "media_microphone_probe_failed", false,
                () -> context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_MICROPHONE));
        return new JSONObject()
                .put("hardware_avc_encoder", SensorServer.probe(errors, "media_codec_probe_failed", false,
                        MediaAvcEncoder::hasHardwareEncoder))
                .put("camera_video", camera)
                .put("camera_frames", camera)
                .put("microphone_stream", microphone)
                .put("microphone_blocks", microphone)
                .put("screen_video", true)
                .put("screen_consent_ready", SensorServer.probe(errors, "screen_consent_probe_failed", false,
                        ProjectionService::isReady));
    }

    boolean handle(String method, String path, Map<String, String> query, byte[] body,
                   SensorServer.Response output) throws Exception {
        if (method.equals("GET") && path.equals("/v1/media/codecs")) {
            output.json(codecList());
            return true;
        }
        if (!method.equals("POST")) return false;
        switch (path) {
            case "/v1/camera/video" -> cameraVideo(query, output);
            case "/v1/camera/frames" -> cameraFrames(query, output);
            case "/v1/microphone/stream" -> microphone(query, output);
            case "/v1/microphone/blocks" -> microphoneBlocks(query, output);
            case "/v1/screen/video" -> screenVideo(query, output);
            default -> { return false; }
        }
        return true;
    }

    private static JSONObject codecList() throws Exception {
        JSONArray codecs = new JSONArray();
        for (MediaCodecInfo codec : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            JSONObject entry = new JSONObject()
                    .put("name", codec.getName())
                    .put("encoder", codec.isEncoder())
                    .put("hardware_accelerated", codec.isHardwareAccelerated())
                    .put("vendor", codec.isVendor());
            JSONArray types = new JSONArray();
            for (String type : codec.getSupportedTypes()) {
                if (!type.startsWith("video/") && !type.startsWith("audio/")) continue;
                JSONObject details = new JSONObject().put("mime", type);
                MediaCodecInfo.CodecCapabilities caps = codec.getCapabilitiesForType(type);
                MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
                if (video != null) {
                    details.put("width", new JSONArray().put(video.getSupportedWidths().getLower())
                                    .put(video.getSupportedWidths().getUpper()))
                            .put("height", new JSONArray().put(video.getSupportedHeights().getLower())
                                    .put(video.getSupportedHeights().getUpper()));
                }
                types.put(details);
            }
            if (types.length() > 0) codecs.put(entry.put("types", types));
        }
        return new JSONObject().put("codecs", codecs);
    }

    private record CameraMode(String id, Size size) {}

    private static int lensFacing(Map<String, String> query) throws SensorServer.ApiException {
        return switch (query.getOrDefault("facing", "back")) {
            case "back" -> CameraCharacteristics.LENS_FACING_BACK;
            case "front" -> CameraCharacteristics.LENS_FACING_FRONT;
            default -> throw new SensorServer.ApiException(400, "facing_must_be_front_or_back");
        };
    }

    private CameraMode cameraMode(Map<String, String> query, int fps, boolean hardware) throws Exception {
        int lens = lensFacing(query);
        Size requested = new Size(integer(query, "width", 1280, 160, 1920),
                integer(query, "height", 720, 120, 1920));
        boolean explicit = query.containsKey("width") || query.containsKey("height");
        try {
            if (cameraManager != null) {
                for (String id : cameraManager.getCameraIdList()) {
                    CameraCharacteristics camera = cameraManager.getCameraCharacteristics(id);
                    Integer direction = camera.get(CameraCharacteristics.LENS_FACING);
                    if (direction == null || direction != lens) continue;
                    StreamConfigurationMap config = camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    Size[] sizes = config == null ? null : config.getOutputSizes(MediaCodec.class);
                    if (sizes == null) continue;
                    Size size = Arrays.stream(sizes)
                            .filter(s -> explicit ? s.equals(requested) : s.getWidth() <= 1920 && s.getHeight() <= 1080)
                            .filter(s -> MediaAvcEncoder.find(s, fps, hardware) != null)
                            .min(Comparator.comparingInt(s -> Math.abs(s.getWidth() - requested.getWidth())
                                    + Math.abs(s.getHeight() - requested.getHeight())))
                            .orElse(null);
                    if (size != null) return new CameraMode(id, size);
                }
            }
        } catch (CameraAccessException error) {
            throw new SensorServer.ApiException(503, "camera_unavailable");
        }
        throw new SensorServer.ApiException(422, "camera_video_configuration_unavailable");
    }

    private record RawCameraMode(String id, Size size, boolean sensorUsesBoottime, int orientation) {}

    private RawCameraMode rawCameraMode(Map<String, String> query) throws Exception {
        int lens = lensFacing(query);
        int width = integer(query, "width", 1280, 160, 1920);
        int height = integer(query, "height", 720, 120, 1080);
        if ((width & 1) != 0 || (height & 1) != 0) {
            throw new SensorServer.ApiException(400, "camera_frame_dimensions_must_be_even");
        }
        try {
            if (cameraManager != null) {
                for (String id : cameraManager.getCameraIdList()) {
                    CameraCharacteristics camera = cameraManager.getCameraCharacteristics(id);
                    Integer direction = camera.get(CameraCharacteristics.LENS_FACING);
                    if (direction == null || direction != lens) continue;
                    StreamConfigurationMap config = camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    Size[] supported = config == null ? null : config.getOutputSizes(ImageFormat.YUV_420_888);
                    if (supported == null) continue;
                    Size chosen = Arrays.stream(supported)
                            .filter(s -> s.getWidth() >= 160 && s.getHeight() >= 120
                                    && s.getWidth() <= 1920 && s.getHeight() <= 1080
                                    && (s.getWidth() & 1) == 0 && (s.getHeight() & 1) == 0)
                            .filter(s -> !query.containsKey("width") || s.getWidth() == width)
                            .filter(s -> !query.containsKey("height") || s.getHeight() == height)
                            .min(Comparator.comparingInt(s -> Math.abs(s.getWidth() - width)
                                    + Math.abs(s.getHeight() - height)))
                            .orElse(null);
                    if (chosen == null) continue;
                    Integer sensorClock = camera.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
                    boolean boottime = sensorClock != null
                            && sensorClock == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
                    Integer orientation = camera.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    return new RawCameraMode(id, chosen, boottime, orientation == null ? 0 : orientation);
                }
            }
        } catch (CameraAccessException error) {
            throw new SensorServer.ApiException(503, "camera_unavailable");
        }
        throw new SensorServer.ApiException(422, "camera_frame_configuration_unavailable");
    }

    private void cameraFrames(Map<String, String> query, SensorServer.Response output) throws Exception {
        permission(Manifest.permission.CAMERA, "camera_permission_required");
        int seconds = integer(query, "seconds", 5, 1, 120);
        int fps = integer(query, "fps", 30, 1, 60);
        if (!CAMERA_LOCK.tryLock()) throw new SensorServer.ApiException(409, "camera_busy");
        try {
            RawCameraMode mode = rawCameraMode(query);
            try (RawCameraFrames frames = new RawCameraFrames(mode.size(), mode.sensorUsesBoottime());
                 MediaCameraInput camera = new MediaCameraInput(cameraManager, mode.id(), frames.surface(),
                         fps, CameraDevice.TEMPLATE_PREVIEW, frames::start)) {
                Rect crop;
                byte[] bytes;
                long firstTimestamp;
                try (RawCameraFrames.Frame frame = frames.take(
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(5), camera::active)) {
                    if (frame == null) throw new SensorServer.ApiException(504, "camera_first_frame_timeout");
                    crop = frame.crop();
                    int size = Yuv420.packedSize(crop.width(), crop.height());
                    if (size > MAX_PACKET_BYTES) {
                        throw new SensorServer.ApiException(422, "camera_frame_packet_too_large");
                    }
                    bytes = new byte[size];
                    frame.copyI420(crop, bytes);
                    firstTimestamp = frame.timestampNs();
                } catch (IllegalArgumentException unsupported) {
                    throw new SensorServer.ApiException(422, "camera_frame_crop_unsupported");
                }
                JSONObject metadata = new JSONObject()
                        .put("width", crop.width()).put("height", crop.height()).put("format", "i420")
                        .put("fps", fps).put("frame_bytes", bytes.length)
                        .put("timestamp_clock", "boottime")
                        .put("timestamp_source", mode.sensorUsesBoottime() ? "sensor" : "acquired")
                        .put("orientation", mode.orientation()).put("camera_id", mode.id());
                output.packets("video/x-raw", metadata, sink -> {
                    long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
                    long periodNs = TimeUnit.SECONDS.toNanos(1) / fps;
                    long nextTimestamp = firstTimestamp + periodNs;
                    sink.send(bytes, bytes.length, firstTimestamp);
                    while (System.nanoTime() < end) {
                        long timestamp;
                        try (RawCameraFrames.Frame frame = frames.take(end, camera::active)) {
                            if (frame == null) break;
                            timestamp = frame.timestampNs();
                            // Allow common fractional hardware rates and small per-frame variations.
                            if (timestamp + TimeUnit.MILLISECONDS.toNanos(1) < nextTimestamp) continue;
                            frame.copyI420(crop, bytes);
                        }
                        nextTimestamp = Math.max(nextTimestamp + periodNs, timestamp + periodNs
                                - TimeUnit.MILLISECONDS.toNanos(1));
                        sink.send(bytes, bytes.length, timestamp);
                    }
                });
            }
        } finally {
            CAMERA_LOCK.unlock();
        }
    }

    private void cameraVideo(Map<String, String> query, SensorServer.Response output) throws Exception {
        permission(Manifest.permission.CAMERA, "camera_permission_required");
        int seconds = integer(query, "seconds", 5, 1, 120);
        int fps = integer(query, "fps", 30, 15, 60);
        int bitrate = integer(query, "bitrate", 4_000_000, 120_000, 16_000_000);
        boolean hardware = hardwareOnly(query);
        if (!CAMERA_LOCK.tryLock()) throw new SensorServer.ApiException(409, "camera_busy");
        try {
            CameraMode mode = cameraMode(query, fps, hardware);
            try (MediaAvcEncoder encoder = new MediaAvcEncoder(mode.size(), fps, bitrate, hardware);
                 MediaCameraInput input = new MediaCameraInput(cameraManager, mode.id(), encoder.surface(), fps)) {
                output.stream("video/h264", sink -> encoder.write(sink, seconds, input::active));
            }
        } finally {
            CAMERA_LOCK.unlock();
        }
    }

    @SuppressLint("MissingPermission") // Checks RECORD_AUDIO before opening the recorder.
    private void microphone(Map<String, String> query, SensorServer.Response output) throws Exception {
        permission(Manifest.permission.RECORD_AUDIO, "microphone_permission_required");
        int seconds = integer(query, "seconds", 5, 1, 120);
        if (!MICROPHONE_LOCK.tryLock()) throw new SensorServer.ApiException(409, "microphone_busy");
        try {
            int channels = AudioFormat.CHANNEL_IN_MONO;
            int encoding = AudioFormat.ENCODING_PCM_16BIT;
            int minimum = AudioRecord.getMinBufferSize(AUDIO_RATE, channels, encoding);
            if (minimum <= 0) throw new SensorServer.ApiException(503, "microphone_unavailable");
            AudioRecord recorder = new AudioRecord(MediaRecorder.AudioSource.MIC, AUDIO_RATE,
                    channels, encoding, minimum * 2);
            try {
                if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                    throw new SensorServer.ApiException(503, "microphone_unavailable");
                }
                recorder.startRecording();
                if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new SensorServer.ApiException(503, "microphone_unavailable");
                }
                output.stream("application/octet-stream", sink -> {
                    int remaining = AUDIO_RATE * Short.BYTES * seconds;
                    byte[] buffer = new byte[2048];
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds + 4);
                    while (remaining > 0) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                        if (System.nanoTime() >= deadline) throw new java.io.IOException("microphone_timeout");
                        int count = recorder.read(buffer, 0, Math.min(remaining, buffer.length), AudioRecord.READ_NON_BLOCKING);
                        if (count < 0) throw new java.io.IOException("microphone_read_failed");
                        if (count == 0) {
                            Thread.sleep(10);
                            continue;
                        }
                        sink.write(buffer, 0, count);
                        sink.flush();
                        remaining -= count;
                    }
                });
            } finally {
                try {
                    if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) recorder.stop();
                } finally {
                    recorder.release();
                }
            }
        } finally {
            MICROPHONE_LOCK.unlock();
        }
    }

    @SuppressLint("MissingPermission") // Checks RECORD_AUDIO before opening the recorder.
    private void microphoneBlocks(Map<String, String> query, SensorServer.Response output) throws Exception {
        permission(Manifest.permission.RECORD_AUDIO, "microphone_permission_required");
        int sampleRate = integer(query, "rate", AUDIO_RATE, 8_000, 48_000);
        int channels = integer(query, "channels", 1, 1, 2);
        int blockMs = integer(query, "block_ms", 20, 5, 250);
        int seconds = integer(query, "seconds", 5, 1, 120);
        if (!MICROPHONE_LOCK.tryLock()) throw new SensorServer.ApiException(409, "microphone_busy");
        try {
            int mask = channels == 1 ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
            int encoding = AudioFormat.ENCODING_PCM_16BIT;
            int minimum = AudioRecord.getMinBufferSize(sampleRate, mask, encoding);
            if (minimum <= 0) throw new SensorServer.ApiException(422, "microphone_configuration_unavailable");
            int blockFrames = sampleRate * blockMs / 1000;
            short[] samples = new short[blockFrames * channels];
            byte[] bytes = new byte[samples.length * Short.BYTES];
            AudioRecord recorder = new AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, mask, encoding,
                    Math.max(minimum * 2, bytes.length * 2));
            try {
                if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                    throw new SensorServer.ApiException(503, "microphone_unavailable");
                }
                recorder.startRecording();
                if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new SensorServer.ApiException(503, "microphone_unavailable");
                }
                JSONObject metadata = new JSONObject()
                        .put("rate", sampleRate).put("channels", channels).put("format", "s16le")
                        .put("block_ms", blockMs).put("block_frames", blockFrames)
                        .put("timestamp_clock", "boottime").put("timestamp_source", "capture_estimate");
                output.packets("audio/x-raw", metadata, sink -> {
                    AudioTimestamp anchor = new AudioTimestamp();
                    int totalSamples = sampleRate * seconds * channels;
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds + 4);
                    long nextTimestamp = 0L;
                    for (int consumed = 0; consumed < totalSamples;) {
                        int count = Math.min(samples.length, totalSamples - consumed);
                        readAudioBlock(recorder, samples, count, deadline);
                        for (int i = 0; i < count; i++) {
                            bytes[2 * i] = (byte) samples[i];
                            bytes[2 * i + 1] = (byte) (samples[i] >> 8);
                        }
                        long durationNs = audioFrameTime(count / channels, sampleRate);
                        long timestamp = SystemClock.elapsedRealtimeNanos() - durationNs;
                        if (recorder.getTimestamp(anchor, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS
                                && anchor.nanoTime > 0) {
                            timestamp = anchor.nanoTime
                                    + audioFrameTime((long) consumed / channels - anchor.framePosition, sampleRate);
                        }
                        timestamp = Math.max(timestamp, nextTimestamp);
                        nextTimestamp = timestamp + durationNs;
                        sink.send(bytes, count * Short.BYTES, timestamp);
                        consumed += count;
                    }
                });
            } finally {
                try {
                    if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) recorder.stop();
                } finally {
                    recorder.release();
                }
            }
        } finally {
            MICROPHONE_LOCK.unlock();
        }
    }

    private static void readAudioBlock(AudioRecord recorder, short[] samples, int count, long deadline)
            throws IOException, InterruptedException {
        for (int offset = 0; offset < count;) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (System.nanoTime() >= deadline) throw new IOException("microphone_timeout");
            int read = recorder.read(samples, offset, count - offset, AudioRecord.READ_NON_BLOCKING);
            if (read < 0) throw new IOException("microphone_read_failed");
            if (read == 0) Thread.sleep(2);
            else offset += read;
        }
    }

    private static long audioFrameTime(long frames, int sampleRate) {
        return frames * TimeUnit.SECONDS.toNanos(1) / sampleRate;
    }

    private void screenVideo(Map<String, String> query, SensorServer.Response output) throws Exception {
        int seconds = integer(query, "seconds", 5, 1, 120);
        int fps = integer(query, "fps", 30, 15, 60);
        int bitrate = integer(query, "bitrate", 4_000_000, 120_000, 16_000_000);
        boolean hardware = hardwareOnly(query);
        Rect bounds = context.getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
        float scale = Math.min(1f, 1280f / Math.max(bounds.width(), bounds.height()));
        Size size = new Size(integer(query, "width", (int) (bounds.width() * scale) & ~15, 160, 1920),
                integer(query, "height", (int) (bounds.height() * scale) & ~15, 160, 1920));
        try (ProjectionService.Capture capture = ProjectionService.claim();
             MediaAvcEncoder encoder = new MediaAvcEncoder(size, fps, bitrate, hardware)) {
            VirtualDisplay display = capture.projection().createVirtualDisplay("phonehw-screen", size.getWidth(),
                    size.getHeight(), context.getResources().getDisplayMetrics().densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, encoder.surface(), null, null);
            if (display == null) throw new SensorServer.ApiException(503, "screen_virtual_display_unavailable");
            try {
                output.stream("video/h264", sink -> encoder.write(sink, seconds, capture::active));
            } finally {
                display.release();
            }
        }
    }

    private void permission(String permission, String error) throws SensorServer.ApiException {
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            throw new SensorServer.ApiException(403, error);
        }
    }

    private static boolean hardwareOnly(Map<String, String> query) throws SensorServer.ApiException {
        return switch (query.getOrDefault("hardware", "true")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new SensorServer.ApiException(400, "hardware_must_be_true_or_false");
        };
    }

    private static int integer(Map<String, String> query, String name, int fallback, int min, int max)
            throws SensorServer.ApiException {
        String value = query.get(name);
        if (value == null) return fallback;
        try {
            int n = Integer.parseInt(value);
            if (n >= min && n <= max) return n;
        } catch (NumberFormatException ignored) {
        }
        throw new SensorServer.ApiException(400, name + "_must_be_between_" + min + "_and_" + max);
    }
}
