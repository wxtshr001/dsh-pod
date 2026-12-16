package io.github.localsensorbridge;

import java.util.List;
import org.json.JSONArray;

public final class ShareMimeTest {
    public static void main(String[] args) {
        JSONArray pictures = new JSONArray(List.of("image/*"));
        assert ShareMime.accepts(pictures, List.of("IMAGE/PNG", "image/jpeg"));
        assert !ShareMime.accepts(pictures, List.of("image/png", "application/pdf"));
        assert !ShareMime.accepts(pictures, List.of("image/*"));
        assert !ShareMime.accepts(pictures, List.of());
        assert ShareMime.accepts(new JSONArray(List.of("*/*")), List.of("unknown"));
        assert !ShareMime.valid(new JSONArray(List.of("*/png")));
        assert !ShareMime.valid(new JSONArray(List.of("image/png\n")));
        assert !ShareMime.valid(new JSONArray(List.of("image/png", "image/png")));
        assert "text/plain".equals(ShareMime.normalized("text/plain; charset=UTF-8"));
    }
}
