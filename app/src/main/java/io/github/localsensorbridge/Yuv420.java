package io.github.localsensorbridge;

import java.nio.ByteBuffer;

/** Repack Android YUV_420_888 planes as contiguous Y, U, and V planes. */
final class Yuv420 {
    private Yuv420() {}

    static int packedSize(int width, int height) {
        if (width <= 0 || height <= 0 || (width & 1) != 0 || (height & 1) != 0) {
            throw new IllegalArgumentException("I420 requires positive even dimensions");
        }
        int pixels = Math.multiplyExact(width, height);
        return Math.addExact(pixels, pixels / 2);
    }

    static void copyPlane(ByteBuffer plane, int rowStride, int pixelStride, int left, int top,
                          int width, int height, byte[] target, int offset) {
        if (left < 0 || top < 0 || width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) {
            throw new IllegalArgumentException("Invalid YUV plane geometry");
        }
        long lastColumn = ((long) left + width - 1) * pixelStride;
        long lastRow = plane.position() + ((long) top + height - 1) * rowStride;
        if (lastColumn >= rowStride || lastRow + lastColumn >= plane.limit()
                || offset < 0 || offset + (long) width * height > target.length) {
            throw new IllegalArgumentException("YUV plane view exceeds the available data");
        }

        int start = plane.position() + top * rowStride + left * pixelStride;
        if (pixelStride == 1) {
            ByteBuffer rows = plane.duplicate();
            for (int y = 0; y < height; y++) {
                rows.position(start + y * rowStride);
                rows.get(target, offset + y * width, width);
            }
        } else {
            for (int y = 0; y < height; y++) {
                int row = start + y * rowStride;
                int out = offset + y * width;
                for (int x = 0; x < width; x++) target[out + x] = plane.get(row + x * pixelStride);
            }
        }
    }
}
