package io.github.localsensorbridge;

import android.content.Context;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;

final class SensorServer implements AutoCloseable {
    static { System.loadLibrary("phonehw_host"); }
    private static native long connectPool(int peer, int mode);
    private static native byte[] command(long session);
    private static native boolean emit(long session, int kind, int status, byte[] data,
                                       int offset, int size, long timestamp);
    private static native void disconnect(long session);
    static native java.nio.ByteBuffer mapPcm(int fd);
    static native void unmapPcm(java.nio.ByteBuffer buffer);
    private final LocalServerSocket listener;
    private volatile boolean closed;
    private final Thread acceptor;
    private final byte[] authorization;
    private final PhoneSensors sensors;
    private final DeviceFeatures device;
    private final PeripheralFeatures peripherals;
    private final MediaFeatures media;
    private final ComputeFeatures compute;
    private final PluginRunner plugins;
    private final Context app;
    private final boolean pagesOnly;
    private final Set<LocalSocket> clients = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 12, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), task -> new Thread(task, "phonehw-request"));
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1,
            task -> new Thread(task, "phonehw-deadlines"));

    SensorServer(Context context, String token, boolean enablePlugins) throws IOException {
        this(context, token, enablePlugins, false);
    }

    SensorServer(Context context, String token, boolean enablePlugins, boolean pagesOnly) throws IOException {
        this.pagesOnly = pagesOnly;
        app = context.getApplicationContext();
        sensors = new PhoneSensors(context);
        device = new DeviceFeatures(context);
        peripherals = new PeripheralFeatures(context);
        media = new MediaFeatures(context);
        compute = new ComputeFeatures(context);
        plugins = enablePlugins ? new PluginRunner(context) : null;
        deadlines.setRemoveOnCancelPolicy(true);
        authorization = token.substring(16).getBytes(StandardCharsets.US_ASCII);
        try {
            listener = new LocalServerSocket("phonehw." + token.substring(0, 16));
        } catch (IOException error) {
            device.close();
            throw error;
        }
        acceptor = new Thread(this::accept, "phonehw-ipc");
        acceptor.start();
    }

    private void accept() {
        while (!closed) {
            try {
                LocalSocket client = listener.accept();
                clients.add(client);
                try {
                    workers.execute(() -> serve(client));
                } catch (RejectedExecutionException full) {
                    clients.remove(client);
                    closeSocket(client);
                }
            } catch (IOException stopped) {
                return;
            }
        }
    }

    private void serve(LocalSocket client) {
        try (client) {
            client.setSoTimeout(4000);
            var deadline = deadlines.schedule(() -> closeSocket(client), 335, TimeUnit.SECONDS);
            try {
                handle(client, authorization, this::dispatch);
            } finally {
                deadline.cancel(false);
            }
        } catch (IOException | RejectedExecutionException ignored) {
            // A client can disconnect mid-stream or stop reading while the bridge shuts down.
        } finally {
            clients.remove(client);
        }
    }

    interface Handler {
        void dispatch(byte[] request, Response response) throws IOException;
    }

    static void handle(LocalSocket client, byte[] authorization, Handler handler) throws IOException {
        if (client.getPeerCredentials().getUid() != Process.myUid()) return;
        DataInputStream in = new DataInputStream(client.getInputStream());
        if (in.readInt() != 0x50485733) return; // PHW3
        int mode = in.readUnsignedByte();
        byte[] proof = new byte[authorization.length];
        in.readFully(proof);
        if (mode > 2 || !MessageDigest.isEqual(authorization, proof)) return;
        try (ParcelFileDescriptor peer = ParcelFileDescriptor.dup(client.getFileDescriptor())) {
            long session = connectPool(peer.getFd(), mode);
            if (session == 0) return;
            try {
                byte[] request = command(session);
                if (request != null) handler.dispatch(request, new Response(session, mode));
            } finally {
                disconnect(session);
            }
        }
    }

    private void dispatch(byte[] request, Response response) throws IOException {
        try {
            String method = request[0] == 0 ? "GET" : "POST";
            int length = ((request[1] & 255) << 8) | (request[2] & 255);
            String[] target = new String(request, 3, length, StandardCharsets.US_ASCII).split("\\?", 2);
            byte[] body = Arrays.copyOfRange(request, 3 + length, request.length);
            String path = target[0];
            Map<String, String> query = target.length > 1 ? parseQuery(target[1]) : Map.of();
            handleRoute(method, path, query, body, response);
            response.finish();
        } catch (ApiException error) {
            response.error(error.status, error.getMessage());
        } catch (PhoneSensors.Failure failure) {
            response.error(503, failure.code);
        } catch (IllegalArgumentException | JSONException error) {
            response.error(400, "invalid_parameters");
        } catch (SecurityException error) {
            response.error(403, "android_permission_required");
        } catch (IOException error) {
            response.error(503, "device_io_failed");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception error) {
            Log.w("PhoneHw", "A hardware operation failed", error);
            response.error(503, "operation_failed");
        }
    }

    interface Probe<T> {
        T get() throws Exception;
    }

    static <T> T probe(JSONArray errors, String code, T fallback, Probe<T> action) {
        try {
            return action.get();
        } catch (Exception | LinkageError ignored) {
            for (int i = 0; i < errors.length(); i++) {
                if (code.equals(errors.optString(i))) return fallback;
            }
            errors.put(code);
            return fallback;
        }
    }

    private void handleRoute(String method, String path, Map<String, String> query, byte[] body,
                             Response response) throws Exception {
        if (pagesOnly && !("POST".equals(method) && "/v1/ui/open".equals(path)))
            throw new ApiException(403, "page_session_only");
        switch (method + " " + path) {
            case "POST /v1/ui/open" -> response.json(PluginPage.open(app, body, plugins, pagesOnly));
            case "POST /v1/plugin/run" -> {
                if (plugins == null) throw new ApiException(403, "plugins_disabled");
                response.json(plugins.run(query, body));
            }
            case "GET /v1/capabilities" -> {
                JSONArray errors = new JSONArray();
                JSONObject result = probe(errors, "phone_sensors_probe_failed",
                        new JSONObject().put("cameras", new JSONArray()).put("microphone", false),
                        () -> sensors.capabilities(errors))
                        .put("api_version", 1)
                        .put("plugins_enabled", plugins != null)
                        .put("device", probe(errors, "device_probe_failed", new JSONObject(),
                                () -> device.capabilities(errors)))
                        .put("peripherals", probe(errors, "peripherals_probe_failed", new JSONObject(),
                                () -> peripherals.capabilities(errors)))
                        .put("media", probe(errors, "media_probe_failed", new JSONObject(),
                                () -> media.capabilities(errors)))
                        .put("compute", probe(errors, "compute_probe_failed", new JSONObject(),
                                () -> compute.capabilities(errors)));
                if (errors.length() > 0) result.put("probe_errors", errors);
                response.json(result);
            }
            case "POST /v1/camera/photo" -> {
                String facing = query.getOrDefault("facing", "back");
                if (!facing.equals("front") && !facing.equals("back")) throw new ApiException(400, "invalid_facing");
                Lock lock = MediaFeatures.CAMERA_LOCK;
                if (!lock.tryLock()) throw new ApiException(409, "camera_busy");
                try {
                    response.bytes("image/jpeg", sensors.photo(facing.equals("front")));
                } finally {
                    lock.unlock();
                }
            }
            case "POST /v1/microphone/record" -> {
                String seconds = query.getOrDefault("seconds", "3");
                if (!seconds.matches("[1-5]")) throw new ApiException(400, "invalid_duration");
                Lock lock = MediaFeatures.MICROPHONE_LOCK;
                if (!lock.tryLock()) throw new ApiException(409, "microphone_busy");
                try {
                    response.bytes("audio/wav", sensors.record(Integer.parseInt(seconds)));
                } finally {
                    lock.unlock();
                }
            }
            default -> {
                if (!device.handle(method, path, query, body, response)
                        && !peripherals.handle(method, path, query, body, response)
                        && !media.handle(method, path, query, body, response)
                        && !compute.handle(method, path, query, body, response)) {
                    throw new ApiException(404, "not_found");
                }
            }
        }
    }

    private static Map<String, String> parseQuery(String query) throws IOException, ApiException {
        Map<String, String> values = new LinkedHashMap<>();
        if (!query.isEmpty()) {
            for (String param : query.split("&", -1)) {
                String[] item = param.split("=", 2);
                if (item.length != 2) throw new ApiException(400, "invalid_query");
                String key = URLDecoder.decode(item[0], "UTF-8");
                String value = URLDecoder.decode(item[1], "UTF-8");
                if (key.isEmpty() || values.putIfAbsent(key, value) != null) {
                    throw new ApiException(400, "invalid_query");
                }
            }
        }
        return values;
    }

    @Override
    public void close() {
        closed = true;
        try {
            Os.shutdown(listener.getFileDescriptor(), OsConstants.SHUT_RDWR);
        } catch (ErrnoException ignored) {
        }
        try {
            listener.close();
        } catch (IOException ignored) {
        }
        workers.shutdownNow();
        clients.forEach(SensorServer::closeSocket);
        deadlines.shutdownNow();
        device.close();
    }

    private static void closeSocket(LocalSocket client) {
        try {
            client.shutdownOutput();
        } catch (IOException ignored) {
        }
        try {
            client.close();
        } catch (IOException ignored) {
        }
    }

    @FunctionalInterface
    interface StreamWriter {
        void write(OutputStream output) throws Exception;
    }

    static final class ApiException extends Exception {
        final int status;

        ApiException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    interface PacketSink {
        void send(byte[] data, int length, long timestampNs) throws IOException;
    }

    interface PacketWriter {
        void write(PacketSink sink) throws Exception;
    }

    static final class Response extends OutputStream {
        // Must match wire.h. The terminal record is explicit even for empty streams.
        private static final int BYTES = 1, META = 2, PACKET = 3, END = 4, ERROR = 5;
        private final long session;
        private final int capacity;

        Response(long session, int mode) {
            this.session = session;
            capacity = mode == 0 ? 65536 : 4194304;
        }

        private void send(int kind, int status, byte[] bytes, int offset, int size, long timestamp)
                throws IOException {
            if (!emit(session, kind, status, bytes, offset, size, timestamp)) {
                throw new IOException("Shared buffer unavailable or reader disconnected");
            }
        }

        @Override public void write(int b) throws IOException {
            write(new byte[]{(byte)b});
        }

        @Override public void write(byte[] data, int offset, int length) throws IOException {
            while (length > 0) {
                int size = Math.min(capacity, length);
                send(BYTES, 200, data, offset, size, 0);
                offset += size;
                length -= size;
            }
        }

        void json(JSONObject body) throws IOException {
            bytes("application/json", body.toString().getBytes(StandardCharsets.UTF_8));
        }

        void bytes(String mime, byte[] body) throws IOException {
            write(body);
        }

        void stream(String mime, StreamWriter writer) throws Exception {
            writer.write(this);
        }

        void packets(String mime, JSONObject metadata, PacketWriter writer) throws Exception {
            byte[] info = metadata.put("mime", mime).toString().getBytes(StandardCharsets.UTF_8);
            send(META, 200, info, 0, info.length, 0);
            writer.write((data, length, timestamp) -> send(PACKET, 200, data, 0, length, timestamp));
        }

        void finish() throws IOException {
            send(END, 200, new byte[0], 0, 0, 0);
        }

        private void error(int status, String code) throws IOException {
            byte[] detail = ("{\"error\":" + JSONObject.quote(code) + "}").getBytes(StandardCharsets.UTF_8);
            send(ERROR, status, detail, 0, detail.length, 0);
        }
    }
}


