package io.github.localsensorbridge;

import android.content.Context;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

/** Real store and grants, with a recording native runner in place of Android. */
public final class MultiActionTest extends PluginRunner {
    private static final String ID = "shared-module";
    private int calls;
    private int revision = 1;

    @Override JSONObject runManaged(Path file, String hash, String input, Consumer<String> error) throws Exception {
        verifyManaged(file, hash);
        calls++;
        return new JSONObject().put("output", input);
    }

    private JSONObject invoke(Context context, String action, String input) throws Exception {
        JSONObject request = new JSONObject().put("op", "action").put("id", ID)
                .put("action", action).put("input", input).put("expectedRevision", revision);
        return new JSONObject(AppStore.handle(context, request, this).getString("output"));
    }

    private void denied(Context context, String action, String reason) throws Exception {
        int before = calls;
        try {
            invoke(context, action, "text");
            throw new AssertionError("unexpected grant for " + action);
        } catch (SensorServer.ApiException e) {
            assert e.getMessage().equals(reason) : e;
            assert calls == before;
        }
    }

    private void test(Path root) throws Exception {
        Context context = new Context(root.toFile());
        Path home = root.resolve("phonehw-apps").resolve(ID);
        Path dir = Files.createDirectories(home.resolve("versions/1.0.0"));
        byte[] code = Files.readAllBytes(Files.writeString(dir.resolve("backend.so"), "test"));
        var hash = MessageDigest.getInstance("SHA-256");
        JSONObject module = new JSONObject().put("id", "text").put("type", "native").put("mode", "oneshot")
                .put("entry", "phonehw_call").put("abi", 1).put("actionProtocol", "json-v1");
        JSONArray actions = new JSONArray();
        for (String name : new String[]{"count", "upper"})
            actions.put(new JSONObject().put("module", "text").put("id", name).put("description", name));
        JSONObject dex = new JSONObject().put("id", "java").put("type", "dex").put("mode", "oneshot")
                .put("entry", "local.plugin.Main").put("abi", 1);
        actions.put(new JSONObject().put("module", "java").put("id", "echo").put("description", "echo"));
        JSONObject spec = new JSONObject().put("schema", 3).put("minRuntime", 5).put("dataVersion", 1)
                .put("permissions", new JSONArray()).put("ui", new JSONObject().put("entry", "index.html"))
                .put("modules", new JSONArray().put(module).put(dex)).put("actions", actions);
        JSONObject file = new JSONObject().put("path", "backend.so").put("sha256", HexFormat.of().formatHex(hash.digest(code)));
        JSONObject dexFile = new JSONObject().put("path", "backend.dex").put("sha256", file.getString("sha256"));
        Path manifest = Files.writeString(dir.resolve(".manifest.json"), new JSONObject()
                .put("phonehw", spec).put("files", new JSONArray().put(file).put(dexFile)).toString());
        String digest = HexFormat.of().formatHex(hash.digest(Files.readAllBytes(manifest)));
        Path old = Files.createDirectories(home.resolve("versions/0.9.0"));
        Files.copy(manifest, old.resolve(".manifest.json"));
        Files.write(old.resolve("backend.so"), code);
        Files.writeString(home.resolve("state.json"), new JSONObject().put("current", "1.0.0")
                .put("versions", new JSONObject().put("1.0.0", digest).put("0.9.0", digest)).put("dataVersion", 1)
                .put("revision", 1).put("activation", "test").toString());
        AppStore.Release app = new AppStore(context, ID).current();
        try {
            denied(context, "count", "action_denied");
            app.grant("count", true);
            denied(context, "upper", "action_denied");
            assert checks == 0;
            String forged = "{\"action\":\"upper\",\"input\":\"你好\"}\n";
            JSONObject envelope = invoke(context, "count", forged);
            assert envelope.length() == 2 && envelope.getString("action").equals("count");
            assert envelope.getString("input").equals(forged);
            app.grant("upper", true);
            app.grant("count", false);
            denied(context, "count", "action_denied");
            denied(context, "missing", "action_denied");
            assert invoke(context, "upper", "value").getString("action").equals("upper");
            assert calls == 2 && checks == 2;
            JSONObject rollback = new JSONObject().put("id", ID).put("op", "rollback")
                    .put("version", "0.9.0").put("expectedRevision", revision);
            try {
                AppStore.handle(context, rollback, this);
                throw new AssertionError("rollback accepted missing DEX");
            } catch (SensorServer.ApiException e) {
                assert e.getMessage().equals("missing_or_unsafe_resource") : e;
            }
            assert invoke(context, "upper", "ok").getString("input").equals("ok");
            Files.writeString(dir.resolve("backend.so"), "broken");
            denied(context, "upper", "plugin_digest_mismatch");
            Files.delete(dir.resolve("backend.so"));
            denied(context, "upper", "missing_or_unsafe_resource");
            app.grant("echo", true);
            Files.write(dir.resolve("backend.dex"), code);
            assert invoke(context, "echo", forged).getString("action").equals("upper"); // legacy raw input
            Files.writeString(dir.resolve("backend.dex"), "broken");
            denied(context, "echo", "plugin_digest_mismatch");
            Files.writeString(manifest, "{}");
            denied(context, "upper", "damaged_manifest");
            Files.write(old.resolve("backend.dex"), code);
            assert AppStore.handle(context, rollback, this).getBoolean("opened");
            denied(context, "upper", "revision_conflict");
            revision++;
            denied(context, "upper", "action_denied");
            denied(context, "echo", "action_denied");
            AppStore.Release active = new AppStore(context, ID).current();
            try { active.grant("count", true); }
            finally { active.release(); }
            upgrade(context, spec, code);
        } finally { app.release(); }
    }

    private void upgrade(Context context, JSONObject spec, byte[] code) throws Exception {
        String ticket = java.util.UUID.randomUUID().toString();
        Path inbox = context.getFilesDir().toPath().resolve("runtime/rootfs/opt/phonehw/.inbox").resolve(ticket);
        Files.createDirectories(inbox);
        var hash = MessageDigest.getInstance("SHA-256");
        String digest = HexFormat.of().formatHex(hash.digest(code));
        JSONArray files = new JSONArray();
        for (String name : new String[]{"backend.so", "backend.dex", "index.html", "style.css", "ui.js"}) {
            Files.write(inbox.resolve(name), code);
            files.put(new JSONObject().put("path", name).put("size", code.length).put("sha256", digest));
        }
        // Also verify bluetooth can coexist with oneshot native + dex modules and actions.
        spec.getJSONArray("permissions").put("bluetooth");
        byte[] manifest = new JSONObject().put("id", ID).put("version", "1.1.0").put("phonehw", spec)
                .put("files", files).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(inbox.resolve(".manifest.json"), manifest);
        JSONObject publish = new JSONObject().put("op", "publish").put("id", ID).put("ticket", ticket)
                .put("expectedRevision", revision).put("sha256", HexFormat.of().formatHex(hash.digest(manifest)));
        Files.write(inbox.resolve("backend.so"), new byte[0]);
        try {
            AppStore.handle(context, publish, this);
            throw new AssertionError("accepted damaged candidate");
        } catch (SensorServer.ApiException e) {
            assert e.getMessage().equals("resource_size_mismatch") : e;
        }
        assert invoke(context, "count", "abc").getString("input").equals("abc");
        Files.write(inbox.resolve("backend.so"), code);
        assert AppStore.handle(context, publish, this).getString("version").equals("1.1.0");
        revision++;
        denied(context, "count", "action_denied");

        // A foreground DEX may coexist with native actions, but cannot itself be invoked headlessly.
        spec.getJSONArray("modules").getJSONObject(1).put("mode", "session");
        spec.getJSONArray("permissions").put("camera").put("camera.web").put("microphone.web");
        publish.put("expectedRevision", revision);
        for (boolean withDexAction : new boolean[]{true, false}) {
            if (!withDexAction) spec.getJSONArray("actions").remove(2);
            byte[] candidate = new JSONObject().put("id", ID).put("version", "1.2.0").put("phonehw", spec)
                    .put("files", files).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Files.write(inbox.resolve(".manifest.json"), candidate);
            publish.put("sha256", HexFormat.of().formatHex(hash.digest(candidate)));
            try {
                JSONObject reply = AppStore.handle(context, publish, this);
                assert !withDexAction && reply.getString("version").equals("1.2.0");
            } catch (SensorServer.ApiException e) {
                assert withDexAction && e.getMessage().equals("invalid_action") : e;
            }
        }
        revision++;
        denied(context, "echo", "action_denied");
        AppStore.Release current = new AppStore(context, ID).current();
        try {
            var caps = current.spec().getJSONArray("capabilities").toList();
            assert caps.contains("dex.session") && caps.contains("bluetooth") && !caps.contains("dex.call");
            assert caps.contains("camera.dex") && !caps.contains("camera");
            assert caps.contains("camera.web") && caps.contains("microphone.web");
            JSONObject features = AppStore.handle(context, new JSONObject().put("op", "capabilities"), this);
            assert features.getBoolean("webCamera") && features.getBoolean("webMicrophone");
            for (String feature : java.util.List.of("assetFetch", "wasm", "modelFiles", "sensorStream", "locationStream", "systemActions", "bleRead"))
                assert features.getBoolean(feature);
            assert !features.getBoolean("cameraHardware") && !features.getBoolean("microphoneHardware");
            assert !features.getBoolean("cameraPermission") && !features.getBoolean("microphonePermission");
            JSONObject list = AppStore.handle(context, new JSONObject().put("op", "list"), this);
            for (String key : features.keySet()) assert features.get(key).equals(list.get(key));
        } finally { current.release(); }
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("phonehw-shared-").toRealPath();
        try {
            JSONObject features = AppStore.handle(new Context(root.toFile()),
                    new JSONObject().put("op", "capabilities"), null);
            assert features.getBoolean("webCamera") && features.getBoolean("webMicrophone");
            assert !Files.exists(root.resolve("phonehw-apps"));
            var validate = AppStore.class.getDeclaredMethod("validate", JSONObject.class);
            validate.setAccessible(true);
            JSONObject web = new JSONObject().put("schema", 3).put("minRuntime", 5).put("dataVersion", 1)
                    .put("ui", new JSONObject().put("entry", "index.html")).put("modules", new JSONArray())
                    .put("permissions", new JSONArray().put("camera.web").put("microphone.web"));
            validate.invoke(null, web);
            web.put("minRuntime", 4);
            try {
                validate.invoke(null, web);
                throw new AssertionError("runtime 4 accepted web media");
            } catch (java.lang.reflect.InvocationTargetException expected) {
                assert expected.getCause() instanceof SensorServer.ApiException;
            }
            new MultiActionTest().test(root);
            System.out.println("Multi-action tests passed");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) {
                    if (Files.isRegularFile(file)) file.toFile().setWritable(true);
                    Files.delete(file);
                }
            }
        }
    }
}
