package io.github.localsensorbridge;

import android.content.Context;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import org.json.JSONObject;

/** Compile with AppStoreTest's stubs. No Android provider or hardware required. */
public final class PageFilesTest {
    private static AppStore.Release seed(Path root, String id) throws Exception {
        Path home = Files.createDirectories(root.resolve("phonehw-apps").resolve(id));
        Path dir = Files.createDirectories(home.resolve("versions/1.0.0"));
        byte[] manifest = "{\"phonehw\":{\"dataVersion\":1},\"files\":[]}".getBytes();
        Files.write(dir.resolve(".manifest.json"), manifest);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(manifest));
        Files.writeString(home.resolve("state.json"), new JSONObject().put("dataVersion", 1)
                .put("versions", new JSONObject().put("1.0.0", digest)).put("current", "1.0.0").put("revision", 1).toString());
        return new AppStore(new Context(root.toFile()), id).current();
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("page-files-");
        try {
            AppStore.Release app = seed(root, "file-test"), other = seed(root, "another");
            assert PageFiles.saveAs("application/octet-stream", "文档 1.bin");
            for (String name : List.of("", "..", "/test", "a\\b", "test\n.txt", "../a"))
                assert !PageFiles.saveAs("application/pdf", name);
            assert !PageFiles.saveAs("*/*", "result.dat");
            for (String path : List.of("files/../state.json", "assets/x", "backend.dex", "files/.pick-a.tmp", "file:///x"))
                assert !PageFiles.reference(path);
            byte[] data = new byte[160000];
            new Random(7).nextBytes(data);
            String input = app.importFile(new ByteArrayInputStream(data), "bin");
            assert PageFiles.reference(input);
            assert PageFiles.source(other, input) == null;
            Path temp;
            String result;
            try (PageFiles job = new PageFiles(root, app, input)) {
                temp = job.destination;
                JSONObject argsForDex = new JSONObject(job.arguments("text"));
                assert argsForDex.getString("input").equals("text");
                assert Arrays.equals(Files.readAllBytes(Path.of(argsForDex.getString("source"))), data);
                data[0]++;
                Files.write(Path.of(argsForDex.getString("destination")), data);
                result = job.commit(app);
            }
            assert !Files.exists(temp) && !input.equals(result);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            PageFiles.export(app, result, out);
            assert Arrays.equals(out.toByteArray(), data);
            try (PageFiles job = new PageFiles(root, app, "")) {
                assert new JSONObject(job.arguments("")).getString("source").isEmpty();
                temp = job.destination;
                Files.write(temp, data);
                app.preparePage(() -> {});
                app.release();
                try {
                    job.commit(app);
                    throw new AssertionError("retired page committed a file");
                } catch (SensorServer.ApiException expected) {
                    assert expected.getMessage().equals("inactive");
                }
                assert PageFiles.source(app, result) == null;
            }
            assert !Files.exists(temp);
            other.release();
            System.out.println("Page files tests passed");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
