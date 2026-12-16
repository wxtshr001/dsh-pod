package local.plugin;

import android.content.Context;
import android.os.Process;
import android.os.SystemClock;
import io.github.localsensorbridge.DexPlugin;

public final class Main implements DexPlugin {
    @Override public String call(Context context, String input) {
        long start = SystemClock.elapsedRealtime();
        SystemClock.sleep(1800);
        long end = SystemClock.elapsedRealtime();
        return "{\"module\":\"query\",\"pid\":" + Process.myPid() + ",\"start\":" + start + ",\"end\":" + end + "}";
    }
}
