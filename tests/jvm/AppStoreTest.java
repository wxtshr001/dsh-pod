package io.github.localsensorbridge;

import android.content.Context;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

// javac -cp <org.json.jar> -d <out> tests/jvm/android/content/Context.java tests/jvm/{AppStoreTest,IrActionTest}.java
//     app/src/main/java/io/github/localsensorbridge/{AgentContract,AppStore}.java
// java -ea -cp <out>:<org.json.jar> io.github.localsensorbridge.AppStoreTest
public final class AppStoreTest {
    private static final String ID = "fixture";
    private static final String VERSION = "1.0.0";
    private final Context context;
    private final Path home;

    private AppStoreTest(Path root) {
        context = new Context(root.toFile());
        home = root.resolve("phonehw-apps").resolve(ID);
    }

    private void seed(int revision) throws Exception {
        Path dir = Files.createDirectories(home.resolve("versions").resolve(VERSION));
        JSONObject meta = new JSONObject().put("schema", 3).put("minRuntime", 5).put("dataVersion", 1)
                .put("ui", new JSONObject().put("entry", "index.html"))
                .put("permissions", new JSONArray()).put("modules", new JSONArray());
        JSONObject manifest = new JSONObject().put("phonehw", meta).put("files", new JSONArray());
        Path file = Files.writeString(dir.resolve(".manifest.json"), manifest.toString());
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        JSONObject state = new JSONObject().put("versions", new JSONObject().put(VERSION, digest))
                .put("current", VERSION).put("revision", revision).put("dataVersion", 1);
        Files.writeString(home.resolve("state.json"), state.toString());
        Files.writeString(Files.createDirectories(home.resolve("data")).resolve("progress"), "saved");
        Files.writeString(home.resolve("grants.json"), "{}");
    }

    private JSONObject call(String op, JSONObject req) throws Exception {
        return AppStore.handle(context, req.put("id", ID).put("op", op), null);
    }

    private void denied(String op, JSONObject req, String error) throws Exception {
        try {
            call(op, req);
            throw new AssertionError("accepted " + req);
        } catch (SensorServer.ApiException failure) {
            assert failure.getMessage().equals(error) : failure;
        }
    }

    private void importBeforeInstall() throws Exception {
        String ticket = java.util.UUID.randomUUID().toString();
        Path dir = Files.createDirectories(context.getFilesDir().toPath().resolve("runtime/rootfs/opt/phonehw/.inbox").resolve(ticket));
        var sha = MessageDigest.getInstance("SHA-256");
        byte[] bytes = Files.readAllBytes(Files.writeString(dir.resolve("book.json"), "book"));
        JSONObject file = new JSONObject().put("path", "book.json").put("size", bytes.length)
                .put("sha256", HexFormat.of().formatHex(sha.digest(bytes)));
        JSONObject spec = new JSONObject().put("schema", 3).put("minRuntime", 5).put("dataVersion", 1)
                .put("ui", new JSONObject().put("entry", "index.html"))
                .put("permissions", new JSONArray()).put("modules", new JSONArray());
        Path manifest = Files.writeString(dir.resolve(".manifest.json"), new JSONObject().put("id", ID)
                .put("version", VERSION).put("phonehw", spec).put("files", new JSONArray().put(file)).toString());
        String digest = HexFormat.of().formatHex(sha.digest(Files.readAllBytes(manifest)));
        JSONObject imported = call("import", new JSONObject().put("ticket", ticket).put("sha256", digest));
        // Windows prevents deletion of read-only files even when their parent is writable.
        if (java.io.File.separatorChar == '\\') {
            for (String name : java.util.List.of("book.json", ".manifest.json"))
                if (!home.resolve("imports").resolve(digest).resolve(name).toFile().setWritable(true))
                    throw new IOException("cannot clean test resource");
        }
        assert call("list", new JSONObject()).getJSONArray("retained").length() == 1;
        assert call("clearData", new JSONObject().put("expectedRevision", imported.getLong("revision"))
                .put("confirm", ID)).getBoolean("cleared");
        assert !Files.exists(home.resolve("imports"));
    }

    private void modelImports() throws Exception {
        seed(1);
        String ticket = java.util.UUID.randomUUID().toString();
        Path dir = Files.createDirectories(context.getFilesDir().toPath()
                .resolve("runtime/rootfs/opt/phonehw/.inbox").resolve(ticket));
        byte[] bytes = "model bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(dir.resolve("weights.onnx"), bytes);
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        JSONObject file = new JSONObject().put("path", "weights.onnx").put("size", bytes.length)
                .put("sha256", HexFormat.of().formatHex(sha.digest(bytes)));
        JSONObject spec = new JSONObject().put("schema", 3).put("minRuntime", 5).put("dataVersion", 1)
                .put("ui", new JSONObject().put("entry", "index.html"))
                .put("permissions", new JSONArray().put("model.files")).put("modules", new JSONArray());
        JSONObject manifest = new JSONObject().put("id", ID).put("version", VERSION).put("model", true)
                .put("phonehw", spec).put("files", new JSONArray().put(file));
        Path manifestPath = Files.writeString(dir.resolve(".manifest.json"), manifest.toString());
        String digest = HexFormat.of().formatHex(sha.digest(Files.readAllBytes(manifestPath)));
        JSONObject request = new JSONObject().put("ticket", ticket).put("sha256", digest);
        denied("import", request, "invalid_model_import");
        denied("import", new JSONObject(request.toString()).put("model", true), "invalid_import_name");
        JSONObject imported = call("import", request.put("model", true).put("name", "speech"));
        assert imported.getBoolean("model") && imported.getString("name").equals("speech");
        AppStore.Release release = new AppStore(context, ID).current();
        try {
            assert Files.readString(release.modelResource("models/speech/weights.onnx")).equals("model bytes");
            assert release.modelResource("models/speech/other.onnx") == null;
            assert release.modelResource("models/other/weights.onnx") == null;
            assert release.resource("imports/speech/weights.onnx") == null;
            assert release.resource("models/speech/weights.onnx") == null;
            assert call("gc", new JSONObject()).getJSONArray("imports").length() == 0;
        } finally { release.release(); }
        JSONObject removed = call("uninstall", new JSONObject().put("expectedRevision", imported.getLong("revision"))
                .put("version", VERSION).put("confirm", ID));
        assert call("status", new JSONObject()).getJSONObject("modelLibraries").getString("speech").equals(digest);
        // Windows requires writable files for cleanup.
        if (java.io.File.separatorChar == '\\') {
            Path stored = home.resolve("imports").resolve(digest);
            assert stored.resolve("weights.onnx").toFile().setWritable(true);
            assert stored.resolve(".manifest.json").toFile().setWritable(true);
        }
        assert call("clearData", new JSONObject().put("expectedRevision", removed.getLong("revision"))
                .put("confirm", ID)).getBoolean("cleared");
    }

    private void test() throws Exception {
        seed(1);
        assert !call("status", new JSONObject()).getBoolean("archived");
        assert call("status", new JSONObject()).getBoolean("retainsDataOnUninstall");
        assert call("status", new JSONObject()).optBoolean("supportsClearDataOnUninstall");
        AppStore store = new AppStore(context, ID);
        Path manifest = home.resolve("versions").resolve(VERSION).resolve(".manifest.json");
        String original = Files.readString(manifest);
        Files.writeString(manifest, "broken");
        assert store.recovery().getJSONObject("versions").has(VERSION);
        try {
            store.revokeAll(0);
            throw new AssertionError("stale grant change");
        } catch (SensorServer.ApiException stale) {
            assert stale.getMessage().equals("revision_conflict");
        }
        assert Files.exists(home.resolve("grants.json"));
        store.revokeAll(1);
        assert !Files.exists(home.resolve("grants.json"));
        Files.writeString(manifest, original);
        JSONObject archive = new JSONObject().put("archived", true);
        denied("archive", archive, "invalid_reference");
        archive.put("expectedRevision", 1);
        JSONObject archived = call("archive", archive);
        assert archived.getString("id").equals(ID) && archived.getLong("revision") == 2;
        assert call("list", new JSONObject()).getJSONArray("apps").getJSONObject(0).getBoolean("archived");
        assert call("open", new JSONObject().put("expectedRevision", 2)).getBoolean("opened");
        denied("rollback", new JSONObject().put("version", VERSION).put("expectedRevision", 1), "revision_conflict");
        denied("archive", archive, "revision_conflict");
        archive.put("expectedRevision", 2);
        assert call("archive", archive).getLong("revision") == 2;
        assert !call("archive", archive.put("archived", false)).getBoolean("archived");
        JSONObject remove = new JSONObject().put("expectedRevision", 3).put("version", "2.0.0");
        denied("uninstall", remove, "invalid_confirmation");
        denied("uninstall", remove.put("confirm", ID), "revision_conflict");
        remove.put("version", VERSION);
        AppStore.Release active = new AppStore(context, ID).current();
        assert call("status", new JSONObject()).getBoolean("busy");
        denied("uninstall", remove, "app_busy");
        assert active.read("progress").equals("saved");
        active.release();
        assert !call("status", new JSONObject()).getBoolean("busy");
        denied("clearData", remove, "no_retained_data");
        JSONObject installed = new JSONObject(Files.readString(home.resolve("state.json")));
        installed.put("library", "abc").put("libraries", new JSONObject().put("first", "abc"));
        Files.writeString(home.resolve("state.json"), installed.toString());
        Files.writeString(Files.createDirectories(home.resolve("imports/abc")).resolve("book.json"), "book");
        Files.writeString(Files.createDirectories(home.resolve("documents")).resolve("file.txt"), "file");
        Files.writeString(home.resolve("grants.json"), "{}");
        JSONObject response = call("uninstall", remove);
        assert response.getString("id").equals(ID);
        assert response.getBoolean("uninstalled") && response.getBoolean("retained");
        assert !PhoneApps.shortcutEnabled;
        assert !active.usable();
        try {
            active.importFile(java.io.InputStream.nullInputStream(), "bin");
            throw new AssertionError("late file import accepted");
        } catch (SensorServer.ApiException failure) {
            assert failure.getMessage().equals("inactive");
        }
        JSONObject list = call("list", new JSONObject());
        assert list.getJSONArray("apps").length() == 0;
        assert list.getJSONArray("retained").getJSONObject(0).getLong("revision") == 4;
        JSONObject retained = call("status", new JSONObject());
        assert retained.getBoolean("retained") && !retained.has("current");
        assert retained.getInt("dataVersion") == 1;
        assert retained.getString("library").equals("abc");
        assert retained.getJSONObject("libraries").getString("first").equals("abc");
        assert Files.readString(home.resolve("data/progress")).equals("saved");
        assert Files.readString(home.resolve("imports/abc/book.json")).equals("book");
        assert Files.readString(home.resolve("documents/file.txt")).equals("file");
        assert !Files.exists(home.resolve("versions")) && !Files.exists(home.resolve("grants.json"));
        denied("clearData", remove, "revision_conflict");
        JSONObject clear = new JSONObject().put("expectedRevision", 4);
        denied("clearData", clear, "invalid_confirmation");
        denied("clearData", clear.put("confirm", "other"), "invalid_confirmation");
        clear.put("confirm", ID);

        // Simulate activation of the same version. The previous data is still present.
        JSONObject staged = new JSONObject(Files.readString(home.resolve("state.json")));
        staged.put("versions", installed.getJSONObject("versions"));
        Files.createDirectories(manifest.getParent());
        Files.writeString(manifest, original);
        AppStore.Release reinstall = store.new Release(VERSION, staged, false);
        reinstall.activate();
        assert PhoneApps.shortcutEnabled && reinstall.read("progress").equals("saved");
        assert !call("status", new JSONObject()).has("retained");
        denied("clearData", clear, "revision_conflict");
        denied("uninstall", remove, "revision_conflict");
        assert Files.isRegularFile(home.resolve("data/progress"));
        assert call("uninstall", remove.put("expectedRevision", 5)).getBoolean("retained");
        // A restart during a data-preserving uninstall must preserve the same files.
        JSONObject pending = new JSONObject(Files.readString(home.resolve("state.json")));
        Files.writeString(home.resolve("state.json"), pending.put("uninstallPending", true).toString());
        assert call("status", new JSONObject()).getBoolean("retained");
        assert Files.isRegularFile(home.resolve("data/progress"));
        JSONObject cleared = call("clearData", clear.put("expectedRevision", 6));
        assert cleared.getString("id").equals(ID) && cleared.getBoolean("cleared");
        assert call("list", new JSONObject()).getJSONArray("retained").length() == 0;
        assert call("status", new JSONObject()).getLong("revision") == 7;
        denied("clearData", clear.put("expectedRevision", 7), "no_retained_data");
        try (var contents = Files.list(home)) {
            assert contents.toList().equals(java.util.List.of(home.resolve("state.json")));
        }
        seed(8);

        // Crash after the commit point, before any of the old data was deleted.
        Files.writeString(home.resolve("state.json"), new JSONObject().put("revision", 9)
                .put("versions", new JSONObject()).put("uninstallPending", true).toString());
        JSONObject recovered = call("status", new JSONObject());
        assert !recovered.has("uninstallPending") && !recovered.has("current");
        assert recovered.getLong("revision") == 9 && !Files.exists(home.resolve("data"));

        // Storage metrics, reclaimable GC bytes, and one-step uninstall + clearData.
        seed(10);
        JSONObject st = call("status", new JSONObject());
        assert st.getLong("storageBytes") > 0 && st.getLong("codeBytes") > 0 && st.getLong("dataBytes") > 0;
        assert st.getInt("versionCount") == 1 && st.getLong("reclaimableVersions") == 0;
        // Seed two extra versions: 0.9.0 becomes previous, 0.8.0 becomes reclaimable.
        for (String extra : java.util.List.of("0.8.0", "0.9.0")) {
            Path vdir = Files.createDirectories(home.resolve("versions").resolve(extra));
            Files.writeString(vdir.resolve("ui.js"), "console.log('" + extra + "');");
        }
        JSONObject withOld = new JSONObject(Files.readString(home.resolve("state.json")));
        withOld.put("previous", "0.9.0");
        withOld.getJSONObject("versions").put("0.8.0", "dead").put("0.9.0", "beef");
        Files.writeString(home.resolve("state.json"), withOld.toString());
        JSONObject stMulti = call("status", new JSONObject());
        assert stMulti.getInt("versionCount") == 3;
        assert stMulti.getLong("reclaimableVersions") == 1 && stMulti.getLong("reclaimableBytes") > 0;
        JSONObject gcRes = call("gc", new JSONObject().put("expectedRevision", 10).put("apply", true));
        assert gcRes.getString("id").equals(ID);
        assert gcRes.getJSONArray("versions").length() == 1 && gcRes.getLong("reclaimedBytes") > 0;
        assert call("status", new JSONObject()).getLong("reclaimableVersions") == 0;
        long revAfterGc = gcRes.getLong("revision");
        denied("uninstall", new JSONObject().put("expectedRevision", revAfterGc)
                .put("version", VERSION).put("confirm", ID).put("clearData", "yes"), "invalid_parameters");
        JSONObject wiped = call("uninstall", new JSONObject().put("expectedRevision", revAfterGc)
                .put("version", VERSION).put("confirm", ID).put("clearData", true));
        assert wiped.getBoolean("uninstalled") && !wiped.getBoolean("retained")
                && wiped.getBoolean("cleared") && wiped.getLong("freedBytes") > 0;
        JSONObject listEmpty = call("list", new JSONObject());
        assert listEmpty.getJSONArray("apps").length() == 0 && listEmpty.getJSONArray("retained").length() == 0;
        try (var contents = Files.list(home)) {
            assert contents.toList().equals(java.util.List.of(home.resolve("state.json")));
        }
    }

    private void recoverDamagedVersion() throws Exception {
        seed(10);
        AppStore.Release active = new AppStore(context, ID).current();
        String broken = "2.0.0";
        JSONObject state = new JSONObject(Files.readString(home.resolve("state.json")));
        state.put("current", broken).put("previous", VERSION).put("archived", true);
        state.getJSONObject("versions").put(broken, "invalid");
        Files.writeString(home.resolve("state.json"), state.toString());
        Files.writeString(Files.createDirectories(home.resolve("versions").resolve(broken))
                .resolve(".manifest.json"), "broken");
        JSONObject listed = call("list", new JSONObject()).getJSONArray("apps").getJSONObject(0);
        assert listed.getString("error").equals("damaged_app");
        assert listed.getBoolean("archived");
        assert listed.getBoolean("busy");
        active.release();
        assert listed.getLong("storageBytes") > 0;
        JSONObject metadata = new AppStore(context, ID).recovery();
        assert !metadata.getBoolean("busy");
        assert metadata.getLong("storageBytes") > 0 && metadata.getLong("codeBytes") > 0 && metadata.getLong("dataBytes") > 0;
        JSONObject rollback = new JSONObject().put("version", metadata.getString("previous"))
                .put("expectedRevision", metadata.getLong("revision"));
        assert call("rollback", rollback).getBoolean("opened");
        assert call("status", new JSONObject()).getString("current").equals(VERSION);
        assert Files.readString(home.resolve("data/progress")).equals("saved");
        denied("rollback", rollback, "revision_conflict");
    }

    private void interruptedWipe() throws Exception {
        seed(20);
        Files.writeString(Files.createDirectories(home.resolve("documents")).resolve("test"), "private");
        JSONObject wipe = new JSONObject().put("expectedRevision", 20).put("version", VERSION)
                .put("confirm", ID).put("clearData", true);
        // Interrupt the real transaction immediately after commit, and again after unlinking.
        PageDiagnostics.interrupt = true;
        try {
            call("uninstall", wipe);
            throw new AssertionError("missing commit interruption");
        } catch (InterruptedCleanup expected) { }
        JSONObject pending = new JSONObject(Files.readString(home.resolve("state.json")));
        assert pending.getBoolean("uninstallPending") && !pending.has("retained");
        assert pending.getLong("revision") == 21 && !pending.has("current");
        Files.delete(home.resolve("data/progress"));
        PhoneApps.interrupt = true;
        try {
            call("status", new JSONObject());
            throw new AssertionError("missing shortcut interruption");
        } catch (InterruptedCleanup expected) { }
        assert !Files.exists(home.resolve("documents"));
        assert new JSONObject(Files.readString(home.resolve("state.json"))).getBoolean("uninstallPending");
        JSONObject done = call("status", new JSONObject());
        assert done.getLong("revision") == 21 && !done.has("uninstallPending") && !done.has("retained");
        assert !PhoneApps.shortcutEnabled;
        // A delayed launcher callback must not re-enable an uninstalled tool.
        AppStore store = new AppStore(context, ID);
        PhoneApps.shortcutEnabled = true;
        store.reconcileShortcut();
        assert !PhoneApps.shortcutEnabled;
        seed(22);
        store.reconcileShortcut();
        assert PhoneApps.shortcutEnabled;
        denied("uninstall", wipe, "revision_conflict");
        assert Files.isRegularFile(home.resolve("data/progress"));
    }

    private void storageBoundaries() throws Exception {
        Path imports = home.resolve("imports");
        Files.writeString(imports, "not a directory");
        JSONObject status = call("status", new JSONObject());
        assert status.has("current") && !status.has("reclaimableBytes");
        denied("gc", new JSONObject().put("apply", true), "invalid_app_directory");
        Files.delete(imports);
        Path outside = Files.createDirectories(home.getParent().resolve("other"));
        Path marker = Files.writeString(Files.createDirectories(outside.resolve("f".repeat(64)))
                .resolve("file"), "outside");
        try {
            Files.createSymbolicLink(imports, outside);
        } catch (java.nio.file.FileSystemException | UnsupportedOperationException unavailable) {
            System.out.println("Skipping symlink fixture: " + unavailable.getMessage());
            return;
        }
        try {
            assert !call("status", new JSONObject()).has("reclaimableBytes");
            denied("gc", new JSONObject().put("apply", true), "invalid_app_directory");
            assert Files.readString(marker).equals("outside");
        } finally { Files.delete(imports); }
    }

    private void storageDuringUse() throws Exception {
        Path imports = Files.createDirectories(home.resolve("imports"));
        String first = "a".repeat(64), second = "b".repeat(64), orphan = "c".repeat(64);
        for (String key : java.util.List.of(first, second, orphan))
            Files.writeString(Files.createDirectories(imports.resolve(key)).resolve("book"), "1234");
        Path file = home.resolve("state.json");
        JSONObject state = new JSONObject(Files.readString(file));
        JSONObject named = new JSONObject().put("book", first);
        Files.writeString(file, state.put("libraries", named).toString());
        AppStore.Release active = new AppStore(context, ID).current();
        try {
            // A new import replaces a named snapshot while the existing page still reads it.
            named.put("book", second);
            Files.writeString(file, state.put("revision", 23).toString());
            JSONObject status = call("status", new JSONObject());
            assert status.getLong("reclaimableImports") == 1 && status.getLong("reclaimableBytes") == 4;
            assert status.getLong("dataBytes") == 17;
            denied("gc", new JSONObject().put("apply", true).put("expectedRevision", "23"), "invalid_reference");
            JSONObject preview = call("gc", new JSONObject());
            assert preview.getJSONArray("imports").length() == 1;
            assert preview.getJSONArray("imports").getString(0).equals(orphan);
            assert preview.getLong("reclaimedBytes") == 4;
            JSONObject applied = call("gc", new JSONObject().put("apply", true).put("expectedRevision", 23));
            assert applied.getLong("reclaimedBytes") == 4 && !Files.exists(imports.resolve(orphan));
            assert Files.exists(imports.resolve(first)) && Files.exists(imports.resolve(second));
            active.importFile(new java.io.InputStream() {
                @Override public int read() throws IOException {
                    try {
                        JSONObject reading = call("status", new JSONObject());
                        assert reading.getBoolean("busy") && !reading.has("reclaimableBytes");
                        denied("gc", new JSONObject().put("apply", true), "activation_busy");
                    } catch (Exception e) { throw new IOException(e); }
                    return -1;
                }
            }, "bin");
        } finally { active.release(); }
        JSONObject refreshed = call("status", new JSONObject());
        assert !refreshed.getBoolean("busy") && refreshed.getLong("reclaimableImports") == 1;
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("phonehw-store-");
        try {
            AppStoreTest fixture = new AppStoreTest(root);
            fixture.importBeforeInstall();
            fixture.modelImports();
            fixture.test();
            fixture.recoverDamagedVersion();
            fixture.interruptedWipe();
            fixture.storageBoundaries();
            fixture.storageDuringUse();
            System.out.println("AppStore lifecycle tests passed");
        } finally {
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }
}

// Compile the real store without loading Android or invoking any hardware.
class SensorServer {
    static class ApiException extends Exception {
        ApiException(int status, String message) { super(message); }
    }
}
class InterruptedCleanup extends RuntimeException { }
class PhoneApps {
    static boolean interrupt;
    static boolean shortcutEnabled = true;
    static void syncShortcut(Context context, String id, boolean enabled) {
        if (interrupt) { interrupt = false; throw new InterruptedCleanup(); }
        shortcutEnabled = enabled;
    }
}
class PluginPage {
    static JSONObject launch(Context context, JSONObject spec, PluginRunner runner, AppStore.Release release)
            throws Exception {
        release.activate();
        return new JSONObject().put("opened", true);
    }
}
class PageDiagnostics {
    PageDiagnostics(Path dir, String version, boolean trial) { }
    static void status(Path dir, JSONObject out) { }
    static boolean interrupt;
    static void invalidate(Path dir) {
        if (interrupt) { interrupt = false; throw new InterruptedCleanup(); }
    }
    static void exportScreenshot(Path dir, Path out) throws IOException { throw new AssertionError(); }
    void error(String message) { throw new AssertionError(); }
}
class PluginRunner {
    static int checks;
    static void verifyManaged(Path path, String digest) throws Exception {
        checks++;
        if (!digest.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)))))
            throw new SensorServer.ApiException(400, "plugin_digest_mismatch");
    }
    JSONObject runManaged(Path file, String digest, String input, Consumer<String> error) throws Exception { throw new AssertionError(); }
}
class DexRunner {
    private final String marker;
    private final boolean parallel;
    DexRunner(JSONObject config, byte[] bytes, boolean parallel) throws Exception {
        this.parallel = parallel;
        marker = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        assert config.getString("entry").equals("local.plugin.Main") && config.getInt("abi") == 1;
        if (!config.getString("sha256").equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))))
            throw new SensorServer.ApiException(400, "plugin_digest_mismatch");
    }
    JSONObject invoke(Context context, String input) {
        return new JSONObject().put("output", input).put("marker", marker).put("parallel", parallel);
    }
}
