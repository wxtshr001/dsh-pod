package local.plugin;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.view.Display;
import io.github.localsensorbridge.DexPlugin;
import org.json.JSONArray;
import org.json.JSONObject;

/** Returns the current main-display mode and Android's supported mode list. */
public final class Main implements DexPlugin {
    @Override
    public String call(Context context, String input) throws Exception {
        DisplayManager displayManager = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        if (displayManager == null) throw new IllegalStateException("display_service_unavailable");

        Display display = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) throw new IllegalStateException("main_display_unavailable");

        Display.Mode currentMode = display.getMode();
        JSONObject result = new JSONObject()
                .put("version", 2)
                .put("displayName", display.getName())
                .put("displayId", display.getDisplayId())
                .put("currentMode", toJson(currentMode));

        JSONArray supportedModes = new JSONArray();
        for (Display.Mode mode : display.getSupportedModes()) {
            supportedModes.put(toJson(mode));
        }
        result.put("supportedModes", supportedModes);
        return result.toString();
    }

    private static JSONObject toJson(Display.Mode mode) throws Exception {
        return new JSONObject()
                .put("modeId", mode.getModeId())
                .put("widthPx", mode.getPhysicalWidth())
                .put("heightPx", mode.getPhysicalHeight())
                .put("refreshRateHz", mode.getRefreshRate());
    }
}
