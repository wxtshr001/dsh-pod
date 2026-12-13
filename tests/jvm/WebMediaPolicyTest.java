package io.github.localsensorbridge;

public final class WebMediaPolicyTest {
    public static void main(String[] args) {
        String origin = "https://tool.phonehw.invalid";
        String entry = origin + "/index.html";
        assert WebMediaPolicy.isEntry(entry, entry);
        assert WebMediaPolicy.isEntry(entry, entry + "#/vision");
        assert WebMediaPolicy.isEntry(entry, entry + "#/audio?tab=mic");
        assert !WebMediaPolicy.isEntry(entry, null);
        assert !WebMediaPolicy.isEntry(entry, entry + ".evil#/vision");
        assert !WebMediaPolicy.isEntry(entry, entry + "?redirect=other#/vision");
        assert !WebMediaPolicy.isEntry(entry, origin + "/other.html#/vision");
        assert !WebMediaPolicy.isEntry(entry, origin + ".evil/index.html#/vision");
        assert !WebMediaPolicy.isEntry(entry, entry + "%23/vision");
        String v = WebMediaPolicy.VIDEO, a = WebMediaPolicy.AUDIO;
        assert WebMediaPolicy.allowed(origin, origin, new String[]{v}, true, false);
        assert WebMediaPolicy.allowed(origin, origin + "/", new String[]{a,v}, true, true);
        assert !WebMediaPolicy.allowed(origin, origin + ".evil", new String[]{v}, true, true);
        assert !WebMediaPolicy.allowed(origin, origin + ":443", new String[]{v}, true, true);
        assert !WebMediaPolicy.allowed(origin, origin, new String[]{v,a}, true, false);
        assert !WebMediaPolicy.allowed(origin, origin, new String[]{v}, false, true);
        assert !WebMediaPolicy.allowed(origin, origin, new String[]{"unknown"}, true, true);
        assert !WebMediaPolicy.allowed(origin, origin, new String[]{v,v}, true, true);
        assert !WebMediaPolicy.allowed(origin, origin, new String[]{}, true, true);
        assert !WebMediaPolicy.allowed(origin, origin, null, true, true);
        System.out.println("Web media policy tests passed");
    }
}
