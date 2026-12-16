package local.plugin;

import android.content.Context;
import android.os.Process;
import android.os.SystemClock;
import io.github.localsensorbridge.DexSession;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public final class Main implements DexSession {
    private ScheduledExecutorService timer;

    @Override public void start(Context context, String input, Consumer<String> emit) {
        AtomicInteger ticks = new AtomicInteger();
        timer = Executors.newSingleThreadScheduledExecutor();
        timer.scheduleAtFixedRate(new Runnable() {
            @Override public void run() {
                emit.accept("{\"pid\":" + Process.myPid() + ",\"tick\":" + ticks.incrementAndGet() + ",\"t\":" + SystemClock.elapsedRealtime() + "}");
            }
        }, 0, 250, TimeUnit.MILLISECONDS);
    }

    @Override public void send(String input) {}

    @Override public void stop() {
        if (timer != null) timer.shutdownNow();
    }
}
