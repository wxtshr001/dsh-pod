package local.plugin;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.view.Display;
import io.github.localsensorbridge.DexPlugin;
import org.json.JSONObject;

/** Version 1 reports only the current main-display mode. */
public final class Main implements DexPlugin {
    @Override
    public String call(Context context, String input) throws Exception {
        DisplayManager displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        if (displayManager == null) throw new IllegalStateException("display_service_unavailable");

        Display display = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) throw new IllegalStateException("main_display_unavailable");

        Display.Mode mode = display.getMode();
        JSONObject currentMode = new JSONObject()
                .put("modeId", mode.getModeId())
                .put("widthPx", mode.getPhysicalWidth())
                .put("heightPx", mode.getPhysicalHeight())
                .put("refreshRateHz", mode.getRefreshRate());

        return new JSONObject()
                .put("version", 1)
                .put("displayName", display.getName())
                .put("displayId", display.getDisplayId())
                .put("currentMode", currentMode)
                .toString();
    }
}
