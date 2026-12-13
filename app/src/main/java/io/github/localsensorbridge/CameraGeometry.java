package io.github.localsensorbridge;

/** Rear Camera2 buffer coordinates for the four corners of a GL triangle strip. */
final class CameraGeometry {
    private CameraGeometry() {}

    static void map(int width, int height, int viewWidth, int viewHeight,
                    int rotation, float[] m, float[] out) {
        // SurfaceTexture includes the GL Y flip, producer crop and, on some
        // devices, a quarter-turn. E.g. Honor supplies (1-v, 1-u) in portrait.
        // Find the turn already in the first column before applying the rest.
        int producer = Math.abs(m[1]) > Math.abs(m[0])
                ? (m[1] < 0 ? 90 : 270) : (m[0] < 0 ? 180 : 0);
        int remaining = (rotation - producer + 360) % 360;
        float cos = remaining == 0 ? 1 : remaining == 180 ? -1 : 0;
        float sin = remaining == 90 ? 1 : remaining == 270 ? -1 : 0;

        float rawWidth = width * (Math.abs(m[0]) + Math.abs(m[4]));
        float rawHeight = height * (Math.abs(m[1]) + Math.abs(m[5]));
        boolean portrait = rotation == 90 || rotation == 270;
        float sourceAspect = portrait ? rawHeight / rawWidth : rawWidth / rawHeight;
        float targetAspect = (float) viewWidth / viewHeight;
        float halfX = .5f * Math.min(1, targetAspect / sourceAspect);
        float halfY = .5f * Math.min(1, sourceAspect / targetAspect);
        for (int i = 0; i < 4; i++) {
            float x = (i & 1) == 0 ? -halfX : halfX;
            float y = (i & 2) == 0 ? -halfY : halfY;
            float u = .5f + cos * x - sin * y;
            float v = .5f + sin * x + cos * y;
            out[i * 2] = m[0] * u + m[4] * v + m[12];
            out[i * 2 + 1] = m[1] * u + m[5] * v + m[13];
        }
    }
}
