package io.github.localsensorbridge;

/** Run on an Android runtime with PageStreams and org.json available. */
public final class PageStreamsTest {
    public static void main(String[] args) {
        for (String type : new String[]{"accelerometer", "gyroscope", "magnetometer", "light", "proximity", "pressure", "location"}) {
            assert type.equals(PageStreams.type("{\"type\":\"" + type + "\"}"));
        }
        assert PageStreams.type(null) == null;
        assert PageStreams.type("") == null;
        assert PageStreams.type("{}") == null;
        assert PageStreams.type("{\"type\":1}") == null;
        assert PageStreams.type("{\"type\":\"gps\"}") == null;
        assert PageStreams.type("{\"type\":\"location\",\"extra\":1}") == null;
        assert PageStreams.type("x".repeat(129)) == null;
    }
}
