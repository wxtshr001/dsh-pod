package io.github.localsensorbridge;

import android.content.Context;

/** Settings shared by all managed tool pages in this app. */
final class ToolMenuSettings {
    private static final String PREFS = "phonehw_tool_settings";
    private static final String FLOATING_BALL = "web_tool_floating_ball";

    private ToolMenuSettings() {}

    static boolean floatingBallEnabled(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(FLOATING_BALL, true);
    }

    static void setFloatingBallEnabled(Context context, boolean enabled) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(FLOATING_BALL, enabled).apply();
    }
}
