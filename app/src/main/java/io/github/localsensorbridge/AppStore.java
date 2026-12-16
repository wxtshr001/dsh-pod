package io.github.localsensorbridge;

import android.content.Context;
import java.util.concurrent.ConcurrentHashMap;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import org.json.*;
import io.github.localsensorbridge.SensorServer.ApiException;

/** Private store for the trusted DSH runtime. The sole commit point is state.json. */
final class AppStore {
    private static final int MIB = 1024 * 1024;
    private static final String VERSION = "[0-9]{1,9}\\.[0-9]{1,9}\\.[0-9]{1,9}";
    private static final int CURRENT_RUNTIME = 6;
    // The process owns one PageHost. A trial reserves its version, never the state lock.
    private static final class Gate {
        final Object imports = new Object();
        final Object mutations = new Object();
        volatile Release pageOwner;
        boolean trying;
        int opening;
        long storageEpoch;
        void beginOpening() { opening++; storageEpoch++; }
        final Set<Release> live = new HashSet<>();
        boolean busy() { return opening > 0 || !live.isEmpty(); }
        boolean recovered;
        volatile long generation;
    }
    private static final Map<String, Gate> gates = new ConcurrentHashMap<>();
    private final Gate gate;
    private final Context context;
    private final Path home;
    private final Path inbox;
    private final String id;

    AppStore(Context context, String id) throws Exception {
        require(id.matches("[a-z][a-z0-9.-]{0,63}"), "invalid_app_id");
        this.id = id;
        this.context = context;
        gate = gates.computeIfAbsent(id, key -> new Gate());
        Path root = context.getFilesDir().toPath();
        inbox = root.resolve("runtime/rootfs/opt/phonehw/.inbox");
        home = root.resolve("phonehw-apps").resolve(id);
        require(!Files.isSymbolicLink(home.getParent()) && !Files.isSymbolicLink(home), "invalid_app_directory");
        Files.createDirectories(home);
    }

    private static void require(boolean condition, String reason) throws ApiException {
        if (!condition) throw new ApiException(400, reason);
    }

    private static boolean valid(String key) {
        return key != null && key.length() <= 768 &&
                key.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,95}(/[A-Za-z0-9_-][A-Za-z0-9_.-]{0,95}){0,7}");
    }

    private static String text(Path file) throws IOException {
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }

    private static void atomic(Path file, String value) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), ".write-", ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(temp.toFile())) {
                out.write(value.getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }

    private JSONObject state() throws Exception {
        Path file = home.resolve("state.json");
        return Files.exists(file) ? new JSONObject(text(file)) :
                new JSONObject().put("versions", new JSONObject());
    }

    private static String hex(byte[] bytes) {
        return String.format(Locale.ROOT, "%064x", new java.math.BigInteger(1, bytes));
    }

    // Measure logical file bytes in the same walk used to unlink. Never follow links.
    private static long treeBytes(Path path, boolean delete) throws IOException {
        class Walk extends SimpleFileVisitor<Path> {
            long bytes;
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attr) throws IOException {
                if (attr.isRegularFile()) bytes += attr.size();
                if (delete) Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) throw failure;
                if (delete) Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        }
        Walk walk = new Walk();
        Files.walkFileTree(path, walk);
        return walk.bytes;
    }

    private static long removeTree(Path dir) throws IOException {
        return Files.notExists(dir, LinkOption.NOFOLLOW_LINKS) ? 0 : treeBytes(dir, true);
    }

    // Checking only a child with NOFOLLOW_LINKS does not protect against a linked parent.
    private Path bucket(String name) throws IOException, ApiException {
        Path root = home.resolve(name);
        if (!Files.notExists(root, LinkOption.NOFOLLOW_LINKS))
            require(Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) &&
                    root.toRealPath().equals(home.toRealPath().resolve(name)), "invalid_app_directory");
        return root;
    }

    // Capture references under gate. A scan never holds the gate or takes the import lock.
    private final class Storage {
        final Set<String> versions = new HashSet<>(), imports = new HashSet<>();
        final long epoch = gate.storageEpoch;
        final boolean stable = gate.opening == 0;

        Storage(JSONObject state) throws JSONException {
            versions.add(state.optString("current"));
            versions.add(state.optString("previous"));
            keepImports(state, imports);
            for (Release r : gate.live) {
                versions.add(r.version);
                keepImports(r.snapshot, imports);
            }
        }

        boolean unused(boolean code, Path path) {
            String name = path.getFileName().toString();
            return name.matches(code ? VERSION : "[a-f0-9]{64}") &&
                    !(code ? versions : imports).contains(name) &&
                    Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
        }

        void describe(JSONObject out) throws JSONException {
            if (!stable) return;
            long total = 0, code = 0, data = 0, free = 0, old = 0, unused = 0;
            try (DirectoryStream<Path> roots = Files.newDirectoryStream(home)) {
                for (Path entry : roots) {
                    String name = entry.getFileName().toString();
                    boolean isCode = name.equals("versions");
                    long bytes = 0;
                    if (isCode || name.equals("imports")) {
                        try (DirectoryStream<Path> children = Files.newDirectoryStream(bucket(name))) {
                            for (Path child : children) {
                                long size = treeBytes(child, false);
                                bytes += size;
                                if (unused(isCode, child)) {
                                    if (isCode) old++;
                                    else unused++;
                                    free += size;
                                }
                            }
                        }
                    } else bytes = treeBytes(entry, false);
                    if (isCode) code += bytes;
                    if (name.equals("data") || name.equals("documents") || name.equals("imports")) data += bytes;
                    total += bytes;
                }
            } catch (IOException | DirectoryIteratorException | SecurityException | ApiException unavailable) {
                // Missing estimates must not turn a healthy app into damaged_app or prevent recovery.
                return;
            }
            synchronized (gate) {
                if (epoch != gate.storageEpoch) return;
                out.put("storageBytes", total).put("codeBytes", code).put("dataBytes", data)
                        .put("reclaimableVersions", old).put("reclaimableImports", unused)
                        .put("reclaimableBytes", free);
            }
        }
    }

    // Only manifests and declared files cross the Ubuntu boundary, never arbitrary paths.
    private static Path source(Path base, String key) throws Exception {
        Path path = base.resolve(key);
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                path.toRealPath().equals(path), "missing_or_unsafe_resource");
        return path;
    }

    private static void copy(Path from, Path to, long size, String expected) throws Exception {
        require(Files.size(from) == size, "resource_size_mismatch");
        Files.createDirectories(to.getParent());
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        byte[] block = new byte[65536];
        long total = 0;
        try (InputStream in = Files.newInputStream(from);
             OutputStream out = Files.newOutputStream(to, StandardOpenOption.CREATE_NEW)) {
            require(to.toFile().setReadOnly(), "readonly_failed");
            for (int n; (n = in.read(block)) != -1;) {
                total += n;
                require(total <= size, "resource_size_mismatch");
                hash.update(block, 0, n);
                out.write(block, 0, n);
            }
        }
        require(total == size && hex(hash.digest()).equals(expected), "resource_digest_mismatch");
    }

    private static int number(JSONObject obj, String name) throws Exception {
        Object value = obj.get(name);
        require(value instanceof Integer, "invalid_manifest_number");
        return (Integer)value;
    }

    private static void validate(JSONObject spec) throws Exception {
        int schema = number(spec, "schema"), runtime = number(spec, "minRuntime");
        boolean multi = schema == 3;
        require((multi || schema == 2) && runtime >= (multi ? 4 : 2) && runtime <= (multi ? CURRENT_RUNTIME : 5) &&
                number(spec, "dataVersion") == 1 && spec.getJSONObject("ui").length() == 1 &&
                "index.html".equals(spec.getJSONObject("ui").get("entry")), "unsupported_manifest");
        int keys = multi ? 6 : 7;
        if (multi) {
            for (String field : List.of("title","description","runtime")) {
                if (!spec.has(field)) continue;
                Object value = spec.get(field);
                require(value instanceof String && !value.toString().trim().isEmpty() &&
                        value.toString().length() <= (field.equals("title") ? 80 : 512) &&
                        (!field.equals("runtime") || value.equals("phonehw")), "invalid_metadata");
                keys++;
            }
        }
        if (multi && runtime >= 5 && spec.has("actions")) keys++;
        if (multi && runtime >= 6 && spec.has("shareMimeTypes")) {
            require(ShareMime.valid(spec.optJSONArray("shareMimeTypes")), "invalid_share_mime_types");
            keys++;
        }
        require(spec.length() == keys, "unsupported_manifest");
        JSONArray modules = multi ? spec.getJSONArray("modules") : new JSONArray().put(spec.getJSONObject("backend"));
        Set<String> ids = new HashSet<>(), types = new HashSet<>();
        boolean namedDex = usesNamedDex(spec);
        require(modules.length() <= (namedDex ? 3 : 2), "unsupported_backend");
        int dexCount = 0;
        Set<String> callable = new HashSet<>(), shared = new HashSet<>();
        String encoder = null;
        boolean audio = false, dexSession = false;
        for (int i = 0; i < modules.length(); i++) {
            JSONObject m = modules.getJSONObject(i);
            if (multi) require(m.get("id") instanceof String && m.getString("id").matches("[a-z][a-z0-9-]{0,31}") &&
                    ids.add(m.getString("id")), "invalid_module_id");
            String mode = (multi ? m : spec).getString("mode");
            String type = m.getString("type"), entry = m.getString("entry");
            boolean session = mode.equals("session");
            boolean routed = m.has("actionProtocol");
            if (routed) {
                require(multi && runtime >= 5 && !session && "json-v1".equals(m.opt("actionProtocol")),
                        "unsupported_backend");
                shared.add(m.getString("id"));
            }
            boolean foregroundDex = multi && runtime >= 5 && type.equals("dex") && session;
            require(m.length() == (multi ? 5 : 3) + (routed ? 1 : 0) && number(m,"abi") == 1 &&
                    (types.add(type) || namedDex && type.equals("dex")) &&
                    (!type.equals("dex") || ++dexCount <= 2) && (!foregroundDex || !dexSession) &&
                    (foregroundDex || mode.equals("oneshot") || session && runtime >= 3 && type.equals("native")),
                    "unsupported_backend");
            require(!multi && type.equals("web") && entry.equals("index.html") ||
                    type.equals("native") && entry.equals(session ? "phonehw_session" : "phonehw_call") ||
                    type.equals("dex") && (multi ? entry.equals("local.plugin.Main") :
                            entry.matches("[a-zA-Z_$][a-zA-Z0-9_$]*(\\.[a-zA-Z_$][a-zA-Z0-9_$]*)*")), "unsupported_backend");
            if (multi && !session && !routed) {
                callable.add(m.getString("id"));
                if (type.equals("native")) encoder = m.getString("id");
            }
            audio |= session && type.equals("native");
            dexSession |= foregroundDex;
        }
        if (spec.has("actions")) {
            JSONArray actions = spec.getJSONArray("actions");
            require(multi && runtime >= 5 && actions.length() <= 16, "invalid_action");
            Set<String> names = new HashSet<>();
            for (int i = 0; i < actions.length(); i++) {
                JSONObject a = actions.getJSONObject(i);
                boolean infrared = "native.ir".equals(a.opt("effect"));
                if (infrared) {
                    JSONArray permissions = spec.getJSONArray("permissions");
                    boolean authorized = false;
                    for (int j = 0; j < permissions.length(); j++)
                        authorized |= "ir.transmit".equals(permissions.get(j));
                    require(authorized && encoder != null && encoder.equals(a.opt("module")) &&
                            a.opt("stateKey") instanceof String && a.getString("stateKey").matches("[a-zA-Z0-9_-]{1,64}"),
                            "invalid_action");
                }
                require(a.length() == (infrared ? 5 : 3) && a.get("id") instanceof String &&
                        a.getString("id").matches("[a-z][a-z0-9-]{0,31}") && names.add(a.getString("id")) &&
                        (shared.contains(a.get("module")) || callable.remove(a.get("module"))) &&
                        a.get("description") instanceof String &&
                        !a.getString("description").trim().isEmpty() && a.getString("description").length() <= 120,
                        "invalid_action");
            }
        }
        JSONArray permissions = spec.getJSONArray("permissions");
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < permissions.length(); i++) {
            String permission = permissions.getString(i);
            require(seen.add(permission) && (audio && permission.equals("microphone") ||
                    dexSession && permission.equals("bluetooth") ||
                    multi && (permission.equals("ir.transmit") || runtime >= 5 &&
                            Set.of("camera","camera.web","microphone.web","files.pick","haptic", "wasm", "model.files",
                                    "sensors", "location", "system.actions").contains(permission))), "unsupported_permission");
        }
    }

    private static boolean usesNamedDex(JSONObject spec) {
        return spec.optInt("schema") == 3 && spec.optInt("minRuntime") == 6;
    }

    private static String backendFile(JSONObject config, JSONObject module) throws JSONException {
        if (!"dex".equals(module.getString("type"))) return "backend.so";
        return usesNamedDex(config) ? "modules/" + module.getString("id") + "/backend.dex" : "backend.dex";
    }

    private JSONObject receive(JSONObject req, JSONObject state, boolean library) throws Exception {
        String ticket = req.getString("ticket"), digest = req.getString("sha256");
        require(ticket.matches("[a-f0-9-]{36}") && digest.matches("[a-f0-9]{64}"), "invalid_ticket");
        Path from = inbox.resolve(ticket);
        Path file = source(from, ".manifest.json");
        require(Files.size(file) <= 256 * 1024, "manifest_too_large");
        byte[] raw = Files.readAllBytes(file);
        require(hex(MessageDigest.getInstance("SHA-256").digest(raw)).equals(digest), "manifest_digest_mismatch");
        JSONObject manifest = new JSONObject(new String(raw, StandardCharsets.UTF_8));
        boolean model = req.optBoolean("model", false);
        require((!req.has("model") || req.opt("model") instanceof Boolean) &&
                (!manifest.has("model") || manifest.opt("model") instanceof Boolean) &&
                manifest.optBoolean("model", false) == model && (!model || library), "invalid_model_import");
        String version = manifest.getString("version");
        require(id.equals(manifest.getString("id")) && version.matches(VERSION), "invalid_package");
        JSONObject spec = manifest.getJSONObject("phonehw");
        if (model) {
            JSONArray permissions = spec.getJSONArray("permissions");
            boolean declared = false;
            for (int i = 0; i < permissions.length(); i++) declared |= "model.files".equals(permissions.getString(i));
            require(declared, "invalid_model_import");
        }
        int format = spec.getInt("dataVersion");
        require(state.optInt("dataVersion", format) == format, "incompatible_data_version");
        validate(spec);
        if (!library && state.getJSONObject("versions").has(version)) {
            require(digest.equals(state.getJSONObject("versions").getString(version)), "immutable_version");
            return manifest;
        }
        Path target = library ? bucket("imports").resolve(digest) : bucket("versions").resolve(version);
        require(!Files.isSymbolicLink(target), "invalid_app_directory");
        if (library && Files.isDirectory(target)) return manifest;
        Path temp = Files.createTempDirectory(home, ".staging-");
        try {
            JSONArray files = manifest.getJSONArray("files");
            require(files.length() > 0 && files.length() <= 256 && (!model || files.length() == 1), "invalid_file_count");
            long total = 0;
            Set<String> names = new HashSet<>(), dexPaths = new HashSet<>();
            boolean namedDex = !library && usesNamedDex(spec);
            if (namedDex) {
                JSONArray modules = spec.getJSONArray("modules");
                for (int i = 0; i < modules.length(); i++) {
                    JSONObject module = modules.getJSONObject(i);
                    if ("dex".equals(module.getString("type"))) dexPaths.add(backendFile(spec, module));
                }
            }
            for (int i = 0; i < files.length(); i++) {
                JSONObject asset = files.getJSONObject(i);
                String key = asset.getString("path");
                long size = asset.getLong("size");
                if (model) require(size > 0 && key.matches("[a-zA-Z0-9_-]{1,64}\\.(onnx|tflite|bin|gguf|task|safetensors|weights|model)"),
                        "invalid_model_import");
                long perFile = model ? 512L * MIB : 32L * MIB;
                long maximum = model ? 512L * MIB : 64L * MIB;
                require(valid(key) && names.add(key) && size >= 0 && size <= perFile &&
                        (total += size) <= maximum, "invalid_resource");
                if (!library) {
                    require(key.startsWith("assets/") || key.matches("index\\.html|ui\\.js|style\\.css|backend\\.so") ||
                            (namedDex ? dexPaths.contains(key) : key.equals("backend.dex")), "invalid_release_file");
                    if (key.equals("backend.so")) require(size <= 8L * MIB, "so_too_large");
                    if (key.equals("backend.dex") || dexPaths.contains(key)) require(size <= 96 * 1024, "dex_too_large");
                }
                copy(source(from, key), temp.resolve(key), size, asset.getString("sha256"));
            }
            if (!library) require(names.containsAll(Arrays.asList("index.html","ui.js","style.css")), "missing_ui");
            require(names.containsAll(dexPaths), "missing_backend");
            Files.write(temp.resolve(".manifest.json"), raw);
            require(temp.resolve(".manifest.json").toFile().setReadOnly(), "readonly_failed");
            Files.createDirectories(target.getParent());
            // A previous interrupted trial can leave an unreferenced candidate.
            if (Files.exists(target)) removeTree(target);
            if (!library) atomic(home.resolve(".candidate"), version);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
        } finally { removeTree(temp); }
        return manifest;
    }

    private JSONObject query(JSONObject request, String op) throws Exception {
        require(request.has("expectedRevision") && request.has("version"), "invalid_reference");
        Release current = current(request);
        try {
            AgentContract contract = current.contract();
            require(contract != null, "unsupported_agent");
            JSONObject data;
            JSONObject reply = new JSONObject();
            try {
                if (op.equals("context")) {
                    JSONObject read = current.readVersioned(contract.contextKey());
                    data = contract.project(read.getString("value"));
                    reply.put("stateVersion", read.getLong("stateVersion"));
                } else {
                    require(current.indexed(), "missing_index");
                    data = contract.lookup(current.library.resolve(AgentContract.INDEX),
                            request.getString("action"), request.getString("input"));
                }
            } catch (JSONException invalid) {
                throw new ApiException(400, "invalid_agent_data");
            }
            snapshot(request); // Never return stale data after a concurrent import or activation.
            return reply.put("id", id).put("version", current.version)
                    .put("revision", current.snapshot.getLong("revision")).put("result", data);
        } finally { current.release(); }
    }

    private JSONObject snapshot(JSONObject request) throws Exception {
        synchronized (gate) {
            JSONObject state = state();
            if (state.optBoolean("uninstallPending")) finishUninstall(state);
            // No process-local transaction can own these on first access after a restart.
            if (!gate.recovered) {
                try (DirectoryStream<Path> entries = Files.newDirectoryStream(home, ".staging-*")) {
                    for (Path orphan : entries) removeTree(orphan);
                }
                Path marker = home.resolve(".candidate");
                if (Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)) {
                    String pending = text(marker);
                    if (pending.matches(VERSION) && !state.getJSONObject("versions").has(pending))
                        removeTree(bucket("versions").resolve(pending));
                    Files.deleteIfExists(marker);
                }
                gate.recovered = true;
            }
            if (!state.has("revision")) state.put("revision", 0L);
            // Imports can precede the first successful install, including on older hosts.
            if (!state.has("current") && (state.has("library") || state.has("libraries") || state.has("modelLibraries")))
                state.put("retained", true);
            if (request.has("expectedRevision") &&
                    request.getLong("expectedRevision") != state.getLong("revision"))
                throw new ApiException(409, "revision_conflict");
            return state;
        }
    }

    private void commit(JSONObject state) throws Exception {
        long revision = state.getLong("revision");
        if (state().optLong("revision", 0) != revision) throw new ApiException(409, "revision_conflict");
        state.put("revision", revision + 1);
        atomic(home.resolve("state.json"), state.toString());
        gate.storageEpoch++;
    }

    // Keep a monotonic revision even after reinstalling the same id and version. A pending
    // marker hides the old release immediately and fences all new writes until cleanup succeeds.
    private long finishUninstall(JSONObject tombstone) throws Exception {
        long removed = 0;
        PageDiagnostics.invalidate(home);
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(home)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (name.equals("state.json")) continue;
                if (tombstone.optBoolean("retained") &&
                        (name.equals("data") || name.equals("imports") || name.equals("documents"))) continue;
                removed += removeTree(entry);
            }
        }
        PhoneApps.syncShortcut(context, id, false);
        tombstone.remove("uninstallPending");
        atomic(home.resolve("state.json"), tombstone.toString());
        return removed;
    }

    private JSONObject manage(JSONObject request, String op) throws Exception {
        Object revision = request.opt("expectedRevision");
        require(revision instanceof Long || revision instanceof Integer, "invalid_reference");
        synchronized (gate.imports) {
            synchronized (gate) {
                JSONObject state = snapshot(request);
                boolean clear = op.equals("clearData");
                boolean wipeOnUninstall = false;
                if (op.equals("uninstall") && request.has("clearData")) {
                    require(request.opt("clearData") instanceof Boolean, "invalid_parameters");
                    wipeOnUninstall = request.getBoolean("clearData");
                }
                if (clear) require(!state.has("current") && state.optBoolean("retained"), "no_retained_data");
                else require(state.has("current"), "version_not_installed");
                if (op.equals("archive")) {
                    require(request.opt("archived") instanceof Boolean, "invalid_parameters");
                    boolean archived = request.getBoolean("archived");
                    if (state.optBoolean("archived") != archived) commit(state.put("archived", archived));
                    return new JSONObject().put("id", id).put("archived", archived)
                            .put("revision", state.getLong("revision"));
                }
                require(id.equals(request.opt("confirm")), "invalid_confirmation");
                if (!clear && !state.getString("current").equals(request.opt("version")))
                    throw new ApiException(409, "revision_conflict");
                if (gate.busy()) throw new ApiException(409, "app_busy");
                JSONObject tombstone = new JSONObject().put("versions", new JSONObject())
                        .put("revision", state.getLong("revision")).put("uninstallPending", true);
                boolean keepData = !clear && !wipeOnUninstall;
                if (keepData) {
                    tombstone.put("retained", true).put("dataVersion", state.getInt("dataVersion"));
                    for (String field : List.of("library", "libraries", "modelLibraries", "libraryScope"))
                        if (state.has(field)) tombstone.put(field, state.get(field));
                }
                commit(tombstone);
                gate.generation++;
                long freedBytes = finishUninstall(tombstone);
                JSONObject result = new JSONObject().put("id", id).put("revision", tombstone.getLong("revision"))
                        .put("freedBytes", freedBytes);
                if (clear) return result.put("cleared", true);
                result.put("uninstalled", true).put("retained", keepData);
                if (wipeOnUninstall) result.put("cleared", true);
                return result;
            }
        }
    }

    // Native recovery must remain available even if the current manifest cannot be parsed.
    JSONObject recovery() throws Exception {
        JSONObject state;
        Storage storage;
        synchronized (gate) {
            state = snapshot(new JSONObject());
            require(state.has("current"), "version_not_installed");
            state.put("busy", gate.busy());
            storage = new Storage(state);
        }
        storage.describe(state);
        return state;
    }

    void reconcileShortcut() throws Exception {
        synchronized (gate) {
            PhoneApps.syncShortcut(context, id, snapshot(new JSONObject()).has("current"));
        }
    }

    void revokeAll(long revision) throws Exception {
        synchronized (gate) {
            JSONObject state = snapshot(new JSONObject().put("expectedRevision", revision));
            require(state.has("current"), "version_not_installed");
            Files.deleteIfExists(home.resolve("grants.json"));
        }
    }

    private JSONObject status(boolean summary) throws Exception {
        JSONObject result;
        Storage storage;
        synchronized (gate) {
            result = metadata(summary);
            JSONObject versions = result.optJSONObject("versions");
            result.put("archived", result.optBoolean("archived")).put("busy", gate.busy())
                    .put("retainsDataOnUninstall", true).put("supportsClearDataOnUninstall", true)
                    .put("versionCount", versions != null ? versions.length() : 0);
            storage = new Storage(result);
            PageDiagnostics.status(home, result);
        }
        storage.describe(result);
        if (summary) {
            result.remove("versions");
            result.remove("inspection");
            JSONArray errors = result.optJSONArray("errors");
            result.remove("errors");
            if (errors != null && errors.length() > 0) result.put("lastError", errors.get(errors.length() - 1));
        }
        return result;
    }

    private JSONObject metadata(boolean summary) throws Exception {
        JSONObject result = snapshot(new JSONObject()).put("id", id).put("runtime", CURRENT_RUNTIME);
        if (result.has("current")) {
            Release current = new Release(result.getString("current"), result, true);
            JSONObject meta = current.manifest.getJSONObject("phonehw");
            result.put("title", meta.optString("title", id)).put("description", meta.optString("description"))
                    .put("schema", meta.getInt("schema")).put("permissions", meta.getJSONArray("permissions"));
            JSONArray ops = new JSONArray(), actions = meta.optJSONArray("actions");
            for (int i = 0; actions != null && i < actions.length(); i++)
                ops.put(actions.getJSONObject(i).getString("id"));
            result.put("aiOps", ops);
            AgentContract contract = current.contract();
            if (contract != null) contract.describe(result, summary, current.indexed());
            if (!summary) {
                result.put("irReceipts", true);
                result.put("stateVersions", true);
                result.put("actions", meta.optJSONArray("actions")).put("grants", current.grants())
                        .put("audit", audit());
            }
        }
        return result;
    }

    static Map<String, String> shareTargets(Context context, List<String> types) {
        Map<String, String> matches = new java.util.LinkedHashMap<>();
        File[] dirs = new File(context.getFilesDir(), "phonehw-apps").listFiles();
        if (dirs == null) return matches;
        Arrays.sort(dirs);
        for (File dir : dirs) {
            String id = dir.getName();
            if (!id.matches("[a-z][a-z0-9.-]{0,63}") || !new File(dir, "state.json").isFile()) continue;
            try {
                AppStore store = new AppStore(context, id);
                synchronized (store.gate) {
                    JSONObject state = store.state();
                    if (state.optBoolean("archived") || !state.has("current")) continue;
                    Release release = store.new Release(state.getString("current"), state, true);
                    JSONObject spec = release.manifest.getJSONObject("phonehw");
                    if (ShareMime.accepts(spec.optJSONArray("shareMimeTypes"), types))
                        matches.put(id, spec.optString("title", id));
                }
            } catch (Exception ignored) { /* Skip broken or concurrently removed tools. */ }
        }
        return matches;
    }

    private static JSONObject capabilities(Context context) throws JSONException {
        android.content.pm.PackageManager pm = context.getPackageManager();
        return new JSONObject().put("runtime", CURRENT_RUNTIME)
                .put("sensorStream", true).put("locationStream", true).put("systemActions", true)
                .put("groupedSensorStart", true).put("independentHaptic", true).put("webMediaRoutes", true)
                .put("assetFetch", true).put("wasm", true).put("modelFiles", true)
                .put("dexSession", true).put("dexCamera", true).put("fileExport", true)
                .put("namedDexModules", true).put("parallelDexSession", true)
                .put("webCamera", true).put("webMicrophone", true).put("shareImport", true)
                .put("cameraPermission", context.checkSelfPermission(android.Manifest.permission.CAMERA) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED)
                .put("microphonePermission", context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED)
                .put("cameraHardware", pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY))
                .put("microphoneHardware", pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_MICROPHONE))
                .put("bluetoothHardware", pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_BLUETOOTH))
                .put("irHardware", pm.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CONSUMER_IR));
    }

    static JSONObject handle(Context context, JSONObject req, PluginRunner runner) throws Exception {
        String op = req.getString("op");
        if (op.equals("capabilities")) return capabilities(context);
        if (op.equals("list")) {
            JSONArray apps = new JSONArray(), retained = new JSONArray();
            File[] dirs = new File(context.getFilesDir(), "phonehw-apps").listFiles();
            if (dirs != null) {
                Arrays.sort(dirs);
                for (File dir : dirs) {
                    if (!dir.getName().matches("[a-z][a-z0-9.-]{0,63}") ||
                            !new File(dir,"state.json").isFile()) continue;
                    try {
                        JSONObject info = new AppStore(context, dir.getName()).status(true);
                        if (info.has("current")) apps.put(info);
                        else if (info.optBoolean("retained"))
                            retained.put(new JSONObject().put("id", dir.getName()).put("retained", true)
                                    .put("revision", info.getLong("revision"))
                                    .put("dataBytes", info.opt("dataBytes"))
                                    .put("storageBytes", info.opt("storageBytes")));
                    } catch (Exception damaged) {
                        JSONObject item = new JSONObject().put("id", dir.getName()).put("archived", false)
                                .put("error", "damaged_app");
                        try {
                            JSONObject rec = new AppStore(context, dir.getName()).recovery();
                            item.put("archived", rec.optBoolean("archived")).put("damagedCurrent", rec.getString("current"));
                            for (String field : List.of("busy", "revision", "storageBytes", "codeBytes", "dataBytes"))
                                item.put(field, rec.opt(field));
                        } catch (Exception damagedState) { /* Keep the entry visible without mutation credentials. */ }
                        apps.put(item);
                    }
                }
            }
            return capabilities(context).put("apps", apps).put("retained", retained);
        }
        AppStore app = new AppStore(context, req.getString("id"));
        if (op.equals("status")) return app.status(false);
        if (op.equals("archive") || op.equals("uninstall") || op.equals("clearData")) return app.manage(req, op);
        if (op.equals("context") || op.equals("lookup")) return app.query(req, op);
        if (op.equals("handoff")) {
            require(req.has("expectedRevision") && req.has("version") && req.optJSONObject("route") != null,
                    "invalid_route");
            return app.launch(context, req, runner, "open");
        }
        if (op.equals("screenshot")) {
            String ticket = req.getString("ticket");
            require(ticket.matches("[a-f0-9-]{36}"), "invalid_ticket");
            Path out = app.inbox.resolve(ticket);
            require(Files.isDirectory(out, LinkOption.NOFOLLOW_LINKS) && out.toRealPath().equals(out) &&
                    !Files.exists(out.resolve("page.png"),LinkOption.NOFOLLOW_LINKS), "invalid_ticket");
            try { PageDiagnostics.exportScreenshot(app.home, out.resolve("page.png")); }
            catch (IOException absent) { throw new ApiException(404, "screenshot_unavailable"); }
            return new JSONObject().put("exported",true);
        }
        if (op.equals("gc")) return app.collect(req);
        if (op.equals("action")) return app.invoke(context, runner, req);
        if (op.equals("receipt")) return app.receipt(req);
        if (op.equals("import")) {
            String name = req.has("name") ? req.getString("name") : null;
            require(name == null || name.matches("[a-z][a-z0-9-]{0,31}"), "invalid_import_name");
            require(!req.optBoolean("model", false) || name != null, "invalid_import_name");
            synchronized (app.gate.imports) {
                synchronized (app.gate) { app.gate.beginOpening(); }
                try {
                    JSONObject snapshot = app.snapshot(req);
                    JSONObject manifest = app.receive(req, snapshot, true);
                    String digest = req.getString("sha256");
                    synchronized (app.gate) {
                        JSONObject latest = app.snapshot(req);
                        int format = manifest.getJSONObject("phonehw").getInt("dataVersion");
                        require(latest.optInt("dataVersion",format) == format, "incompatible_data_version");
                        if (req.optBoolean("model", false)) {
                            if (!latest.has("modelLibraries")) latest.put("modelLibraries", new JSONObject());
                            latest.getJSONObject("modelLibraries").put(name, digest);
                        } else if (name == null) {
                            latest.put("library", digest);
                            JSONObject scope = latest.optJSONObject("libraryScope");
                            if (scope != null) scope.put("digest", libraryDigest(manifest, scope.getString("file")));
                        } else {
                            if (!latest.has("libraries")) latest.put("libraries",new JSONObject());
                            latest.getJSONObject("libraries").put(name, digest);
                        }
                        latest.put("dataVersion", format);
                        app.commit(latest);
                        JSONObject result = new JSONObject().put("imported", true).put("sha256", digest)
                                .put("revision",latest.getLong("revision"));
                        if (req.optBoolean("model", false)) result.put("model", true).put("name", name);
                        return result;
                    }
                } finally {
                    synchronized (app.gate) { app.gate.opening--; }
                }
            }
        }
        require(Set.of("publish","open","rollback").contains(op), "unknown_app_operation");
        return app.launch(context, req, runner, op);
    }

    // Content identity survives re-indexing and changes to the importing app's version.
    private static String libraryDigest(JSONObject manifest, String file) throws Exception {
        JSONArray files = manifest.getJSONArray("files");
        for (int i = 0; i < files.length(); i++) {
            JSONObject item = files.getJSONObject(i);
            if (file.equals(item.getString("path"))) {
                String digest = item.getString("sha256");
                require(digest.matches("[0-9a-f]{64}"), "damaged_manifest");
                return digest;
            }
        }
        return "";
    }

    private JSONObject launch(Context context, JSONObject req, PluginRunner runner, String op) throws Exception {
        boolean trial = !op.equals("open");
        JSONObject state;
        long generation;
        synchronized (gate) {
            if (trial && gate.trying) throw new ApiException(409, "activation_busy");
            state = snapshot(req);
            generation = gate.generation;
            if (trial) gate.trying = true;
            gate.beginOpening();
        }
        Path candidate = null;
        try {
            JSONObject versions = state.getJSONObject("versions");
            String version;
            if (op.equals("publish")) {
                JSONObject manifest = receive(req, state, false);
                version = manifest.getString("version");
                if (!versions.has(version)) candidate = home.resolve("versions").resolve(version);
                versions.put(version, req.getString("sha256"));
                state.put("dataVersion", manifest.getJSONObject("phonehw").getInt("dataVersion"));
            } else {
                version = trial ? req.getString("version") : state.optString("current", "");
                require(version.matches(VERSION) && versions.has(version), "version_not_installed");
            }
            Release release = new Release(version, state, !trial);
            release.generation = generation;
            JSONObject spec = release.spec();
            if ("handoff".equals(req.optString("op"))) {
                AgentContract contract = release.contract();
                require(version.equals(req.getString("version")) && contract != null &&
                        contract.accepts(req.getJSONObject("route")), "invalid_route");
                spec.put("route", req.getJSONObject("route"));
            }
            JSONObject result = PluginPage.launch(context, spec, runner, release);
            candidate = null;
            return result.put("version", version).put("revision", state.getLong("revision"));
        } finally {
            try {
                if (candidate != null && !state().getJSONObject("versions").has(candidate.getFileName().toString()))
                    removeTree(candidate);
                if (trial) Files.deleteIfExists(home.resolve(".candidate"));
            }
            finally {
                synchronized (gate) {
                    if (trial) gate.trying = false;
                    gate.opening--;
                }
            }
        }
    }

    Release current() throws Exception {
        return current(new JSONObject());
    }

    private Release current(JSONObject request) throws Exception {
        synchronized (gate) {
            JSONObject state = snapshot(request);
            String v = state.optString("current");
            if (request.has("version") && !v.equals(request.getString("version")))
                throw new ApiException(409, "revision_conflict");
            require(v.matches(VERSION) && state.getJSONObject("versions").has(v), "version_not_installed");
            Release r = new Release(v, state, true);
            r.generation = gate.generation;
            r.retain();
            return r;
        }
    }

    private static void keepImports(JSONObject state, Set<String> kept) throws JSONException {
        kept.add(state.optString("library"));
        for (String field : List.of("libraries", "modelLibraries")) {
            JSONObject named = state.optJSONObject(field);
            if (named != null) for (Iterator<String> it = named.keys(); it.hasNext();) kept.add(named.getString(it.next()));
        }
    }

    // Serialize against incoming snapshots. Remove references atomically before unlinking.
    private JSONObject collect(JSONObject request) throws Exception {
        synchronized (gate.imports) {
            synchronized (gate) {
                if (gate.opening > 0) throw new ApiException(409, "activation_busy");
                if (request.has("expectedRevision"))
                    require(request.opt("expectedRevision") instanceof Long ||
                            request.opt("expectedRevision") instanceof Integer, "invalid_reference");
                JSONObject state = snapshot(request);
                Storage storage = new Storage(state);
                if (request.has("keep")) {
                    JSONArray extra = request.getJSONArray("keep");
                    for (int i = 0; i < extra.length(); i++) {
                        String v = extra.getString(i);
                        require(v.matches(VERSION) && state.getJSONObject("versions").has(v), "version_not_installed");
                        storage.versions.add(v);
                    }
                }
                boolean apply = Boolean.TRUE.equals(request.opt("apply"));
                JSONArray versions = new JSONArray(), unused = new JSONArray();
                List<Path> trash = new ArrayList<>();
                long reclaimedBytes = 0L;
                for (String folder : List.of("versions", "imports")) {
                    boolean code = folder.equals("versions");
                    Path root = bucket(folder);
                    if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) continue;
                    File[] files = root.toFile().listFiles();
                    require(files != null, "invalid_app_directory");
                    Arrays.sort(files);
                    for (File entry : files) {
                        String name = entry.getName();
                        if (!storage.unused(code, entry.toPath())) continue;
                        (code ? versions : unused).put(name);
                        if (code) state.getJSONObject("versions").remove(name);
                        if (!apply) reclaimedBytes += treeBytes(entry.toPath(), false);
                        trash.add(entry.toPath());
                    }
                }
                if (apply && !trash.isEmpty()) {
                    commit(state);
                    for (Path path : trash) reclaimedBytes += removeTree(path);
                }
                return new JSONObject().put("id", id).put("apply", apply).put("versions", versions)
                        .put("imports", unused).put("reclaimedBytes", reclaimedBytes)
                        .put("revision", state.getLong("revision"));
            }
        }
    }

    private JSONArray audit() throws Exception {
        Path file = home.resolve("audit.json");
        return Files.isRegularFile(file) ? new JSONArray(text(file)) : new JSONArray();
    }

    private static String requestId(JSONObject request) throws Exception {
        require(request.opt("requestId") instanceof String &&
                request.getString("requestId").matches("[a-zA-Z0-9_-]{8,80}"), "invalid_request_id");
        return request.getString("requestId");
    }

    private JSONArray receipts() throws Exception {
        Path file = home.resolve("ir-receipts.json");
        return Files.exists(file) ? new JSONArray(text(file)) : new JSONArray();
    }

    private static JSONObject findReceipt(JSONArray entries, String key) throws Exception {
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.getJSONObject(i);
            if (key.equals(entry.getString("requestId"))) return entry;
        }
        return null;
    }

    private JSONObject receipt(JSONObject request) throws Exception {
        String key = requestId(request);
        synchronized (gate.mutations) {
            Release r = current(request);
            try {
                JSONObject entry = findReceipt(receipts(), key);
                if (entry == null || !entry.has("result") ||
                        entry.getLong("revision") != r.snapshot.getLong("revision") ||
                        !r.allowed(entry.getString("action")))
                    return new JSONObject().put("status", "unknown");
                return entry;
            } finally { r.release(); }
        }
    }

    private JSONObject invoke(Context context, PluginRunner runner, JSONObject request) throws Exception {
        String action = request.getString("action"), input = request.optString("input","");
        require(action.matches("[a-z][a-z0-9-]{0,31}") && input.indexOf(0) < 0 &&
                input.getBytes(StandardCharsets.UTF_8).length <= 8192, "invalid_parameters");
        if (runner == null) throw new ApiException(403,"plugins_disabled");
        Release r = current(request);
        try {
            JSONObject config = r.manifest.getJSONObject("phonehw");
            validate(config);
            JSONObject definition = r.action(action);
            String key = request.has("requestId") ? requestId(request) : null;
            long expected = -1;
            if (request.has("expectedStateVersion")) {
                Object value = request.get("expectedStateVersion");
                require((value instanceof Integer || value instanceof Long) && request.getLong("expectedStateVersion") >= 0
                        && request.has("expectedRevision") && definition != null && "native.ir".equals(definition.opt("effect")),
                        "invalid_state_version");
                expected = request.getLong("expectedStateVersion");
            }
            if (key != null) require(definition != null && "native.ir".equals(definition.opt("effect")),
                    "invalid_request_id");
            synchronized (gate) {
                if (request.has("expectedRevision")) snapshot(request);
                if (!r.usable() || definition == null || !r.allowed(action)) {
                    r.log(action,"denied");
                    throw new ApiException(403,"action_denied");
                }
                r.log(action,"started");
            }
            JSONObject result;
            try {
                JSONArray modules = config.getJSONArray("modules");
                String target = definition.getString("module");
                JSONObject module = null;
                for (int i = 0; i < modules.length(); i++) {
                    JSONObject m = modules.getJSONObject(i);
                    if (target.equals(m.getString("id"))) module = m;
                }
                require(module != null, "invalid_action");
                Backend backend = r.prepareBackend(config, module);
                // Only the host selects the outer action, after checking its individual grant.
                // Even a JSON-shaped input stays an opaque string inside the envelope.
                String argument = module.has("actionProtocol") ?
                        new JSONObject().put("action", action).put("input", input).toString() : input;
                if ("native".equals(module.getString("type"))) {
                    boolean infrared = "native.ir".equals(definition.opt("effect"));
                    result = runner.runManaged(backend.path(), backend.spec().getString("sha256"),
                            infrared ? "agent " + input : argument, r.diagnostics::error);
                    if (infrared) {
                        JSONObject receipt = r.transmit(new PeripheralFeatures(context), result.getString("output"), action, key, input, expected);
                        result = new JSONObject().put("output", receipt.toString());
                    }
                } else {
                    result = backend.dex(usesNamedDex(config)).invoke(context, argument);
                    if (result.has("error")) {
                        r.diagnostics.error(result.optString("error") + " " + result.optString("detail"));
                        result.remove("detail");
                    }
                }
                if (!r.usable()) throw new ApiException(409,"revision_conflict");
            } catch (Exception e) {
                r.log(action,"failed");
                throw e;
            }
            r.log(action,result.has("error") ? "failed" : "success");
            return result.put("version",r.version).put("revision", r.snapshot.getLong("revision"));
        } finally { r.release(); }
    }

    private record Backend(Path path, JSONObject spec) {
        DexRunner dex(boolean parallel) throws Exception {
            return new DexRunner(spec, Files.readAllBytes(path), parallel);
        }
    }

    final class Release {
        final String version;
        final Path dir, library;
        final JSONObject manifest;
        final Set<String> assets = new HashSet<>();
        final JSONObject snapshot;
        final PageDiagnostics diagnostics;
        volatile boolean committed;
        volatile long generation;
        Path nativeFile;
        final Map<String, DexRunner> pageDex = new HashMap<>();

        void retain() { synchronized (gate) { if (gate.live.add(this)) gate.storageEpoch++; } }
        private volatile Runnable closePage;
        private volatile boolean retired;

        void release() {
            synchronized (gate) {
                if (gate.live.remove(this)) gate.storageEpoch++;
                if (gate.pageOwner == this) gate.pageOwner = null;
                if (closePage != null) retired = true;
            }
        }

        // A routed replacement must prove readiness before it can displace a working page.
        // A headless call never participates in page ownership.
        void preparePage(Runnable close) { closePage = close; }

        private void claimPage() throws ApiException {
            if (closePage == null) return;
            if (retired || !gate.live.contains(this)) throw new ApiException(409, "inactive");
            Release old = gate.pageOwner;
            gate.pageOwner = this;
            if (old != null && old != this) {
                old.retired = true;
                old.closePage.run(); // Only posts finish() to the main thread.
            }
        }

        boolean retired() { return retired; }
        boolean usable() {
            return committed && generation == gate.generation && !retired &&
                    (closePage == null || gate.pageOwner == this);
        }

        JSONObject action(String name) throws JSONException {
            JSONArray actions = manifest.getJSONObject("phonehw").optJSONArray("actions");
            if (actions != null) for (int i = 0; i < actions.length(); i++) {
                JSONObject a = actions.getJSONObject(i);
                if (a.getString("id").equals(name)) return a;
            }
            return null;
        }

        private void log(String action, String event) throws Exception {
            synchronized (gate) {
                JSONArray entries = audit();
                while (entries.length() >= 32) entries.remove(0);
                entries.put(new JSONObject().put("version",version).put("action",action)
                        .put("event",event).put("time",System.currentTimeMillis()));
                atomic(home.resolve("audit.json"),entries.toString());
            }
        }

        private JSONArray grants() throws Exception {
            Path file = home.resolve("grants.json");
            if (snapshot.has("activation") && Files.isRegularFile(file)) {
                JSONObject saved = new JSONObject(text(file));
                if (saved.optString("activation").equals(snapshot.getString("activation")))
                    return saved.getJSONArray("allowed");
            }
            return new JSONArray();
        }

        // Only an explicitly declared encoder may convert an agent call into a physical effect.
        // Serialize transmission and persistence with page sends, without blocking the store lock.
        JSONObject transmit(PeripheralFeatures hardware, String payload, long expected) throws Exception {
            return transmit(hardware, payload, null, null, null, expected);
        }

        private JSONObject transmit(PeripheralFeatures hardware, String payload, String agentAction,
                                    String key, String input, long expected) throws Exception {
            JSONObject encoded = new JSONObject(payload);
            JSONObject target = encoded.optJSONObject("state");
            JSONObject def = null;
            JSONArray actions = manifest.getJSONObject("phonehw").optJSONArray("actions");
            for (int i = 0; actions != null && i < actions.length(); i++) {
                JSONObject item = actions.getJSONObject(i);
                if ("native.ir".equals(item.opt("effect"))) def = item;
            }
            if (agentAction != null) {
                require(def != null && agentAction.equals(def.getString("id")) &&
                        target != null && target.length() > 0, "invalid_action");
            }
            int hz = encoded.getInt("frequency");
            synchronized (gate.mutations) {
                synchronized (gate) {
                    require(usable(), "inactive");
                    if (agentAction != null || expected >= 0) {
                        if (state().optLong("revision", 0) != snapshot.getLong("revision"))
                            throw new ApiException(409, "revision_conflict");
                        if (agentAction != null && !allowed(agentAction)) throw new ApiException(403, "action_denied");
                    }
                }
                JSONArray entries = null;
                JSONObject entry = null;
                String hash = null;
                Path journal = home.resolve("ir-receipts.json");
                if (key != null) {
                    entries = receipts();
                    hash = hex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
                    JSONObject previous = findReceipt(entries, key);
                    if (previous != null) {
                        if (previous.optLong("expectedStateVersion", -1) != expected ||
                                previous.getLong("revision") != snapshot.getLong("revision") ||
                                !agentAction.equals(previous.getString("action")) || !hash.equals(previous.getString("hash")))
                            throw new ApiException(409, "request_id_conflict");
                        if (!previous.has("result")) throw new ApiException(409, "ir_result_unknown");
                        return previous.getJSONObject("result");
                    }
                }
                // A retry must recover its prior result even if a newer operation changed the state.
                if (expected >= 0 && (def == null || stateVersion(def.getString("stateKey")) != expected))
                    throw new ApiException(409, "state_conflict");
                if (key != null) {
                    // Reserve before the physical effect. A crash must leave an uncertain outcome, never a retry.
                    while (entries.length() >= 32) entries.remove(0);
                    entry = new JSONObject().put("requestId", key).put("version", version)
                            .put("revision", snapshot.getLong("revision")).put("action", agentAction)
                            .put("expectedStateVersion", expected)
                            .put("hash", hash);
                    entries.put(entry);
                    atomic(journal, entries.toString());
                }
                JSONObject receipt = hardware.transmitIr(Map.of("frequency", Integer.toString(hz)),
                        payload.getBytes(StandardCharsets.UTF_8));
                receipt.put("sent", true).put("deviceConfirmed", false).put("status", "sent_unconfirmed");
                if (def != null && target != null) {
                    boolean saved = false;
                    try {
                        String stateKey = def.getString("stateKey");
                        saved = write(stateKey, target.toString());
                        if (saved) receipt.put("stateVersion", stateVersion(stateKey));
                    }
                    catch (Exception failure) { diagnostics.error("state_save_failed"); }
                    receipt.put("state", target).put("stateSaved", saved);
                }
                if (entry != null) {
                    entry.put("result", receipt);
                    atomic(journal, entries.toString());
                }
                return receipt;
            }
        }

        boolean allowed(String name) throws Exception {
            JSONArray allowed = grants();
            for (int i = 0; i < allowed.length(); i++) if (name.equals(allowed.getString(i))) return true;
            return false;
        }

        void grant(String name, boolean enable) throws Exception {
            synchronized (gate) {
                require(usable() && action(name) != null, "inactive");
                JSONArray allowed = grants();
                for (int i = allowed.length() - 1; i >= 0; i--) if (name.equals(allowed.getString(i))) allowed.remove(i);
                if (enable) allowed.put(name);
                atomic(home.resolve("grants.json"),new JSONObject().put("activation",snapshot.getString("activation"))
                        .put("allowed",allowed).toString());
                log(name,enable ? "granted" : "revoked");
            }
        }

        String importFile(InputStream input, String extension) throws Exception {
            // A content-provider read can outlive its activity and the live release reference.
            synchronized (gate) {
                require(usable(), "inactive");
                gate.beginOpening();
            }
            try { return copyDocument(input, extension); }
            finally { synchronized (gate) { gate.opening--; } }
        }

        private String copyDocument(InputStream input, String extension) throws Exception {
            Path folder = Files.createDirectories(home.resolve("documents"));
            String name = UUID.randomUUID() + "." + extension;
            Path temp = Files.createTempFile(folder, ".pick-", ".tmp");
            try {
                try (OutputStream out = Files.newOutputStream(temp)) {
                    byte[] buffer = new byte[65536];
                    long size = 0;
                    for (int n; (n = input.read(buffer)) != -1;) {
                        require((size += n) <= 32L * MIB,"file_too_large");
                        out.write(buffer,0,n);
                    }
                }
                synchronized (gate) {
                    require(usable(),"inactive");
                    Files.move(temp,folder.resolve(name),StandardCopyOption.ATOMIC_MOVE);
                    gate.storageEpoch++;
                }
                return "files/" + name;
            } finally { Files.deleteIfExists(temp); }
        }

        void activate() throws Exception {
            synchronized (gate) {
                if (committed) {
                    if (generation != gate.generation || (closePage != null &&
                            state().optLong("revision", 0) != snapshot.getLong("revision")))
                        throw new ApiException(409, "revision_conflict");
                    claimPage();
                    return;
                }
                if (retired) throw new ApiException(409, "inactive");
                String old = snapshot.optString("current");
                if (!old.isEmpty() && !old.equals(version)) snapshot.put("previous", old);
                // A fresh activation epoch also invalidates old grants on rollback and after process death.
                snapshot.remove("retained");
                commit(snapshot.put("current", version).put("activation", UUID.randomUUID().toString()));
                generation = ++gate.generation;
                committed = true;
                claimPage();
                if (old.isEmpty()) PhoneApps.syncShortcut(context, id, true);
            }
        }

        Release(String version, JSONObject state, boolean committed) throws Exception {
            this.version = version;
            snapshot = state;
            diagnostics = new PageDiagnostics(home, version, !committed);
            this.committed = committed;
            dir = home.resolve("versions").resolve(version);
            library = state.has("library") ? home.resolve("imports").resolve(state.getString("library")) : null;
            byte[] raw = Files.readAllBytes(dir.resolve(".manifest.json"));
            require(hex(MessageDigest.getInstance("SHA-256").digest(raw)).equals(
                    state.getJSONObject("versions").getString(version)), "damaged_manifest");
            manifest = new JSONObject(new String(raw, StandardCharsets.UTF_8));
            require(manifest.getJSONObject("phonehw").getInt("dataVersion") == state.getInt("dataVersion"),
                    "incompatible_data_version");
            JSONArray files = manifest.getJSONArray("files");
            for (int i = 0; i < files.length(); i++) assets.add(files.getJSONObject(i).getString("path"));
        }

        boolean indexed() {
            return library != null && Files.isRegularFile(library.resolve(AgentContract.INDEX), LinkOption.NOFOLLOW_LINKS);
        }

        AgentContract contract() throws Exception {
            if (!assets.contains(AgentContract.ASSET)) return null;
            Path file = source(dir, AgentContract.ASSET);
            require(Files.size(file) <= 16384, "invalid_agent_contract");
            byte[] raw = Files.readAllBytes(file);
            JSONArray files = manifest.getJSONArray("files");
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.getJSONObject(i);
                if (!AgentContract.ASSET.equals(f.getString("path"))) continue;
                require(hex(MessageDigest.getInstance("SHA-256").digest(raw)).equals(f.getString("sha256")),
                        "damaged_manifest");
                try {
                    return new AgentContract(new JSONObject(new String(raw, StandardCharsets.UTF_8)),
                            manifest.getJSONObject("phonehw").optJSONArray("actions"));
                } catch (JSONException invalid) {
                    throw new ApiException(400, "invalid_agent_contract");
                }
            }
            throw new ApiException(400, "damaged_manifest");
        }

        JSONObject spec() throws Exception {
            if (!committed) {
                AgentContract agent = contract();
                if (agent != null && !agent.libraryFile().isEmpty()) {
                    String file = agent.libraryFile(), key = agent.contextKey();
                    require(valid(file), "invalid_agent_contract");
                    JSONObject scope = snapshot.optJSONObject("libraryScope");
                    // Persist the binding with activation so older versions also respect it on rollback.
                    if (scope == null) {
                        String digest = library == null ? "" :
                                libraryDigest(new JSONObject(text(library.resolve(".manifest.json"))), file);
                        snapshot.put("libraryScope", new JSONObject().put("file", file).put("key", key)
                                .put("legacy", digest).put("digest", digest));
                    } else require(file.equals(scope.getString("file")) && key.equals(scope.getString("key")),
                            "incompatible_data_version");
                }
            }
            JSONObject config = manifest.getJSONObject("phonehw");
            validate(config);
            boolean multi = config.getInt("schema") == 3;
            JSONArray modules = multi ? config.getJSONArray("modules") :
                    new JSONArray().put(config.getJSONObject("backend"));
            JSONArray caps = new JSONArray();
            JSONObject page = new JSONObject().put("id", id).put("capabilities", caps);
            JSONArray permissions = config.getJSONArray("permissions");
            for (int i = 0; i < permissions.length(); i++) {
                String permission = permissions.getString(i);
                if (permission.equals("camera") && !assets.contains("assets/filter.glsl")) {
                    // A declared shader always means host preview, even if damaged.
                    boolean dexCamera = false;
                    for (int j = 0; j < modules.length(); j++) {
                        JSONObject m = modules.getJSONObject(j);
                        dexCamera |= "dex".equals(m.opt("type")) && "session".equals(m.opt("mode"));
                    }
                    require(dexCamera, "missing_shader");
                    permission = "camera.dex";
                } else if (permission.equals("camera")) {
                    long size = Files.size(source(dir,"assets/filter.glsl"));
                    require(size > 0 && size <= 65536, "invalid_shader_size");
                }
                caps.put(permission);
            }
            for (int i = 0; i < modules.length(); i++) {
                JSONObject backend = modules.getJSONObject(i);
                String type = backend.getString("type");
                if (type.equals("web")) continue;
                Backend prepared = prepareBackend(config, backend);
                String mode = (multi ? backend : config).getString("mode");
                if (type.equals("native")) {
                    nativeFile = prepared.path();
                    PluginRunner.verifyManaged(nativeFile, prepared.spec().getString("sha256"));
                    page.put(type, prepared.spec());
                } else {
                    String moduleId = usesNamedDex(config) ? backend.getString("id") : "dex";
                    pageDex.put(moduleId, prepared.dex(usesNamedDex(config) && mode.equals("oneshot")));
                    if (usesNamedDex(config)) {
                        if (!page.has("dexModules")) page.put("dexModules", new JSONObject());
                        page.getJSONObject("dexModules").put(moduleId, mode);
                    } else page.put("dex", prepared.spec());
                }
                caps.put(type + (mode.equals("session") ? ".session" : ".call"));
            }
            return page;
        }

        private Backend prepareBackend(JSONObject config, JSONObject backend) throws Exception {
            boolean dex = backend.getString("type").equals("dex");
            String file = backendFile(config, backend);
            require(assets.contains(file), "missing_backend");
            String digest = null;
            JSONArray files = manifest.getJSONArray("files");
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.getJSONObject(i);
                if (file.equals(f.getString("path"))) digest = f.getString("sha256");
            }
            require(digest != null && digest.matches("[0-9a-f]{64}"), "damaged_backend");
            Path path = source(dir, file);
            if (dex) require(Files.size(path) <= 96 * 1024, "dex_too_large");
            else require(Files.size(path) <= 8L * MIB, "so_too_large");
            return new Backend(path, new JSONObject().put("entry", backend.getString("entry")).put("abi", 1)
                    .put("sha256", digest));
        }

        Path resource(String key) {
            if (!valid(key)) return null;
            if (key.startsWith("files/")) {
                Path path = home.resolve("documents").resolve(key.substring(6));
                return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ? path : null;
            }
            if (key.startsWith("imports/") && snapshot.has("libraries")) {
                String[] parts = key.split("/",3);
                if (parts.length != 3) return null;
                String digest = snapshot.optJSONObject("libraries").optString(parts[1]);
                if (!digest.matches("[0-9a-f]{64}")) return null;
                Path path = home.resolve("imports").resolve(digest).resolve(parts[2]);
                return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ? path : null;
            }
            if (key.startsWith("library/") && library != null) {
                Path path = library.resolve(key.substring(8));
                return Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ? path : null;
            }
            return assets.contains(key) && !key.startsWith("backend.") && !key.startsWith("modules/") ? dir.resolve(key) : null;
        }

        Path modelResource(String key) {
            if (!valid(key) || !key.startsWith("models/")) return null;
            String[] parts = key.split("/", 3);
            if (parts.length != 3) return null;
            JSONObject models = snapshot.optJSONObject("modelLibraries");
            String digest = models == null ? "" : models.optString(parts[1]);
            if (!digest.matches("[0-9a-f]{64}")) return null;
            Path folder = home.resolve("imports").resolve(digest);
            try {
                Path manifestFile = source(folder, ".manifest.json");
                if (Files.size(manifestFile) > 256 * 1024) return null;
                byte[] raw = Files.readAllBytes(manifestFile);
                if (!hex(MessageDigest.getInstance("SHA-256").digest(raw)).equals(digest)) return null;
                JSONObject model = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                JSONArray files = model.getJSONArray("files");
                if (!model.optBoolean("model", false) || files.length() != 1 ||
                        !parts[2].equals(files.getJSONObject(0).getString("path"))) return null;
                Path modelFile = source(folder, parts[2]);
                return Files.size(modelFile) == files.getJSONObject(0).getLong("size") ? modelFile : null;
            } catch (Exception invalid) { return null; }
        }

        private Path dataPath(String key) {
            Path data = home.resolve("data");
            JSONObject scope = snapshot.optJSONObject("libraryScope");
            if (scope != null && key.equals(scope.optString("key"))) {
                String digest = scope.optString("digest");
                if (!digest.matches("[0-9a-f]{64}")) return null;
                // The book present at migration keeps the existing progress file, without copying it.
                if (!digest.equals(scope.optString("legacy"))) data = data.resolve(".library").resolve(digest);
            }
            return data.resolve(key);
        }

        String read(String key) throws IOException {
            if (key == null || !key.matches("[a-zA-Z0-9_-]{1,64}")) return "";
            Path path = dataPath(key);
            return path != null && Files.isRegularFile(path) ? text(path) : "";
        }

        private long stateVersion(String key) throws IOException {
            Path path = dataPath(key);
            if (path == null) return 0;
            Path counter = path.resolveSibling(".version-" + key);
            return Files.exists(counter) ? Long.parseLong(text(counter)) : 0;
        }

        JSONObject readVersioned(String key) throws Exception {
            require(key != null && key.matches("[a-zA-Z0-9_-]{1,64}"), "invalid_state_key");
            synchronized (gate.mutations) {
                return new JSONObject().put("value", read(key)).put("stateVersion", stateVersion(key));
            }
        }

        boolean write(String key, String value) throws Exception {
            return writeIfCurrent(key, value, -1);
        }

        boolean writeIfCurrent(String key, String value, long expected) throws Exception {
            if (!committed || key == null || !key.matches("[a-zA-Z0-9_-]{1,64}") ||
                    value == null || value.getBytes(StandardCharsets.UTF_8).length > MIB) return false;
            synchronized (gate.mutations) {
                long version = stateVersion(key);
                if (expected >= 0 && expected != version) return false;
                return save(key, value, Math.addExact(version, 1));
            }
        }

        private boolean save(String key, String value, long next) throws Exception {
            synchronized (gate) {
                if (!usable()) return false;
                JSONObject latest = state();
                if (!version.equals(latest.optString("current")) ||
                        !snapshot.optString("libraries").equals(latest.optString("libraries")) ||
                        !snapshot.optString("modelLibraries").equals(latest.optString("modelLibraries")) ||
                        !Objects.equals(library == null ? "" : library.getFileName().toString(), latest.optString("library")))
                    return false;
                Path path = dataPath(key);
                if (path == null) return false;
                // Keep legacy raw data readable. A crash may skip a counter but cannot reuse a stale version.
                atomic(path.resolveSibling(".version-" + key), Long.toString(next));
                atomic(path, value);
                gate.storageEpoch++;
                return true;
            }
        }
    }
}
