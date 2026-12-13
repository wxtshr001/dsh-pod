package io.github.localsensorbridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;
import org.json.JSONObject;

/** File arguments for a trusted one-shot DEX. Only committed document keys cross the page API. */
final class PageFiles implements AutoCloseable {
    private final Path source;
    final Path destination;

    static boolean reference(String key) {
        return key != null && key.matches("files/[a-f0-9-]{36}\\.(bin|jpg|png|webp)");
    }

    static boolean saveAs(String mime, String name) {
        return mime != null && mime.matches("[A-Za-z0-9.+-]{1,64}/[A-Za-z0-9.+-]{1,96}") &&
                name != null && !name.trim().isEmpty() && !name.equals(".") && !name.equals("..") &&
                name.matches("[^/\\\\\\p{Cntrl}]{1,180}");
    }

    static Path source(AppStore.Release release, String key) {
        return reference(key) && release.usable() ? release.resource(key) : null;
    }

    PageFiles(Path cache, AppStore.Release release, String key) throws IOException {
        source = key.isEmpty() ? null : source(release, key);
        if (!key.isEmpty() && source == null) throw new IOException("missing document");
        destination = cache.resolve("phonehw-" + UUID.randomUUID() + ".tmp");
    }

    String arguments(String input) throws Exception {
        return new JSONObject().put("input", input).put("source", source == null ? "" : source.toString())
                .put("destination", destination.toString()).toString();
    }

    String commit(AppStore.Release release) throws Exception {
        if (!Files.isRegularFile(destination, LinkOption.NOFOLLOW_LINKS)) throw new IOException("missing output");
        try (InputStream in = Files.newInputStream(destination)) {
            return release.importFile(in, "bin");
        }
    }

    @Override public void close() throws IOException {
        Files.deleteIfExists(destination);
    }

    static void export(AppStore.Release release, String key, OutputStream out) throws IOException {
        Path path = source(release, key);
        if (path == null || out == null) throw new IOException("document unavailable");
        try (InputStream in = Files.newInputStream(path)) {
            byte[] block = new byte[65536];
            for (int n; (n = in.read(block)) != -1;) {
                if (!release.usable()) throw new IOException("inactive");
                out.write(block, 0, n);
            }
        }
    }
}
