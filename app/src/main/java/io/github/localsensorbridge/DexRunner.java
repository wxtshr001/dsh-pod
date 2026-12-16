package io.github.localsensorbridge;

import android.content.*;
import android.os.*;
import android.util.Base64;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.function.Consumer;
import org.json.JSONObject;
import io.github.localsensorbridge.SensorServer.ApiException;

/** Validated DEX shared by one-shot calls and foreground session startup. */
final class DexRunner {
    private final byte[] code;
    private final String entry;

    private final Class<? extends DexService> slot;

    DexRunner(JSONObject spec, byte[] managed) throws Exception {
        this(spec, managed, false);
    }

    DexRunner(JSONObject spec, byte[] managed, boolean parallel) throws Exception {
        slot = parallel ? DexCallService.class : DexService.class;
        entry = spec.getString("entry");
        if (spec.getInt("abi") != 1 || entry.length() > 200 ||
                !entry.matches("[a-zA-Z_$][a-zA-Z0-9_$]*(\\.[a-zA-Z_$][a-zA-Z0-9_$]*)*"))
            throw new ApiException(400, "invalid_dex_spec");
        if (managed == null) {
            String encoded = spec.getString("base64");
            if (encoded.length() > 128 * 1024) throw new ApiException(400, "dex_too_large");
            code = Base64.decode(encoded, Base64.NO_WRAP);
        } else code = managed;
        if (code.length > 96 * 1024) throw new ApiException(400, "dex_too_large");
        if (code.length < 112 || code[0]!='d' || code[1]!='e' || code[2]!='x' ||
                code[3]!='\n' || code[7]!=0 ||
                ByteBuffer.wrap(code).order(ByteOrder.LITTLE_ENDIAN).getInt(32)!=code.length)
            throw new ApiException(400, "invalid_dex");
        String digest = String.format("%064x", new java.math.BigInteger(1,
                MessageDigest.getInstance("SHA-256").digest(code)));
        if (!digest.equals(spec.getString("sha256")))
            throw new ApiException(400, "plugin_digest_mismatch");
    }

    void sendCode(Messenger service, Message message) throws RemoteException {
        message.getData().putByteArray("code", code);
        message.getData().putString("entry", entry);
        service.send(message);
    }

    // Headless requests arrive on a server worker. Binding stays on the main looper.
    JSONObject invoke(Context context, String input) throws Exception {
        java.util.concurrent.CompletableFuture<JSONObject> reply = new java.util.concurrent.CompletableFuture<>();
        Handler main = new Handler(Looper.getMainLooper());
        Call call = new Call(context.getApplicationContext(),input,reply::complete);
        main.post(call::start);
        try {
            return reply.get(12, java.util.concurrent.TimeUnit.SECONDS);
        } finally { main.post(call::cancel); }
    }

    // All connection state, including cancellation and timers, lives on the main thread.
    final class Call implements ServiceConnection {
        private final Handler main = new Handler(Looper.getMainLooper());
        private final Runnable timeout = () -> finish("dex_timeout", null);
        private final Context context;
        private final String input;
        private Consumer<JSONObject> callback;
        private boolean bound;

        Call(Context context, String input, Consumer<JSONObject> callback) {
            this.context = context;
            this.input = input;
            this.callback = callback;
        }

        void start() {
            try {
                bound = context.bindService(new Intent(context, slot), this, Context.BIND_AUTO_CREATE);
                if (bound) main.postDelayed(timeout, 10000);
                else finish("dex_service_unavailable", null);
            } catch (RuntimeException failure) {
                finish("dex_service_unavailable", null);
            }
        }

        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            if (callback == null) return;
            Message msg = Message.obtain();
            msg.getData().putString("input", input);
            msg.replyTo = new Messenger(new Handler(Looper.getMainLooper(), reply -> {
                Bundle result = reply.getData();
                finish(result.getString("error"), result);
                return true;
            }));
            try { sendCode(new Messenger(service), msg); }
            catch (RemoteException failure) { finish("dex_disconnected", null); }
        }

        @Override public void onServiceDisconnected(ComponentName name) { finish("dex_disconnected", null); }
        @Override public void onBindingDied(ComponentName name) { finish("dex_disconnected", null); }
        @Override public void onNullBinding(ComponentName name) { finish("dex_service_unavailable", null); }

        void cancel() { finish(null, null); }

        private void finish(String error, Bundle result) {
            if (callback == null) return;
            Consumer<JSONObject> done = callback;
            callback = null;
            main.removeCallbacks(timeout);
            if (bound) context.unbindService(this);
            if (error == null && result == null) return;
            JSONObject out = new JSONObject();
            try {
                if (error != null) {
                    out.put("error", error);
                    if (result != null) out.put("detail", result.getString("detail"));
                }
                else out.put("output", result.getString("output")).put("pid", result.getInt("pid"));
            } catch (org.json.JSONException impossible) { throw new AssertionError(impossible); }
            android.util.Log.i("PhoneHwDex", error == null ? "ok pid=" + result.getInt("pid") : error);
            done.accept(out);
        }
    }
}
