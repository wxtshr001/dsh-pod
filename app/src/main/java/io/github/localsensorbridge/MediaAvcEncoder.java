package io.github.localsensorbridge;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.util.Size;
import android.view.Surface;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

final class MediaAvcEncoder implements AutoCloseable {
    private static final String AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final byte[] START_CODE = {0, 0, 0, 1};
    private final MediaCodec codec;
    private final Surface input;

    MediaAvcEncoder(Size size, int fps, int bitrate, boolean hardwareOnly) throws Exception {
        MediaCodecInfo selected = find(size, fps, hardwareOnly);
        if (selected == null) throw new SensorServer.ApiException(422, "avc_encoder_configuration_unavailable");
        MediaFormat format = MediaFormat.createVideoFormat(AVC, size.getWidth(), size.getHeight());
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        codec = MediaCodec.createByCodecName(selected.getName());
        Surface surface = null;
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = codec.createInputSurface();
            codec.start();
            input = surface;
        } catch (IllegalStateException | IllegalArgumentException error) {
            if (surface != null) surface.release();
            codec.release();
            throw new SensorServer.ApiException(503, "avc_encoder_start_failed");
        }
    }

    static boolean hasHardwareEncoder() {
        return codecs().stream().anyMatch(info -> info.isHardwareAccelerated() && supportsSurface(info));
    }

    static MediaCodecInfo find(Size size, int fps, boolean hardwareOnly) {
        MediaCodecInfo fallback = null;
        for (MediaCodecInfo info : codecs()) {
            if (hardwareOnly && !info.isHardwareAccelerated() || !supportsSurface(info)) continue;
            MediaCodecInfo.VideoCapabilities caps = info.getCapabilitiesForType(AVC).getVideoCapabilities();
            if (!caps.areSizeAndRateSupported(size.getWidth(), size.getHeight(), fps)) continue;
            if (info.isHardwareAccelerated()) return info;
            if (fallback == null) fallback = info;
        }
        return fallback;
    }

    private static List<MediaCodecInfo> codecs() {
        return Arrays.stream(new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos())
                .filter(MediaCodecInfo::isEncoder)
                .filter(info -> Arrays.asList(info.getSupportedTypes()).contains(AVC))
                .collect(java.util.stream.Collectors.toList());
    }

    private static boolean supportsSurface(MediaCodecInfo info) {
        return Arrays.stream(info.getCapabilitiesForType(AVC).colorFormats)
                .anyMatch(color -> color == MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
    }

    Surface surface() {
        return input;
    }

    void write(OutputStream output, int seconds, BooleanSupplier active) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        long drainBy = Long.MAX_VALUE;
        boolean headersWritten = false;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int frames = 0;
        while (!Thread.currentThread().isInterrupted()) {
            long now = System.nanoTime();
            if (drainBy == Long.MAX_VALUE && (now >= end || !active.getAsBoolean())) {
                codec.signalEndOfInputStream();
                drainBy = now + TimeUnit.SECONDS.toNanos(2);
            }
            if (now >= drainBy) throw new IOException("encoder_drain_timeout");
            int index = codec.dequeueOutputBuffer(info, 50_000);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && !headersWritten) {
                MediaFormat format = codec.getOutputFormat();
                for (String key : List.of("csd-0", "csd-1")) {
                    ByteBuffer header = format.getByteBuffer(key);
                    if (header != null && header.hasRemaining()) {
                        writeBuffer(output, header);
                        headersWritten = true;
                    }
                }
            }
            if (index < 0) continue;
            boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            try {
                ByteBuffer data = codec.getOutputBuffer(index);
                if (data != null && info.size > 0 && (!config || !headersWritten)) {
                    data.position(info.offset).limit(info.offset + info.size);
                    writeBuffer(output, data);
                    output.flush();
                    if (config) headersWritten = true;
                    else frames++;
                }
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                if (frames == 0) throw new IOException("encoder_produced_no_frames");
                return;
            }
        }
        throw new InterruptedException();
    }

    private static void writeBuffer(OutputStream output, ByteBuffer data) throws IOException {
        int offset = data.position();
        boolean startCode = data.remaining() >= 3 && data.get(offset) == 0 && data.get(offset + 1) == 0
                && (data.get(offset + 2) == 1 || (data.remaining() >= 4 && data.get(offset + 2) == 0
                && data.get(offset + 3) == 1));
        byte[] sample = new byte[data.remaining()];
        data.get(sample);
        if (startCode) {
            output.write(sample);
            return;
        }
        // Android AVC output normally starts with an Annex B marker. Convert vendor AVCC samples too.
        ByteBuffer lengths = ByteBuffer.wrap(sample);
        boolean valid = sample.length > Integer.BYTES;
        while (valid && lengths.hasRemaining()) {
            if (lengths.remaining() < Integer.BYTES) {
                valid = false;
                break;
            }
            int length = lengths.getInt();
            if (length <= 0 || length > lengths.remaining()) {
                valid = false;
                break;
            }
            lengths.position(lengths.position() + length);
        }
        if (!valid) {
            output.write(START_CODE);
            output.write(sample);
            return;
        }
        lengths.rewind();
        while (lengths.hasRemaining()) {
            int length = lengths.getInt();
            output.write(START_CODE);
            output.write(sample, lengths.position(), length);
            lengths.position(lengths.position() + length);
        }
    }

    @Override
    public void close() {
        try {
            codec.release();
        } finally {
            input.release();
        }
    }
}
