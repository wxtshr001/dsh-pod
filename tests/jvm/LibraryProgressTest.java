package io.github.localsensorbridge;

import android.content.Context;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

// Compile alongside AppStoreTest.java for its Android and page stubs.
public final class LibraryProgressTest {
    private static final String ID = "library-fixture";
    private final Context context;
    private final AppStore store;

    private LibraryProgressTest(Path root) throws Exception {
        context = new Context(root.toFile());
        store = new AppStore(context, ID);
    }

    private static String hash(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    private JSONObject call(String op, JSONObject request) throws Exception {
        return AppStore.handle(context, request.put("op", op).put("id", ID), null);
    }

    private void install(String version, String book) throws Exception {
        String ticket = UUID.randomUUID().toString();
        Path dir = context.getFilesDir().toPath().resolve("runtime/rootfs/opt/phonehw/.inbox").resolve(ticket);
        Files.createDirectories(dir.resolve("assets"));
        if (book == null) {
            for (String file : new String[]{"index.html", "style.css", "ui.js"}) Files.writeString(dir.resolve(file), file);
            if (!version.equals("1.0.0")) Files.copy(Path.of("dsh-go/reader/assets/agent.json"), dir.resolve(AgentContract.ASSET));
        } else Files.writeString(dir.resolve("book.json"), book);
        JSONArray files = new JSONArray();
        try (var paths = Files.walk(dir)) {
            for (Path path : paths.filter(Files::isRegularFile).toList())
                files.put(new JSONObject().put("path", dir.relativize(path).toString().replace('\\', '/'))
                        .put("size", Files.size(path)).put("sha256", hash(path)));
        }
        JSONObject meta = new JSONObject().put("schema", 3).put("minRuntime", 5).put("dataVersion", 1)
                .put("ui", new JSONObject().put("entry", "index.html"))
                .put("permissions", new JSONArray()).put("modules", new JSONArray());
        Path manifest = Files.writeString(dir.resolve(".manifest.json"), new JSONObject().put("id", ID)
                .put("version", version).put("phonehw", meta).put("files", files).toString());
        call(book == null ? "publish" : "import", new JSONObject().put("ticket", ticket).put("sha256", hash(manifest)));
    }

    private JSONObject progress() throws Exception {
        JSONObject status = call("status", new JSONObject());
        return call("context", new JSONObject().put("version", status.getString("current"))
                .put("expectedRevision", status.getLong("revision"))).getJSONObject("result");
    }

    private void test() throws Exception {
        install("1.0.0", "A");
        install("1.0.0", null);
        AppStore.Release old = store.current();
        String a = "{\"chapter\":3,\"bookmarks\":[1],\"font\":17}";
        String b = "{\"chapter\":1,\"bookmarks\":[0]}";
        assert old.write("reading", a) && old.write("theme", "dark");
        old.release();
        install("2.0.0", null);
        assert progress().getInt("chapter") == 3 && !progress().has("font");
        AppStore.Release stale = store.current();
        install("2.0.0", "B");
        assert progress().length() == 0 : "old book leaked into new Agent context";
        assert !stale.write("reading", a);
        stale.release();
        AppStore.Release second = store.current();
        assert second.read("reading").isEmpty() && second.read("theme").equals("dark");
        assert second.write("reading", b);
        second.release();
        assert progress().getJSONArray("bookmarks").getInt(0) == 0;
        call("rollback", new JSONObject().put("version", "1.0.0"));
        AppStore.Release rollback = store.current();
        assert rollback.read("reading").equals(b);
        rollback.release();
        install("2.0.0", "A");
        call("rollback", new JSONObject().put("version", "2.0.0"));
        assert progress().getInt("chapter") == 3;
        install("3.0.0", "B");
        assert progress().getInt("chapter") == 1 : "package version changed the book identity";
        JSONObject status = call("status", new JSONObject());
        // Windows refuses to unlink read-only files even inside a writable directory.
        if (java.io.File.separatorChar == '\\') {
            try (var files = Files.walk(context.getFilesDir().toPath().resolve("phonehw-apps").resolve(ID).resolve("versions"))) {
                files.filter(Files::isRegularFile).forEach(path -> path.toFile().setWritable(true));
            }
        }
        call("uninstall", new JSONObject().put("confirm", ID).put("version", "2.0.0")
                .put("expectedRevision", status.getLong("revision")));
        install("3.0.0", null);
        assert progress().getInt("chapter") == 1;
        install("3.0.0", "A");
        assert progress().getJSONArray("bookmarks").getInt(0) == 1;
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("phonehw-library-").toRealPath();
        try {
            new LibraryProgressTest(root).test();
            System.out.println("Library progress tests passed");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                    if (Files.isRegularFile(path)) path.toFile().setWritable(true);
                    Files.delete(path);
                }
            }
        }
    }
}
