package io.github.localsensorbridge;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.json.JSONObject;
import io.github.localsensorbridge.SensorServer.ApiException;

final class PluginRunner {
    private static final String TAG = "PhoneHwPlugin";
    private static final int MAX_STDOUT = 4120;
    private static final int MAX_STDERR = 8192;
    private final Context context;

    PluginRunner(Context context) { this.context = context; }

    /** Validate an installed managed library without copying it. */
    static void verifyManaged(Path file, String sha256) throws Exception {
        if (file == null || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new ApiException(400, "expected_arm64_shared_object");

        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] header = new byte[64];
        int headerBytes = 0;
        try (InputStream in = Files.newInputStream(file)) {
            while (headerBytes < header.length) {
                int n = in.read(header, headerBytes, header.length - headerBytes);
                if (n < 0) break;
                headerBytes += n;
            }
            if (headerBytes < header.length || !isArm64Elf(header))
                throw new ApiException(400, "expected_arm64_shared_object");
            digest.update(header, 0, headerBytes);
            byte[] block = new byte[65536];
            for (int n; (n = in.read(block)) != -1;) digest.update(block, 0, n);
        }
        if (!hex(digest.digest()).equals(sha256))
            throw new ApiException(400, "plugin_digest_mismatch");
    }

    private static boolean isArm64Elf(byte[] code) {
        return code.length >= 64 && code[0] == 127 && code[1] == 'E'
                && code[2] == 'L' && code[3] == 'F' && code[4] == 2 && code[5] == 1
                && code[16] == 3 && code[17] == 0 && (code[18] & 255) == 183 && code[19] == 0;
    }

    private static void verifyBytes(byte[] code, String sha256) throws Exception {
        if (code.length < 64 || !isArm64Elf(code))
            throw new ApiException(400, "expected_arm64_shared_object");
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(code);
        if (!hex(digest).equals(sha256)) throw new ApiException(400, "plugin_digest_mismatch");
    }

    private static String hex(byte[] digest) {
        return String.format("%064x", new BigInteger(1, digest));
    }

    private void writeLegacyFile(File file, byte[] code, String sha256) throws Exception {
        verifyBytes(code, sha256);
        try (FileOutputStream out = new FileOutputStream(file)) {
            if (!file.setReadOnly()) throw new ApiException(503, "plugin_readonly_failed");
            out.write(code);
        }
    }

    private ManagedProcess startProcess(Path file, Consumer<String> diagnostic, String... args)
            throws Exception {
        File runner = new File(context.getApplicationInfo().nativeLibraryDir, "libphonehw_runner.so");
        if (!runner.canExecute()) throw new ApiException(503, "plugin_runner_unavailable");
        ProcessBuilder builder = new ProcessBuilder(runner.getPath(), file.toAbsolutePath().toString());
        java.util.Collections.addAll(builder.command(), args);
        return new ManagedProcess(builder.start(), diagnostic);
    }

    /** Start an installed, read-only library at its existing path. */
    ManagedProcess launchManaged(Path file, String sha256, Consumer<String> diagnostic,
                                  String... args) throws Exception {
        if (file == null || file.toFile().canWrite())
            throw new ApiException(503, "plugin_readonly_failed");
        verifyManaged(file, sha256);
        return startProcess(file, diagnostic, args);
    }

    synchronized JSONObject runManaged(Path file, String sha256, String input,
                                       Consumer<String> diagnostic) throws Exception {
        if (input.indexOf(0) >= 0) throw new ApiException(400, "invalid_parameters");
        return runOneshot(launchManaged(file, sha256, diagnostic, input));
    }

    private JSONObject runOneshot(ManagedProcess child) throws Exception {
        try {
            if (!child.process.waitFor(10, TimeUnit.SECONDS))
                throw new ApiException(504, "plugin_timeout");
            child.awaitOutput(1500);
            int status = child.process.exitValue();
            if (status != 0) throw new ApiException(502, "plugin_exit_" + status);
            byte[] result = child.stdout.bytes();
            String[] parts = new String(result, StandardCharsets.UTF_8).split("\n", 2);
            if (parts.length != 2 || !parts[0].matches("[0-9]+"))
                throw new ApiException(502, "plugin_invalid_result");
            return new JSONObject().put("pid", Integer.parseInt(parts[0])).put("output", parts[1]);
        } finally {
            child.finish();
        }
    }

    synchronized JSONObject run(Map<String, String> query, byte[] code) throws Exception {
        String input = query.getOrDefault("input", "");
        if (input.indexOf(0) >= 0) throw new ApiException(400, "invalid_parameters");
        File file = File.createTempFile("plugin-", ".so", context.getCodeCacheDir());
        try {
            writeLegacyFile(file, code, query.get("sha256"));
            return runOneshot(startProcess(file.toPath(), null, input));
        } finally {
            file.delete();
        }
    }

    static final class ManagedProcess {
        final Process process;
        private final Consumer<String> diagnostic;
        final BoundedCollector stdout;
        private final BoundedCollector stderr;
        private final Thread stdoutThread, stderrThread;
        private final AtomicBoolean finished = new AtomicBoolean();

        ManagedProcess(Process process, Consumer<String> diagnostic) {
            this.process = process;
            this.diagnostic = diagnostic;
            stdout = new BoundedCollector(process.getInputStream(), MAX_STDOUT);
            stderr = new BoundedCollector(process.getErrorStream(), MAX_STDERR);
            stdoutThread = new Thread(stdout, "PhoneHW-plugin-stdout");
            stderrThread = new Thread(stderr, "PhoneHW-plugin-stderr");
            stdoutThread.setDaemon(true);
            stderrThread.setDaemon(true);
            stdoutThread.start();
            stderrThread.start();
        }

        void forceStop() { process.destroyForcibly(); }

        void awaitOutput(long timeoutMs) throws InterruptedException {
            long deadline = SystemClock.elapsedRealtime() + timeoutMs;
            joinUntil(stdoutThread, deadline);
            joinUntil(stderrThread, deadline);
        }

        private static void joinUntil(Thread thread, long deadline) throws InterruptedException {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining > 0) thread.join(remaining);
        }

        void finish() {
            if (!finished.compareAndSet(false, true)) return;
            boolean interrupted = Thread.interrupted();
            if (process.isAlive()) process.destroyForcibly();
            try { process.waitFor(500, TimeUnit.MILLISECONDS); }
            catch (InterruptedException ignored) { interrupted = true; }
            try { awaitOutput(1000); }
            catch (InterruptedException ignored) { interrupted = true; }
            if (stdoutThread.isAlive()) try { process.getInputStream().close(); }
            catch (IOException ignored) { }
            if (stderrThread.isAlive()) try { process.getErrorStream().close(); }
            catch (IOException ignored) { }
            try {
                stdoutThread.join(200);
                stderrThread.join(200);
            } catch (InterruptedException ignored) { interrupted = true; }
            String message = stderr.text();
            if (!message.isEmpty() && diagnostic != null) {
                try { diagnostic.accept(message); }
                catch (RuntimeException ignored) { Log.w(TAG, "stderr diagnostic callback failed"); }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static final class BoundedCollector implements Runnable {
        private final InputStream stream;
        private final int limit;
        private final ByteArrayOutputStream kept;
        private volatile boolean truncated;

        BoundedCollector(InputStream stream, int limit) {
            this.stream = stream;
            this.limit = limit;
            kept = new ByteArrayOutputStream(limit);
        }

        @Override public void run() {
            byte[] block = new byte[4096];
            try (InputStream in = stream) {
                for (int n; (n = in.read(block)) != -1;) {
                    int take;
                    synchronized (kept) {
                        int room = limit - kept.size();
                        take = Math.min(room, n);
                        if (take > 0) kept.write(block, 0, take);
                    }
                    if (take < n) truncated = true;
                }
            } catch (IOException ignored) { }
        }

        byte[] bytes() {
            synchronized (kept) { return kept.toByteArray(); }
        }

        String text() {
            String value = new String(bytes(), StandardCharsets.UTF_8);
            return truncated ? value + "\n[stderr truncated]" : value;
        }
    }

}
