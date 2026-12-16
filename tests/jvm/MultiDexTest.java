package io.github.localsensorbridge;

import android.content.Context;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Comparator;
import java.util.HexFormat;
import org.json.JSONArray;
import org.json.JSONObject;

/** Host routing and revision checks with the same runner stub used by MultiActionTest. */
public final class MultiDexTest {
    private static String digest(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    private static String version(Path home, String version, boolean named) throws Exception {
        Path dir = Files.createDirectories(home.resolve("versions").resolve(version));
        JSONArray modules = new JSONArray(), files = new JSONArray(), actions = new JSONArray();
        for (String id : named ? new String[]{"a", "b"} : new String[]{"a"}) {
            modules.put(new JSONObject().put("id", id).put("type", "dex").put("mode", "oneshot")
                    .put("entry", "local.plugin.Main").put("abi", 1));
            actions.put(new JSONObject().put("id", id).put("module", id).put("description", id));
            String name = named ? "modules/" + id + "/backend.dex" : "backend.dex";
            Path path = dir.resolve(name);
            Files.createDirectories(path.getParent());
            Files.writeString(path, id + ":" + version);
            files.put(new JSONObject().put("path", name).put("sha256", digest(path)));
        }
        JSONObject spec = new JSONObject().put("schema", 3).put("minRuntime", named ? 6 : 5)
                .put("dataVersion", 1).put("permissions", new JSONArray())
                .put("ui", new JSONObject().put("entry", "index.html")).put("modules", modules).put("actions", actions);
        return digest(Files.writeString(dir.resolve(".manifest.json"),
                new JSONObject().put("phonehw", spec).put("files", files).toString()));
    }

    private static JSONObject invoke(Context context, String action, int revision) throws Exception {
        return AppStore.handle(context, new JSONObject().put("op","action").put("id","two-dex")
                .put("action",action).put("input","payload").put("expectedRevision",revision), new PluginRunner());
    }

    public static void main(String[] args) throws Exception {
        Path root = Files.createTempDirectory("phonehw-multi-dex-");
        try {
            Context context = new Context(root.toFile());
            Path home = Files.createDirectories(root.resolve("phonehw-apps/two-dex"));
            String old = version(home, "1.0.0", false), active = version(home, "1.1.0", true);
            Files.writeString(home.resolve("state.json"), new JSONObject().put("current", "1.1.0")
                    .put("versions", new JSONObject().put("1.0.0", old).put("1.1.0", active)).put("dataVersion", 1)
                    .put("revision", 1).put("activation", "test").toString());
            AppStore store = new AppStore(context, "two-dex");
            AppStore.Release release = store.current();
            try {
                assert release.resource("modules/a/backend.dex") == null;
                release.grant("a", true);
                release.grant("b", true);
                for (String id : new String[]{"b", "a", "b"}) {
                    JSONObject result = invoke(context, id, 1);
                    assert result.getString("marker").equals(id + ":1.1.0");
                    assert result.getBoolean("parallel");
                }
                Files.writeString(home.resolve("versions/1.1.0/modules/b/backend.dex"), "tampered");
                try {
                    invoke(context, "b", 1);
                    throw new AssertionError("wrong DEX accepted");
                } catch (SensorServer.ApiException e) { assert e.getMessage().equals("plugin_digest_mismatch") : e; }
                assert invoke(context, "a", 1).getString("marker").equals("a:1.1.0");
            } finally { release.release(); }

            JSONObject result = AppStore.handle(context, new JSONObject().put("op", "rollback").put("id", "two-dex")
                    .put("version","1.0.0").put("expectedRevision",1), new PluginRunner());
            assert result.getBoolean("opened");
            try {
                invoke(context,"a",1);
                throw new AssertionError("stale revision accepted");
            } catch (SensorServer.ApiException e) { assert e.getMessage().equals("revision_conflict") : e; }
            release = store.current();
            try {
                release.grant("a", true);
                result = invoke(context,"a",2);
                assert result.getString("marker").equals("a:1.0.0") && !result.getBoolean("parallel");
            } finally { release.release(); }
            System.out.println("Named DEX routes, digest checks and legacy rollback passed");
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        }
    }
}
