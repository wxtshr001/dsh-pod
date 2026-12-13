package io.github.localsensorbridge;

import android.content.Context;
import android.os.*;
import java.nio.charset.StandardCharsets;

/** DexService owns a single run per private process. Its main looper stays available for Android callbacks. */
final class DexSessionHost {
    static final int START = 1, SEND = 2, STOP = 3, EVENT = 4;
    private final Context context;
    private final Handler worker;
    private Messenger owner;
    private volatile boolean closing;
    private DexSession plugin;

    DexSessionHost(Context context) {
        this.context = context.getApplicationContext();
        HandlerThread thread = new HandlerThread("phonehw-dex-session");
        thread.start();
        worker = new Handler(thread.getLooper());
    }

    static boolean handles(Message msg) { return msg.what >= START && msg.what <= STOP; }

    // DexService checks the UID. Only the original reply binder can control this run.
    void receive(Message msg) {
        int op = msg.what;
        if (op == START && owner == null) owner = msg.replyTo;
        else if (op == START || !msg.replyTo.equals(owner) || closing) {
            reply(msg.replyTo, op, "dex_busy", null);
            return;
        }
        if (op == STOP) closing = true;
        Bundle args = msg.getData();
        worker.post(() -> execute(op, args));
    }

    private void execute(int op, Bundle args) {
        if (op == STOP) { finish(null); return; }
        if (closing) return;
        try {
            String input = args.getString("input");
            if (op == START) {
                Class<?> entry = DexService.loadEntry(args);
                if (entry == null || !DexSession.class.isAssignableFrom(entry)) {
                    finish("dex_invalid_entry");
                    return;
                }
                plugin = entry.asSubclass(DexSession.class).getConstructor().newInstance();
                plugin.start(context, input, this::emit);
            } else plugin.send(input);
            if (!closing) reply(owner, op, null, null);
        } catch (Throwable failure) {
            finish("dex_exception");
        }
    }

    private void emit(String output) {
        if (closing) return;
        if (output == null || output.length() > 32768 || output.getBytes(StandardCharsets.UTF_8).length > 32768) {
            // An unsolicited event can arrive when no command timer is armed.
            // Let the client issue a timed STOP instead of waiting for plugin cleanup here.
            reply(owner, EVENT, "dex_invalid_output", null);
        } else reply(owner, EVENT, null, output);
    }

    private void finish(String error) {
        closing = true;
        try { if (plugin != null) plugin.stop(); }
        catch (Throwable failure) { if (error == null) error = "dex_exception"; }
        worker.getLooper().quit();
        reply(owner, STOP, error, null);
    }

    private static void reply(Messenger target, int op, String error, String output) {
        Message message = Message.obtain();
        message.what = op;
        if (error != null) message.getData().putString("error", error);
        if (output != null) message.getData().putString("output", output);
        try { target.send(message); }
        catch (RemoteException ignored) { /* Unbinding destroys the private process. */ }
    }
}
