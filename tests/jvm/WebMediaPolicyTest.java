package io.github.localsensorbridge;

public final class WebMediaPolicyTest {
    public static void main(String[] args) {
        String origin = "https://tool.phonehw.invalid";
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
