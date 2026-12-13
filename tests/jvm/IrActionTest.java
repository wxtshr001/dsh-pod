package io.github.localsensorbridge;

import android.content.Context;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Map;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

// Real package, store and encoder. Only the Android emitter and child-process launcher are replaced.
public final class IrActionTest extends PluginRunner {
    private final Context context;
    private final AppStore store;
    private final String id;
    private final String encoder;
    private boolean revokeDuringEncoding;

    private static String digest(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    private IrActionTest(Path root, String encoder) throws Exception {
        this.encoder = encoder;
        context = new Context(root.toFile());
        Path project = Path.of("dsh-go/ac-remote");
        JSONObject pkg = new JSONObject(Files.readString(project.resolve("package.json")));
        id = pkg.getString("name");
        String version = pkg.getString("version");
        store = new AppStore(context, id);
        Path home = root.resolve("phonehw-apps").resolve(id);
        Path dir = home.resolve("versions").resolve(version);
        Files.createDirectories(dir.resolve("assets"));
        Files.copy(project.resolve(AgentContract.ASSET), dir.resolve(AgentContract.ASSET));
        Files.writeString(dir.resolve("backend.so"), "fixture");
        JSONArray files = new JSONArray();
        for (String path : new String[]{"backend.so", AgentContract.ASSET})
            files.put(new JSONObject().put("path", path).put("sha256", digest(dir.resolve(path))));
        Path file = Files.writeString(dir.resolve(".manifest.json"), new JSONObject().put("phonehw",
                pkg.getJSONObject("phonehw")).put("files", files).toString());
        Files.writeString(home.resolve("state.json"), new JSONObject().put("current", version)
                .put("versions", new JSONObject().put(version, digest(file))).put("dataVersion", 1)
                .put("activation", "test").put("revision", 3).toString());
    }

    @Override JSONObject runManaged(Path file, String hash, String input, Consumer<String> error) {
        try {
            Process child = new ProcessBuilder(encoder).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (var stream = child.getOutputStream()) { stream.write(input.getBytes(StandardCharsets.UTF_8)); }
            String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (child.waitFor() != 0) throw new IllegalArgumentException("invalid_input");
            if (revokeDuringEncoding) store.revokeAll(3);
            return new JSONObject().put("output", output);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private JSONObject call(JSONObject req) throws Exception {
        String op = req.getString("op");
        if (op.equals("fixtureConcurrent")) {
            String body = req.getJSONObject("request").toString();
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                java.util.concurrent.Callable<JSONObject> send = () ->
                        AppStore.handle(context, new JSONObject(body), this);
                var first = pool.submit(send);
                var second = pool.submit(send);
                assert first.get().getString("output").equals(second.get().getString("output"));
                return new JSONObject().put("count", PeripheralFeatures.sends);
            } finally { pool.shutdownNow(); }
        }
        if (op.equals("fixtureGrant")) {
            AppStore.Release app = store.current();
            try { app.grant("set-temp", true); }
            finally { app.release(); }
            revokeDuringEncoding = req.optBoolean("revokeDuringEncoding");
            return new JSONObject();
        }
        if (op.equals("fixtureFail")) {
            PeripheralFeatures.fail = true;
            return new JSONObject();
        }
        if (op.equals("fixtureCount")) return new JSONObject().put("count", PeripheralFeatures.sends);
        if (op.equals("fixturePage")) {
            AppStore.Release app = store.current();
            try {
                String encoded = runManaged(null, null, req.getString("input"), null).getString("output");
                return app.transmit(new PeripheralFeatures(context), encoded, req.optLong("expectedStateVersion", -1L));
            } finally { app.release(); }
        }
        if (op.equals("open") || op.equals("handoff")) throw new AssertionError("unexpected page launch");
        return AppStore.handle(context, req, this);
    }

    private void ownership() throws Exception {
        AppStore.Release desktop = store.current(), routed = store.current();
        boolean[] closed = {false};
        desktop.preparePage(() -> closed[0] = true);
        desktop.activate();
        AppStore.Release aborted = store.current();
        aborted.preparePage(() -> {});
        aborted.release();
        assert desktop.usable() && !closed[0];
        routed.preparePage(() -> {});
        assert desktop.write("reading", "old");
        assert !routed.write("reading", "premature");
        routed.activate();
        assert closed[0] && desktop.retired() && !desktop.write("reading", "stale");
        desktop.release();
        assert routed.write("reading", "new");
        routed.release();
        assert !routed.write("reading", "late");
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("phonehw-ir-");
        try {
            IrActionTest fixture = new IrActionTest(root, args[0]);
            fixture.ownership();
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            var out = new java.io.PrintWriter(System.out, true, StandardCharsets.UTF_8);
            for (String line; (line = in.readLine()) != null;) {
                try { out.println(fixture.call(new JSONObject(line))); }
                catch (SensorServer.ApiException denied) { out.println(new JSONObject().put("error", denied.getMessage())); }
            }
        } finally {
            try (var files = Files.walk(root)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
    }
}

class PeripheralFeatures {
    static int sends;
    static boolean fail;
    PeripheralFeatures(Context context) {}
    JSONObject transmitIr(Map<String,String> query, byte[] body) throws SensorServer.ApiException {
        if (fail) throw new SensorServer.ApiException(503, "ir_unavailable");
        JSONObject encoded = new JSONObject(new String(body, StandardCharsets.UTF_8));
        assert encoded.getJSONArray("pattern").length() > 0;
        assert "38000".equals(query.get("frequency"));
        sends++;
        return new JSONObject().put("frequency_hz", 38000);
    }
}
