package io.github.localsensorbridge;

public final class SensorSamplesTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) {
        float[] zero = {0, 0, 0, 0, -1};
        SensorSamples rotation = new SensorSamples(true, 25);
        check(!rotation.accept(1, zero));
        check(!rotation.accept(2, new float[]{0, Float.NaN, 0, 1}));
        check(rotation.accept(3, new float[]{0, 0, 0, 1, -1}));
        check(rotation.accept(40_000_003, new float[]{0, 0, 0}));
        check(rotation.accept(80_000_003, new float[]{1, 0, 0, 0}));
        SensorSamples onChange = new SensorSamples(false, 0);
        check(onChange.accept(1, zero) && onChange.accept(2, zero));
        for (int hz : new int[]{10, 25, 50, 100, 200}) {
            SensorSamples sensor = new SensorSamples(false, hz);
            int count = 0;
            for (int i = 0; i < 495; i++) {
                if (sensor.accept(1 + i * 1_000_000_000L / 99, zero)) count++;
            }
            check(count == 5 * Math.min(hz, 99));
            check(sensor.accept(20_000_000_000L, zero));
            check(!sensor.accept(20_000_000_001L, zero));
        }
        System.out.println("SensorSamples OK");
    }
}
