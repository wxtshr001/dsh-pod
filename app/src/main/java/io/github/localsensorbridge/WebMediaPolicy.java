package io.github.localsensorbridge;

/** Pure policy for resources requested by a trusted WebView origin. */
final class WebMediaPolicy {
    static final String VIDEO = "android.webkit.resource.VIDEO_CAPTURE";
    static final String AUDIO = "android.webkit.resource.AUDIO_CAPTURE";

    // Only the managed entry document can establish trust. Query and fragment are data.
    static boolean isEntry(String entry, String url) {
        return url != null && (url.equals(entry) || url.startsWith(entry + "#") || url.startsWith(entry + "?"));
    }

    // pushState changes the visible address without starting a new main-frame load.
    static boolean isRoute(String origin, String document, String current) {
        String entry = origin + "index.html";
        if (!isEntry(entry, document) || current == null || !current.startsWith(origin)) return false;
        if (isEntry(entry, current)) return true;
        String path = current.substring(origin.length()).split("[?#]", 2)[0];
        // Allow simple app routes, never file names, escapes or network-path references.
        return path.isEmpty() || (!path.startsWith("/") && !path.contains("//")
                && path.matches("[a-zA-Z0-9_~/-]+"));
    }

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
