package local.plugin;

import android.content.Context;
import io.github.localsensorbridge.DexPlugin;

public final class Main implements DexPlugin {
    @Override
    public String call(Context context, String input) throws Exception {
        return input == null ? "" : input;
    }
}
