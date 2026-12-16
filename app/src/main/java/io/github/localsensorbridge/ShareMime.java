package io.github.localsensorbridge;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.json.JSONArray;

final class ShareMime {
    private static final String TYPE = "[a-z0-9.+-]{1,64}";
    private static final String SUB = "[a-z0-9.+-]{1,96}";

    static String normalized(String type) {
        String s = type == null ? "" : type.split(";", 2)[0].trim().toLowerCase(Locale.ROOT);
        return s.matches(TYPE + "/" + SUB) ? s : "application/octet-stream";
    }

    static boolean valid(JSONArray patterns) {
        if (patterns == null || patterns.length() == 0 || patterns.length() > 16) return false;
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < patterns.length(); i++) {
            if (!(patterns.opt(i) instanceof String p) ||
                    !(p.equals("*/*") || p.matches(TYPE + "/(" + SUB + "|\\*)")) ||
                    !seen.add(p)) return false;
        }
        return true;
    }

    static boolean accepts(JSONArray patterns, List<String> types) {
        if (!valid(patterns) || types.isEmpty()) return false;
        for (String type : types) {
            String t = normalized(type);
            boolean accepted = false;
            for (int i = 0; i < patterns.length(); i++) {
                String p = patterns.optString(i);
                accepted |= p.equals("*/*") || p.equals(t) ||
                        p.endsWith("/*") && t.startsWith(p.substring(0, p.length() - 1));
            }
            if (!accepted) return false;
        }
        return true;
    }
}
