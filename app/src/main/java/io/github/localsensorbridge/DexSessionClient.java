package io.github.localsensorbridge;

import android.content.*;
import android.hardware.camera2.CameraManager;
import android.os.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.json.JSONObject;
import static io.github.localsensorbridge.DexSessionHost.*;

/** One connection and reply binder per foreground run. Only the WebView command arrives off-main. */
final class DexSessionClient {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Context context;
    private final BooleanSupplier active;
    private final Consumer<JSONObject> listener;
    private Run current;

    DexSessionClient(Context context, BooleanSupplier active, Consumer<JSONObject> listener) {
        this.context = context;
        this.active = active;
        this.listener = listener;
    }

    synchronized boolean busy() { return current != null; }

    synchronized String control(DexRunner dex, String action, String input, boolean camera) {
        if (input == null || input.length() > 8192 || input.getBytes(StandardCharsets.UTF_8).length > 8192)
            return "{\"error\":\"invalid_parameters\"}";
        int op = "start".equals(action) ? START : "send".equals(action) ? SEND : "stop".equals(action) ? STOP : 0;
        if (op == 0) return "{\"error\":\"invalid_parameters\"}";
        if (!active.getAsBoolean()) return "{\"error\":\"inactive\"}";
        if (op == START) {
            if (current != null) return "{\"error\":\"session_busy\"}";
            current = new Run(dex, camera);
        } else {
            if (current == null) return "{\"error\":\"no_session\"}";
            if (current.pending == STOP || op == SEND && current.pending != 0)
                return "{\"error\":\"session_busy\"}";
        }
        Run run = current;
        run.pending = op;
        main.post(() -> run.command(op, input));
        return "{\"accepted\":true,\"id\":\"" + run.id + "\"}";
    }

    synchronized void cancel() {
        if (current == null) return;
        Run run = current;
        run.silent = true;
        if (run.pending == STOP) return;
        run.pending = STOP;
        main.post(() -> run.command(STOP, ""));
    }

    private final class Run implements ServiceConnection {
        final String id = UUID.randomUUID().toString();
        final DexRunner dex;
        final boolean camera;
        boolean cameraLocked;
        final CameraSessionGate cameraGate = new CameraSessionGate();
        final Runnable timeout = () -> finish("dex_timeout");
        final Messenger replies = new Messenger(new Handler(Looper.getMainLooper(), this::reply));
        int pending;
        boolean silent, bound;
        String initial, eventError;
        Messenger service;

        Run(DexRunner dex, boolean camera) { this.dex = dex; this.camera = camera; }

        void command(int op, String input) {
            synchronized (DexSessionClient.this) {
                if (current != this || pending != op) return;
                if (op != STOP && !active.getAsBoolean()) { cancel(); return; }
                main.removeCallbacks(timeout);
                main.postDelayed(timeout, op == STOP ? 2000 : 10000);
                if (op == START) {
                    // All runs bind and finish on main. Do not re-enter another page's lock.
                    if (camera) {
                        var lock = MediaFeatures.CAMERA_LOCK;
                        if (lock.isHeldByCurrentThread() || !lock.tryLock()) { finish("camera_busy"); return; }
                        cameraLocked = true;
                    }
                    initial = input;
                    try {
                        // A graceful stop may finish after Activity.onDestroy().
                        bound = context.getApplicationContext().bindService(
                                new Intent(context, DexService.class), this, Context.BIND_AUTO_CREATE);
                    } catch (RuntimeException ignored) { bound = false; }
                    if (!bound) finish("dex_service_unavailable");
                } else if (service == null) finish(null); // stopped during bind
                else send(op, input);
            }
        }

        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            synchronized (DexSessionClient.this) {
                if (current != this || pending != START) return;
                if (!active.getAsBoolean()) { cancel(); return; }
                service = new Messenger(binder);
                send(START, initial);
            }
        }

        private void send(int op, String input) {
            Message msg = Message.obtain();
            msg.what = op;
            msg.replyTo = replies;
            msg.getData().putString("input", input);
            try {
                if (op == START) {
                    cameraGate.startDispatched();
                    dex.sendCode(service, msg);
                }
                else service.send(msg);
            } catch (Exception failure) { finish("dex_disconnected"); }
        }

        private boolean reply(Message msg) {
            synchronized (DexSessionClient.this) {
                if (current != this) return true;
                String error = msg.getData().getString("error");
                if (msg.what == EVENT && error != null) {
                    if (pending != STOP) {
                        eventError = error;
                        pending = STOP;
                        command(STOP, "");
                    }
                } else if (error != null || msg.what == STOP) {
                    if (msg.what == STOP && error == null) cameraGate.stopConfirmed();
                    finish(error != null ? error : eventError);
                }
                else if (!active.getAsBoolean()) cancel();
                else if (pending != STOP) {
                    if (msg.what == EVENT) emit("event", msg.getData().getString("output"), null);
                    else if (msg.what == pending) {
                        main.removeCallbacks(timeout);
                        pending = 0;
                        emit(msg.what == START ? "running" : "sent", null, null);
                    }
                }
                return true;
            }
        }

        @Override public void onServiceDisconnected(ComponentName name) { finish("dex_disconnected"); }
        @Override public void onBindingDied(ComponentName name) { finish("dex_disconnected"); }
        @Override public void onNullBinding(ComponentName name) { finish("dex_service_unavailable"); }

        private void finish(String error) {
            synchronized (DexSessionClient.this) {
                if (current != this) return;
                main.removeCallbacks(timeout);
                current = null;
                try {
                    if (bound) context.getApplicationContext().unbindService(this);
                } finally {
                    if (cameraLocked) {
                        if (cameraGate.mayRelease()) MediaFeatures.CAMERA_LOCK.unlock();
                        else awaitCameraRecovery();
                    }
                }
                if (!silent && active.getAsBoolean()) emit(error == null ? "stopped" : "error", null, error);
            }
        }

        // A failed or timed-out plugin cannot acknowledge onClosed. Give Camera2
        // a bounded recovery window after unbinding; availability is only a hint.
        private void awaitCameraRecovery() {
            CameraManager manager = context.getSystemService(CameraManager.class);
            final CameraManager.AvailabilityCallback callback = new CameraManager.AvailabilityCallback() {
                @Override public void onCameraUnavailable(String id) { cameraGate.unavailable(id); }
                @Override public void onCameraAvailable(String id) {
                    if (cameraGate.available(id)) releaseCameraRecovery();
                }
            };
            Runnable release = new Runnable() {
                @Override public void run() {
                    if (!cameraLocked) return;
                    cameraLocked = false;
                    try {
                        if (manager != null) manager.unregisterAvailabilityCallback(callback);
                    } finally {
                        MediaFeatures.CAMERA_LOCK.unlock();
                    }
                }
            };
            recoveryRelease = release;
            main.postDelayed(release, 2000);
            if (manager != null) {
                try { manager.registerAvailabilityCallback(callback, main); }
                catch (RuntimeException ignored) { /* Deadline still releases the lock. */ }
            }
        }

        Runnable recoveryRelease;
        private void releaseCameraRecovery() {
            if (recoveryRelease != null) {
                main.removeCallbacks(recoveryRelease);
                recoveryRelease.run();
            }
        }

        private void emit(String state, String output, String error) {
            try {
                listener.accept(new JSONObject().put("id", id).put("state", state)
                        .put("output", output).put("error", error));
            } catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
        }
    }
}
