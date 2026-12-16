package io.github.localsensorbridge;

import android.app.Service;
import android.content.Intent;
import android.os.*;
import android.os.Process;
import dalvik.system.InMemoryDexClassLoader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** One trusted call or foreground session per process. No permission isolation. */
public class DexService extends Service {
    boolean sessionSlot() { return true; }
    private boolean started;
    private DexSessionHost session;

    @Override public IBinder onBind(Intent intent) {
        return new Messenger(new Handler(Looper.getMainLooper(), request -> {
            if (request.sendingUid != Process.myUid() || request.replyTo == null) return true;
            Messenger reply = request.replyTo;
            if (DexSessionHost.handles(request)) {
                if (!sessionSlot()) {
                    send(reply, "dex_busy", null);
                    return true;
                }
                if (!started && request.what == DexSessionHost.START) {
                    started = true;
                    session = new DexSessionHost(this);
                }
                if (session != null) session.receive(request);
                else send(reply, "dex_busy", null);
                return true;
            }
            if (started) {
                send(reply, "dex_busy", null);
                return true;
            }
            started = true;
            Bundle args = request.getData();
            new Thread(() -> execute(args, reply), "phonehw-dex").start();
            return true;
        })).getBinder();
    }

    static Class<?> loadEntry(Bundle args) throws Exception {
        ClassLoader loader = new InMemoryDexClassLoader(
                ByteBuffer.wrap(args.getByteArray("code")), DexPlugin.class.getClassLoader());
        Class<?> entry = loader.loadClass(args.getString("entry"));
        return entry.getClassLoader() == loader ? entry : null;
    }

    private void execute(Bundle args, Messenger reply) {
        try {
            Class<?> entry = loadEntry(args);
            if (entry == null || !DexPlugin.class.isAssignableFrom(entry)) {
                send(reply, "dex_invalid_entry", null);
                return;
            }
            DexPlugin plugin = entry.asSubclass(DexPlugin.class).getConstructor().newInstance();
            String result = plugin.call(getApplicationContext(), args.getString("input"));
            if (result == null || result.length() > 32768 ||
                    result.getBytes(StandardCharsets.UTF_8).length > 32768) {
                send(reply, "dex_invalid_output", null);
                return;
            }
            send(reply, null, result);
        } catch (ClassNotFoundException | NoSuchMethodException e) {
            send(reply, "dex_missing_entry", null);
        } catch (Throwable failure) {
            Throwable cause = failure instanceof java.lang.reflect.InvocationTargetException &&
                    failure.getCause() != null ? failure.getCause() : failure;
            String message = cause.getMessage();
            if (message == null) message = "";
            message = message.substring(0, Math.min(180, message.length())).split("[\\r\\n]",2)[0];
            send(reply, "dex_exception", cause.getClass().getName() + " " + message);
        }
    }

    private static void send(Messenger reply, String error, String output) {
        Message msg = Message.obtain();
        Bundle data = new Bundle();
        data.putString("error", error);
        data.putString(error == null ? "output" : "detail", output);
        data.putInt("pid", Process.myPid());
        msg.setData(data);
        try { reply.send(msg); } catch (RemoteException ignored) { /* caller gone */ }
    }

    @Override public void onDestroy() {
        super.onDestroy();
        // Unbind on completion, navigation or timeout also stops plugin-created threads.
        if (android.app.Application.getProcessName().endsWith(sessionSlot() ? ":phonehw_dex" : ":phonehw_dex_call"))
            Process.killProcess(Process.myPid());
    }
}
