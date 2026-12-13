package io.github.localsensorbridge;

import android.annotation.SuppressLint;
import android.media.*;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.Os;
import android.util.Log;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.json.JSONObject;

/** One worker owns the recorder, socket and child. Only one PCM block can be borrowed. */
final class NativeSession {
    private static final String TAG = "PhoneHwSession";
    private static final int SAMPLES = 1024, RATE = 16000;
    private static final int TIMEOUT_MS = 1500;
    private static final String[] EVENTS = {"create","start","event","pause","resume","stop","destroy","pcm","tick"};
    private static final class Command {
        final String action, payload;
        Command(String action, String payload) { this.action = action; this.payload = payload; }
    }
    final String id = UUID.randomUUID().toString();
    private final String source;
    private final Consumer<JSONObject> listener;
    private final ArrayBlockingQueue<Command> controls = new ArrayBlockingQueue<>(8);
    private volatile boolean closing;
    private volatile boolean stopRequested;
    private volatile long cancelRequestedAt;
    private final AtomicBoolean cancelReleaseLogged = new AtomicBoolean();
    private boolean paused;
    private int pid;
    private long frames, dropped, latency;
    private volatile DataInputStream in;
    private volatile DataOutputStream out;
    private volatile LocalSocket socket;
    private volatile PluginRunner.ManagedProcess managedChild;
    private volatile Thread worker;
    private AudioRecord recorder;
    private final short[] block = new short[SAMPLES];
    private int filled;
    private long next;
    private long requestStarted;

    NativeSession(String source, Consumer<JSONObject> listener) {
        this.source = source;
        this.listener = listener;
    }

    void start(PluginRunner runner, Path file, String sha256, Consumer<String> diagnostic) {
        Thread thread = new Thread(() -> run(runner, file, sha256, diagnostic), "PhoneHW-session");
        worker = thread;
        thread.start();
    }

    void cancel() {
        if (closing) return;
        cancelRequestedAt = SystemClock.elapsedRealtime();
        closing = true;
        stopRequested = true;
        controls.clear();
        controls.offer(new Command("stop", ""));
        closeSocket();
        PluginRunner.ManagedProcess running = managedChild;
        if (running != null) running.forceStop();
        Thread thread = worker;
        if (thread != null && thread != Thread.currentThread()) thread.interrupt();
    }

    /** Request the protocol stop/destroy sequence on the session worker. */
    void stop() {
        if (closing || stopRequested) return;
        stopRequested = true;
        controls.clear();
        controls.offer(new Command("stop", ""));
    }

    boolean offer(String action, String payload) {
        return !closing && !stopRequested && controls.offer(new Command(action, payload));
    }

    private LocalSocket connect(Process process) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 2000;
        while (!closing && process.isAlive() && SystemClock.elapsedRealtime() < deadline) {
            LocalSocket socket = new LocalSocket();
            this.socket = socket;
            try {
                if (closing) throw new IOException("cancelled");
                socket.connect(new LocalSocketAddress(id, LocalSocketAddress.Namespace.ABSTRACT));
                if (closing) throw new IOException("cancelled");
                return socket;
            } catch (IOException retry) {
                if (this.socket == socket) this.socket = null;
                try { socket.close(); } catch (IOException ignored) { }
                if (closing) throw retry;
                Thread.sleep(15);
            }
        }
        throw new IOException("connect");
    }

    private void run(PluginRunner runner, Path file, String sha256, Consumer<String> diagnostic) {
        String error = null;
        try {
            if (closing) throw new InterruptedIOException("cancelled");
            managedChild = runner.launchManaged(file, sha256, diagnostic, "--session", id);
            Process child = managedChild.process;
            if (closing) throw new InterruptedIOException("cancelled");
            LocalSocket connected = connect(child);
            try (LocalSocket activeSocket = connected) {
                if (closing) throw new InterruptedIOException("cancelled");
                activeSocket.setSoTimeout(TIMEOUT_MS);
                requestStarted = SystemClock.elapsedRealtime();
                if (activeSocket.getPeerCredentials().getUid() != android.os.Process.myUid())
                    throw new IOException("peer");
                pid = activeSocket.getPeerCredentials().getPid();
                in = new DataInputStream(activeSocket.getInputStream());
                out = new DataOutputStream(new BufferedOutputStream(activeSocket.getOutputStream()));
                if (in.readUnsignedByte() != 'S') throw new IOException("handshake");
                FileDescriptor[] fds = activeSocket.getAncillaryFileDescriptors();
                if (fds == null) throw new IOException("missing_pcm");
                ByteBuffer buffer;
                try {
                    if (fds.length != 1) throw new IOException("invalid_pcm");
                    try (ParcelFileDescriptor copy = ParcelFileDescriptor.dup(fds[0])) {
                        buffer = SensorServer.mapPcm(copy.getFd());
                    }
                } finally {
                    for (FileDescriptor fd : fds) Os.close(fd);
                }
                if (buffer == null) throw new IOException("pcm_map");
                try { loop(buffer.order(ByteOrder.nativeOrder()).asShortBuffer(), child); }
                finally { SensorServer.unmapPcm(buffer); }
            }
        } catch (Exception e) {
            if (!closing) {
                error = e instanceof SecurityException ? "microphone_denied" :
                        "microphone_busy".equals(e.getMessage()) ? "microphone_busy" :
                        e instanceof java.net.SocketTimeoutException || requestStarted != 0 &&
                                SystemClock.elapsedRealtime() - requestStarted >= TIMEOUT_MS
                                ? "session_timeout" : "session_failed";
                Log.w(TAG, error + " pid=" + pid);
            }
        } finally {
            closing = true;
            closeSocket();
            try { releaseMic(); }
            catch (RuntimeException ignored) { Log.w(TAG, "microphone release failed pid=" + pid); }
            PluginRunner.ManagedProcess running = managedChild;
            if (running != null && running.process.isAlive()) running.forceStop();
            if (running != null) running.finish();
            logCancelRelease();
            emit(error == null ? "stopped" : "error", "", error);
        }
    }

    private void closeSocket() {
        LocalSocket activeSocket = socket;
        if (activeSocket == null) return;
        try { activeSocket.shutdownInput(); } catch (IOException ignored) { }
        try { activeSocket.shutdownOutput(); } catch (IOException ignored) { }
        try { activeSocket.close(); } catch (IOException ignored) { }
    }

    private String call(String action, String payload) throws IOException {
        return call(action, payload, SystemClock.elapsedRealtime() + TIMEOUT_MS);
    }

    private String call(String action, String payload, long deadline) throws IOException {
        requestStarted = SystemClock.elapsedRealtime();
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        out.writeInt(java.util.Arrays.asList(EVENTS).indexOf(action));
        out.writeInt(bytes.length);
        out.write(bytes);
        out.flush();
        int n = readIntUntil(deadline);
        if (n < 0 || n > 4095) throw new IOException("invalid_result");
        byte[] result = new byte[n];
        readFullyUntil(result, deadline);
        requestStarted = 0;
        return new String(result, StandardCharsets.UTF_8);
    }

    private int readIntUntil(long deadline) throws IOException {
        byte[] bytes = new byte[4];
        readFullyUntil(bytes, deadline);
        return (bytes[0] & 255) << 24 | (bytes[1] & 255) << 16 |
                (bytes[2] & 255) << 8 | bytes[3] & 255;
    }

    private void readFullyUntil(byte[] bytes, long deadline) throws IOException {
        int offset = 0;
        while (offset < bytes.length) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) throw new java.net.SocketTimeoutException("session_timeout");
            LocalSocket activeSocket = socket;
            if (activeSocket != null)
                activeSocket.setSoTimeout((int)Math.min(Integer.MAX_VALUE, Math.max(1, remaining)));
            int n = in.read(bytes, offset, bytes.length - offset);
            if (n < 0) throw new EOFException();
            if (n > 0) offset += n;
        }
    }

    private void loop(ShortBuffer pcm, Process child) throws Exception {
        call("create", source);
        String initial = call("start", source);
        if (!closing) {
            beginInput();
            emit("running", initial, null);
        }
        while (!closing) {
            if (!child.isAlive()) throw new IOException("session_exit");
            long now = SystemClock.elapsedRealtime();
            long wait = paused ? 200 : recorder != null ? 5 : Math.max(0, next - now);
            Command c = controls.poll(wait, TimeUnit.MILLISECONDS);
            if (closing) break;
            if (stopRequested || c != null && c.action.equals("stop")) break;
            if (c != null) {
                if (c.action.equals("pause") && !paused) {
                    releaseMic();
                    if (usesMic()) {
                        java.util.Arrays.fill(block, (short)0);
                        java.util.Arrays.fill(spare, (short)0);
                        pcm.clear();
                        pcm.put(block);
                    }
                    paused = true;
                } else if (c.action.equals("resume") && paused) {
                    beginInput();
                    paused = false;
                } else if (!c.action.equals("event")) continue;
                emit(paused ? "paused" : "running", call(c.action, c.payload), null);
            }
            if (paused || closing) continue;
            now = SystemClock.elapsedRealtime();
            boolean audio = !source.equals("none");
            if (recorder != null) {
                int n = recorder.read(block, filled, SAMPLES - filled, AudioRecord.READ_NON_BLOCKING);
                if (n < 0) throw new IOException("record_failed");
                filled += n;
                if (filled < SAMPLES) continue;
                filled = 0;
                // Catch up to live input. Drain at most one recorder buffer per iteration.
                for (int k = 0; k < 16; k++) {
                    n = recorder.read(spare, 0, SAMPLES, AudioRecord.READ_NON_BLOCKING);
                    if (n < 0) throw new IOException("record_failed");
                    if (n != SAMPLES) { filled = n; break; }
                    System.arraycopy(spare, 0, block, 0, SAMPLES);
                    dropped++;
                }
            } else {
                if (now < next) continue;
                long period = audio ? 64 : 100;
                long skipped = (now - next) / period;
                dropped += skipped;
                next += (1 + skipped) * period;
            }
            if (audio) {
                pcm.clear();
                pcm.put(block);
                if (filled > 0) System.arraycopy(spare, 0, block, 0, filled);
            }
            String result = call(audio ? "pcm" : "tick", "");
            latency = SystemClock.elapsedRealtime() - now;
            frames++;
            emit("running", result, null);
        }
        releaseMic();
        if (!closing) {
            long deadline = SystemClock.elapsedRealtime() + 2L * TIMEOUT_MS;
            callUntil("stop", "", deadline);
            callUntil("destroy", "", deadline);
        }
    }

    private String callUntil(String action, String payload, long deadline) throws IOException {
        return call(action, payload, deadline);
    }

    private final short[] spare = new short[SAMPLES];

    @SuppressLint("MissingPermission") // Checked by PluginPage on start and resume.
    private void beginInput() throws IOException {
        if (closing) throw new InterruptedIOException("cancelled");
        next = SystemClock.elapsedRealtime();
        filled = 0;
        if (source.equals("tone")) {
            for (int i = 0; i < SAMPLES; i++)
                block[i] = (short)(12000 * Math.sin(2 * Math.PI * i * 1000 / RATE));
        }
        if (!source.equals("mic")) return;
        boolean locked;
        try {
            locked = MediaFeatures.MICROPHONE_LOCK.tryLock(200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("cancelled");
        }
        if (!locked) {
            if (closing) throw new InterruptedIOException("cancelled");
            throw new IOException("microphone_busy");
        }
        try {
            if (closing) throw new InterruptedIOException("cancelled");
            int size = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (size <= 0) throw new IOException("record_unsupported");
            if (closing) throw new InterruptedIOException("cancelled");
            recorder = new AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(size, 32 * SAMPLES));
            if (closing) throw new InterruptedIOException("cancelled");
            recorder.startRecording();
            if (closing) throw new InterruptedIOException("cancelled");
            if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                throw new IOException("record_start");
            Log.i(TAG, "mic started pid=" + pid);
        } catch (Exception e) {
            releaseMic();
            throw e;
        }
    }

    boolean usesMic() { return source.equals("mic"); }

    private void releaseMic() {
        if (!MediaFeatures.MICROPHONE_LOCK.isHeldByCurrentThread()) {
            logCancelRelease();
            return;
        }
        try {
            if (recorder != null) recorder.release();
        } finally {
            recorder = null;
            MediaFeatures.MICROPHONE_LOCK.unlock();
            Log.i(TAG, "mic released pid=" + pid);
            logCancelRelease();
        }
    }

    private void logCancelRelease() {
        long requested = cancelRequestedAt;
        if (requested != 0 && cancelReleaseLogged.compareAndSet(false, true))
            Log.i(TAG, "cancel released pid=" + pid + " elapsedMs=" +
                    (SystemClock.elapsedRealtime() - requested));
    }

    private void emit(String state, String output, String error) {
        if (!state.equals("running") || frames % 30 == 0)
            Log.i(TAG, state + " pid=" + pid + " frames=" + frames + " dropped=" + dropped + " latencyMs=" + latency);
        try {
            listener.accept(new JSONObject().put("id", id).put("state", state).put("pid", pid)
                    .put("frames", frames).put("dropped", dropped).put("latencyMs", latency)
                    .put("output", output.isEmpty() ? null : output).put("error", error));
        } catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
    }
}
