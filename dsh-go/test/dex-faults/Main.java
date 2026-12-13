package local.plugin;

import android.content.Context;
import android.os.Process;
import io.github.localsensorbridge.DexPlugin;

public final class Main implements DexPlugin {
    @Override
    public String call(Context context, String input) throws Exception {
        if ("throw".equals(input)) {
            throw new Exception("requested test exception");
        }
        if ("hang".equals(input)) {
            Thread.sleep(60_000L);
            return "finished";
        }
        if ("crash".equals(input)) {
            Process.killProcess(Process.myPid());
            return "terminated";
        }
        return input;
    }
}
