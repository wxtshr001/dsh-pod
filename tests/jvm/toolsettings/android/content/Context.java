package android.content;

import java.util.HashMap;
import java.util.Map;

/** Shared backing store lets tests model a newly opened activity/process. */
public class Context {
    public static final int MODE_PRIVATE = 0;
    private final Map<String, Map<String, Boolean>> store;

    public Context(Map<String, Map<String, Boolean>> store) { this.store = store; }

    public SharedPreferences getSharedPreferences(String name, int mode) {
        Map<String, Boolean> values = store.computeIfAbsent(name, unused -> new HashMap<>());
        return new SharedPreferences() {
            public boolean getBoolean(String key, boolean fallback) { return values.getOrDefault(key, fallback); }
            public Editor edit() {
                return new Editor() {
                    private String key;
                    private boolean value;
                    public Editor putBoolean(String key, boolean value) {
                        this.key = key;
                        this.value = value;
                        return this;
                    }
                    public void apply() { values.put(key, value); }
                };
            }
        };
    }
}
