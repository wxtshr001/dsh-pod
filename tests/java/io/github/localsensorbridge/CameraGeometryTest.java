package io.github.localsensorbridge;

/** Host-side regression test for camera texture geometry. Run with plain javac and java. */
public final class CameraGeometryTest {
    private static final int SOURCE_WIDTH = 1280;
    private static final int SOURCE_HEIGHT = 720;
    private static final float EPSILON = 0.0001f;

    private CameraGeometryTest() {}

    public static void main(String[] args) {
        testFullAspectRotations();
        testProducerPreRotationDoesNotChangeRawCorners();
        testCenterCropPreservesGeometry();
        testOffCenterScaledProducerCrop();
        System.out.println("Camera geometry tests passed");
    }

    private static void testFullAspectRotations() {
        assertMapping(0, 1280, 720, new float[] {
                0, 1, 1, 1,
                0, 0, 1, 0
        }, ordinarySurfaceMatrix());
        assertMapping(90, 720, 1280, new float[] {
                1, 1, 1, 0,
                0, 1, 0, 0
        }, ordinarySurfaceMatrix());
        assertMapping(180, 1280, 720, new float[] {
                1, 0, 0, 0,
                1, 1, 0, 1
        }, ordinarySurfaceMatrix());
        assertMapping(270, 720, 1280, new float[] {
                0, 0, 0, 1,
                1, 0, 1, 1
        }, ordinarySurfaceMatrix());
    }

    private static void testProducerPreRotationDoesNotChangeRawCorners() {
        float[][] producerMatrices = {
                ordinarySurfaceMatrix(),
                surfaceMatrix(0, 1, 0, 1, 0, 0),       // (y, x)
                surfaceMatrix(0, -1, 1, -1, 0, 1),    // (1-y, 1-x)
                surfaceMatrix(-1, 0, 1, 0, 1, 0)      // (1-x, y)
        };
        int[] rotations = {0, 90, 180, 270};
        float[][] expected = {
                {0, 1, 1, 1, 0, 0, 1, 0},
                {1, 1, 1, 0, 0, 1, 0, 0},
                {1, 0, 0, 0, 1, 1, 0, 1},
                {0, 0, 0, 1, 1, 0, 1, 1}
        };

        for (int i = 0; i < rotations.length; i++) {
            int viewWidth = rotations[i] % 180 == 0 ? SOURCE_WIDTH : SOURCE_HEIGHT;
            int viewHeight = rotations[i] % 180 == 0 ? SOURCE_HEIGHT : SOURCE_WIDTH;
            for (int matrixIndex = 0; matrixIndex < producerMatrices.length; matrixIndex++) {
                assertMapping(rotations[i], viewWidth, viewHeight, expected[i],
                        producerMatrices[matrixIndex]);
            }
        }
    }

    private static void testCenterCropPreservesGeometry() {
        int[][] views = {
                {1196, 1420}, // portrait
                {1670, 1080}  // landscape
        };
        int[] rotations = {0, 90, 180, 270};

        for (int rotation : rotations) {
            for (int[] view : views) {
                float[] actual = map(rotation, view[0], view[1], ordinarySurfaceMatrix());
                float[] expected = expectedCenteredCrop(rotation, view[0], view[1]);
                assertArrayEquals(expected, actual,
                        "center crop rotation=" + rotation + " view=" + view[0] + "x" + view[1]);
                assertNoSkewAndEqualPixelScale(actual, view[0], view[1],
                        "center crop rotation=" + rotation + " view=" + view[0] + "x" + view[1]);
            }
        }
    }

    private static void testOffCenterScaledProducerCrop() {
        // The producer exposes an off-center 60% crop in both axes. The crop keeps
        // the source aspect ratio, so this matching view needs no additional crop.
        float[] producerCrop = surfaceMatrix(0.6f, 0, 0.17f, 0, -0.6f, 0.79f);
        float[] expected = {
                0.17f, 0.79f, 0.77f, 0.79f,
                0.17f, 0.19f, 0.77f, 0.19f
        };
        float[] actual = map(0, 1280, 720, producerCrop);
        assertArrayEquals(expected, actual, "off-center scaled producer crop");
        assertNoSkewAndEqualPixelScale(actual, 1280, 720, "off-center scaled producer crop");
    }

    private static float[] expectedCenteredCrop(int rotation, int viewWidth, int viewHeight) {
        double viewAspect = (double) viewWidth / viewHeight;
        boolean quarterTurn = rotation % 180 != 0;
        double displayWidth = quarterTurn ? SOURCE_HEIGHT : SOURCE_WIDTH;
        double displayHeight = quarterTurn ? SOURCE_WIDTH : SOURCE_HEIGHT;
        double sourceAspect = displayWidth / displayHeight;

        double displayWidthSpan = Math.min(1.0, viewAspect / sourceAspect);
        double displayHeightSpan = Math.min(1.0, sourceAspect / viewAspect);
        double uSpan = quarterTurn ? displayHeightSpan : displayWidthSpan;
        double vSpan = quarterTurn ? displayWidthSpan : displayHeightSpan;
        float uMin = (float) ((1.0 - uSpan) / 2.0);
        float uMax = (float) ((1.0 + uSpan) / 2.0);
        float vMin = (float) ((1.0 - vSpan) / 2.0);
        float vMax = (float) ((1.0 + vSpan) / 2.0);

        switch (rotation) {
            case 0:
                return corners(uMin, vMax, uMax, vMax, uMin, vMin, uMax, vMin);
            case 90:
                return corners(uMax, vMax, uMax, vMin, uMin, vMax, uMin, vMin);
            case 180:
                return corners(uMax, vMin, uMin, vMin, uMax, vMax, uMin, vMax);
            case 270:
                return corners(uMin, vMin, uMin, vMax, uMax, vMin, uMax, vMax);
            default:
                throw new AssertionError("Unexpected rotation: " + rotation);
        }
    }

    private static void assertNoSkewAndEqualPixelScale(float[] uv, int viewWidth, int viewHeight,
            String message) {
        double bottomX = (uv[2] - uv[0]) * SOURCE_WIDTH;
        double bottomY = (uv[3] - uv[1]) * SOURCE_HEIGHT;
        double leftX = (uv[4] - uv[0]) * SOURCE_WIDTH;
        double leftY = (uv[5] - uv[1]) * SOURCE_HEIGHT;
        double bottomLength = Math.hypot(bottomX, bottomY);
        double leftLength = Math.hypot(leftX, leftY);
        double dot = bottomX * leftX + bottomY * leftY;

        assertNear(0.0, dot / (bottomLength * leftLength), 0.0001,
                message + " should have perpendicular edges");
        assertNear(bottomLength / viewWidth, leftLength / viewHeight, 0.001,
                message + " should use equal source pixels per view pixel");

        assertNear(uv[2] + uv[4] - uv[0], uv[6], EPSILON, message + " parallelogram u");
        assertNear(uv[3] + uv[5] - uv[1], uv[7], EPSILON, message + " parallelogram v");
    }

    private static void assertMapping(int rotation, int viewWidth, int viewHeight, float[] expected,
            float[] surfaceMatrix) {
        float[] actual = map(rotation, viewWidth, viewHeight, surfaceMatrix);
        assertArrayEquals(expected, actual,
                "rotation=" + rotation + " view=" + viewWidth + "x" + viewHeight);
    }

    private static float[] map(int rotation, int viewWidth, int viewHeight, float[] surfaceMatrix) {
        float[] out = new float[8];
        CameraGeometry.map(SOURCE_WIDTH, SOURCE_HEIGHT, viewWidth, viewHeight,
                rotation, surfaceMatrix, out);
        return out;
    }

    private static float[] corners(float... values) {
        return values;
    }

    private static float[] ordinarySurfaceMatrix() {
        return surfaceMatrix(1, 0, 0, 0, -1, 1); // (x, 1-y)
    }

    /** Builds a column-major Android 4x4 affine UV matrix. */
    private static float[] surfaceMatrix(float xx, float xy, float tx,
            float yx, float yy, float ty) {
        float[] matrix = new float[16];
        matrix[0] = xx;
        matrix[1] = yx;
        matrix[4] = xy;
        matrix[5] = yy;
        matrix[10] = 1;
        matrix[12] = tx;
        matrix[13] = ty;
        matrix[15] = 1;
        return matrix;
    }

    private static void assertArrayEquals(float[] expected, float[] actual, String message) {
        if (expected.length != actual.length) {
            throw new AssertionError(message + ": expected " + expected.length
                    + " values, got " + actual.length);
        }
        for (int i = 0; i < expected.length; i++) {
            assertNear(expected[i], actual[i], EPSILON, message + " at uv[" + i + "]");
        }
    }

    private static void assertNear(double expected, double actual, double tolerance, String message) {
        if (Double.isNaN(actual) || Math.abs(expected - actual) > tolerance) {
            throw new AssertionError(message + ": expected " + expected + ", got " + actual
                    + " (tolerance " + tolerance + ")");
        }
    }
}
