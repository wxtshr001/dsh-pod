package io.github.localsensorbridge;

import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Optional, release-bound declarations. No script or class names are executed here. */
final class AgentContract {
    static final String ASSET = "assets/agent.json";
    static final String INDEX = "agent-index.jsonl";
    private final JSONObject spec;
    private final JSONObject routes;

    private static void check(boolean condition) throws JSONException {
        if (!condition) throw new JSONException("invalid_agent_contract");
    }

    private static String string(JSONObject object, String key, int limit) throws JSONException {
        Object value = object.get(key);
        check(value instanceof String && !((String) value).trim().isEmpty() && ((String) value).length() <= limit);
        return (String) value;
    }

    AgentContract(JSONObject spec, JSONArray actions) throws JSONException {
        this.spec = spec;
        check(Integer.valueOf(1).equals(spec.get("schema")));
        string(spec, "summary", 256);
        if (spec.has("uiWhen")) string(spec, "uiWhen", 256);
        routes = spec.has("routes") ? spec.getJSONObject("routes") : new JSONObject();
        check(routes.length() <= 16);
        for (Iterator<String> keys = routes.keys(); keys.hasNext();) {
            String name = keys.next();
            check(name.matches("[a-z][a-z0-9.-]{0,63}"));
            string(routes, name, 160);
        }
        if (spec.has("lookup")) {
            JSONObject lookup = spec.getJSONObject("lookup");
            String id = string(lookup, "id", 32);
            check(id.matches("[a-z][a-z0-9-]*") && routes.length() > 0);
            string(lookup, "description", 160);
            for (int i = 0; actions != null && i < actions.length(); i++)
                check(!id.equals(actions.getJSONObject(i).getString("id")));
        }
        if (spec.has("context")) {
            JSONObject context = spec.getJSONObject("context");
            check(string(context, "key", 64).matches("[a-zA-Z0-9_-]+"));
            if (context.has("libraryFile")) string(context, "libraryFile", 768);
            JSONArray fields = context.getJSONArray("fields");
            check(fields.length() > 0 && fields.length() <= 16);
            for (int i = 0; i < fields.length(); i++)
                check(fields.get(i) instanceof String && fields.getString(i).matches("[a-zA-Z0-9_-]{1,64}"));
        }
    }

    void describe(JSONObject info, boolean summary, boolean indexed) throws JSONException {
        info.put("description", spec.getString("summary"));
        if (spec.has("lookup")) info.getJSONArray("aiOps").put(spec.getJSONObject("lookup").getString("id"));
        if (!summary) info.put("agent", spec).put("indexed", indexed);
    }

    boolean accepts(JSONObject route) {
        return route != null && routes.has(route.optString("kind")) &&
                route.toString().getBytes(StandardCharsets.UTF_8).length <= 2048;
    }

    String contextKey() throws JSONException {
        return spec.getJSONObject("context").getString("key");
    }

    String libraryFile() {
        JSONObject context = spec.optJSONObject("context");
        return context == null ? "" : context.optString("libraryFile");
    }

    JSONObject project(String raw) throws JSONException {
        JSONObject data = raw.isEmpty() ? new JSONObject() : new JSONObject(raw);
        JSONObject out = new JSONObject();
        JSONArray fields = spec.getJSONObject("context").getJSONArray("fields");
        for (int i = 0; i < fields.length(); i++) {
            String key = fields.getString(i);
            if (data.has(key)) out.put(key, data.get(key));
        }
        check(out.toString().getBytes(StandardCharsets.UTF_8).length <= 8192);
        return out;
    }

    JSONObject lookup(Path path, String action, String query) throws Exception {
        check(spec.getJSONObject("lookup").getString("id").equals(action));
        String needle = query.trim().toLowerCase(Locale.ROOT);
        check(!needle.isEmpty() && needle.length() <= 128);
        check(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= 8 * 1024 * 1024);
        JSONArray hits = new JSONArray();
        int count = 0;
        String previous = null;
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            for (String line; (line = reader.readLine()) != null;) {
                check(line.length() <= 16384);
                JSONObject entry = new JSONObject(line);
                String text = string(entry, "text", 16384);
                int pos = text.toLowerCase(Locale.ROOT).indexOf(needle);
                if (pos < 0) continue;
                JSONObject route = entry.getJSONObject("route");
                check(accepts(route));
                String address = route.toString();
                if (address.equals(previous)) continue;
                previous = address;
                count++;
                if (hits.length() >= 5) continue;
                String title = entry.optString("title");
                int start = Math.max(0, Math.min(pos, text.length()) - 48);
                int end = Math.min(text.length(), pos + needle.length() + 48);
                hits.put(new JSONObject().put("title", title.substring(0, Math.min(title.length(), 120)))
                        .put("snippet", text.substring(start, end)).put("route", route));
            }
        }
        return new JSONObject().put("count", count).put("hits", hits);
    }
}
