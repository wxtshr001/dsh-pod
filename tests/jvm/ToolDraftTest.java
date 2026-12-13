package io.github.localsensorbridge;

import org.json.JSONObject;

public final class ToolDraftTest {
    private static JSONObject reference(boolean edit, String raw) throws Exception {
        String draft = ToolDraft.build("inventory", "1.2.3", 42, edit, raw);
        assert draft.endsWith("我的需求是 ");
        return new JSONObject(draft.split("\n")[2]);
    }

    public static void main(String[] args) throws Exception {
        JSONObject route = new JSONObject().put("kind", "inventory.item").put("sku", 4);
        JSONObject snapshot = new JSONObject().put("route", route).put("id", "other")
                .put("intent", "edit").put("selectedText", "USB\nCable");
        JSONObject ref = reference(false, snapshot.toString());
        assert ref.getString("intent").equals("ask");
        assert ref.getString("id").equals("inventory");
        assert ref.getJSONObject("context").getString("selectedText").equals("USB\nCable");
        JSONObject link = ref.getJSONObject("handoff");
        assert link.getString("id").equals("inventory") && link.getString("version").equals("1.2.3");
        assert link.getLong("expectedRevision") == 42 && link.getJSONObject("route").getInt("sku") == 4;
        for (String invalid : new String[]{null, "null", "{", "[]", "{}", "x".repeat(1025)}) {
            JSONObject fallback = reference(true, invalid);
            assert fallback.getString("intent").equals("edit");
            assert !fallback.has("context") && !fallback.has("handoff");
        }
        System.out.println("ToolDraft tests passed");
    }
}
