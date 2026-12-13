package io.github.localsensorbridge;

import android.content.Context;
import java.util.HashMap;
import java.util.Map;

public final class ToolMenuSettingsTest {
    public static void main(String[] args) {
        Map<String, Map<String, Boolean>> store = new HashMap<>();
        Context first = new Context(store);
        assert ToolMenuSettings.floatingBallEnabled(first);
        ToolMenuSettings.setFloatingBallEnabled(first, false);
        Context reopened = new Context(store);
        assert !ToolMenuSettings.floatingBallEnabled(reopened);
        ToolMenuSettings.setFloatingBallEnabled(reopened, true);
        assert ToolMenuSettings.floatingBallEnabled(new Context(store));
        System.out.println("Tool menu settings tests passed");
    }
}
