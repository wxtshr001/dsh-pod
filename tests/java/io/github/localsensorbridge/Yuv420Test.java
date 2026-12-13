package io.github.localsensorbridge;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Host-side regression test. Run with plain javac and java. */
public final class Yuv420Test {
    public static void main(String[] args) {
        testPaddedCroppedLuma();
        testInterleavedChroma();
        testInvalidLayout();
        assertEquals(3_110_400, Yuv420.packedSize(1920, 1080));
        System.out.println("YUV420 packing tests passed");
    }

    private static void testPaddedCroppedLuma() {
        ByteBuffer image = ByteBuffer.wrap(new byte[] {
                99, 99,
                0, 1, 2, 3, 4, 5, 99, 99,
                6, 7, 8, 9, 10, 11, 99, 99,
                12, 13, 14, 15, 16, 17
        });
        image.position(2);
        byte[] output = new byte[12];
        Yuv420.copyPlane(image, 8, 1, 2, 1, 4, 2, output, 2);
        assertBytes(new byte[] {0, 0, 8, 9, 10, 11, 14, 15, 16, 17, 0, 0}, output);
        assertEquals(2, image.position());
    }

    private static void testInterleavedChroma() {
        byte[] nv21 = {
                42, 32, 43, 33, 44, 34, 99, 99,
                45, 35, 46, 36, 47, 37,
        };
        ByteBuffer v = ByteBuffer.wrap(nv21);
        ByteBuffer u = v.duplicate();
        v.limit(v.limit() - 1);
        u.position(1);
        byte[] output = new byte[Yuv420.packedSize(4, 4)];
        Yuv420.copyPlane(u, 8, 2, 1, 0, 2, 2, output, 16);
        Yuv420.copyPlane(v, 8, 2, 1, 0, 2, 2, output, 20);
        assertBytes(new byte[] {33, 34, 36, 37, 43, 44, 46, 47},
                Arrays.copyOfRange(output, 16, 24));
        assertEquals(1, u.position());
        assertEquals(0, v.position());
    }

    private static void testInvalidLayout() {
        ByteBuffer image = ByteBuffer.allocate(20);
        byte[] output = new byte[8];
        expectInvalid(() -> Yuv420.copyPlane(image, 8, 2, 2, 0, 3, 1, output, 0));
        expectInvalid(() -> Yuv420.copyPlane(image, 8, 1, 0, 2, 6, 1, output, 0));
        expectInvalid(() -> Yuv420.copyPlane(image, 8, 1, 0, 0, 4, 2, output, 1));
        expectInvalid(() -> Yuv420.packedSize(321, 240));
    }

    private static void expectInvalid(Runnable action) {
        try {
            action.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Expected invalid geometry to be rejected");
    }

    private static void assertBytes(byte[] expected, byte[] actual) {
        if (!Arrays.equals(expected, actual)) {
            throw new AssertionError("Expected " + Arrays.toString(expected) + ", got " + Arrays.toString(actual));
        }
    }

    private static void assertEquals(int expected, int actual) {
        if (expected != actual) throw new AssertionError("Expected " + expected + ", got " + actual);
    }
}
