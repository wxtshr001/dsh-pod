package io.github.localsensorbridge;

import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

// Run with assertions enabled and a generated EPUB fixture index.
public final class AgentContractTest {
    public static void main(String[] args) throws Exception {
        JSONObject spec = new JSONObject(Files.readString(Path.of(args[0])));
        AgentContract reader = new AgentContract(spec, null);
        JSONObject found = reader.lookup(Path.of(args[1]), "search", "玻璃瓶");
        assert found.getInt("count") > 0;
        assert found.getJSONArray("hits").getJSONObject(0).getJSONObject("route")
                .getString("kind").equals("reader.paragraph");

        spec.put("routes", new JSONObject().put("inventory.item", "Open a part"))
            .put("lookup", new JSONObject().put("id", "locate").put("description", "Find parts"))
            .put("context", new JSONObject().put("key", "selection").put("fields", new JSONArray().put("sku")));
        AgentContract inventory = new AgentContract(spec, null);
        assert !inventory.accepts(new JSONObject().put("kind", "reader.paragraph"));
        assert inventory.project("{\"sku\":4,\"private\":1}").length() == 1;
        assert inventory.project("").length() == 0;
        try {
            new AgentContract(spec, new JSONArray().put(new JSONObject().put("id", "locate")));
            throw new AssertionError("duplicate action accepted");
        } catch (JSONException expected) { }
        Path index = Files.createTempFile("parts", ".jsonl");
        try {
            StringBuilder entries = new StringBuilder();
            for (int i = 0; i < 7; i++) {
                JSONObject route = new JSONObject().put("kind", "inventory.item").put("sku", i);
                JSONObject entry = new JSONObject().put("route", route).put("text", "Cable");
                entries.append(entry).append('\n').append(entry).append('\n');
            }
            Files.writeString(index, entries);
            JSONObject matches = inventory.lookup(index, "locate", "cABLE");
            assert matches.getInt("count") == 7;
            assert matches.getJSONArray("hits").length() == 5;
            Files.writeString(index, entries.toString().replace("inventory.item", "unknown"));
            try {
                inventory.lookup(index, "locate", "cable");
                throw new AssertionError("undeclared route accepted");
            } catch (JSONException expected) { }
        } finally {
            Files.delete(index);
        }
        System.out.println("AgentContract tests passed");
    }
}
