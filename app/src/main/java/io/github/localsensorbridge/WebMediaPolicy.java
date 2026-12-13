package io.github.localsensorbridge;

/** Pure policy for resources requested by a trusted WebView origin. */
final class WebMediaPolicy {
    static final String VIDEO = "android.webkit.resource.VIDEO_CAPTURE";
    static final String AUDIO = "android.webkit.resource.AUDIO_CAPTURE";

    static boolean allowed(String expectedOrigin, String requestOrigin, String[] resources,
                           boolean camera, boolean microphone) {
        if (expectedOrigin == null || requestOrigin == null ||
                !(requestOrigin.equals(expectedOrigin) || requestOrigin.equals(expectedOrigin + "/")) ||
                resources == null || resources.length == 0 || resources.length > 2) return false;
        boolean video = false, audio = false;
        for (String resource : resources) {
            if (VIDEO.equals(resource) && camera && !video) video = true;
            else if (AUDIO.equals(resource) && microphone && !audio) audio = true;
            else return false;
        }
        return true;
    }
}
