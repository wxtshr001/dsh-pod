package io.github.localsensorbridge;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;

/** One HTTP byte range over a private file, without buffering the file in memory. */
final class ResourceRange {
    final long start, end, size;

    private ResourceRange(long start, long end, long size) {
        this.start = start; this.end = end; this.size = size;
    }

    static ResourceRange parse(String header, long size) {
        if (header == null || size <= 0 || !header.matches("bytes=[0-9]*-[0-9]*")) return null;
        String[] bounds = header.substring(6).split("-", -1);
        if (bounds[0].isEmpty() && bounds[1].isEmpty()) return null;
        try {
            long start, end;
            if (bounds[0].isEmpty()) {
                long suffix = Long.parseLong(bounds[1]);
                if (suffix <= 0) return null;
                start = suffix >= size ? 0 : size - suffix;
                end = size - 1;
            } else {
                start = Long.parseLong(bounds[0]);
                if (start >= size) return null;
                end = bounds[1].isEmpty() ? size - 1 : Math.min(Long.parseLong(bounds[1]), size - 1);
                if (end < start) return null;
            }
            return new ResourceRange(start, end, size);
        } catch (NumberFormatException invalid) { return null; }
    }

    long length() { return end - start + 1; }

    InputStream open(Path file) throws IOException {
        SeekableByteChannel channel = Files.newByteChannel(file);
        try {
            channel.position(start);
            return new FilterInputStream(Channels.newInputStream(channel)) {
                long remaining = length();
                @Override public int read() throws IOException {
                    if (remaining == 0) return -1;
                    int value = super.read();
                    if (value >= 0) remaining--;
                    return value;
                }
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    if (len == 0) return 0;
                    if (remaining == 0) return -1;
                    int count = in.read(b, off, (int)Math.min((long)len, remaining));
                    if (count > 0) remaining -= count;
                    return count;
                }
            };
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }
}
