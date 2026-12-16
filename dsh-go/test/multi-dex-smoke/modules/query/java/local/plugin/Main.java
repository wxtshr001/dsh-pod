package local.plugin;

import android.content.Context;
import android.os.Process;
import io.github.localsensorbridge.DexPlugin;

public final class Main implements DexPlugin {
    @Override public String call(Context context, String input) {
        return "{\"module\":\"query\",\"pid\":" + Process.myPid() + "}";
    }
}
