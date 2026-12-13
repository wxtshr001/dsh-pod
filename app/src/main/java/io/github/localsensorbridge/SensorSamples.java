package io.github.localsensorbridge;

/** Per listener, called on the sensor callback thread. A zero rate means event driven. */
final class SensorSamples {
    private final boolean rotation;
    private final long periodNs;
    private long nextNs;

    SensorSamples(boolean rotation, int hz) {
        this.rotation = rotation;
        periodNs = hz == 0 ? 0 : 1_000_000_000L / hz;
    }

    boolean accept(long timestamp, float[] values) {
        // Some HALs emit (0,0,0,0,-1) while fusion starts. A three-axis zero
        // vector is valid: Android omits the implicit scalar in that format.
        if (rotation && values.length >= 4) {
            boolean nonzero = false;
            for (int i = 0; i < 4; i++) {
                if (!Float.isFinite(values[i])) return false;
                nonzero |= values[i] != 0;
            }
            if (!nonzero) return false;
        }
        if (periodNs == 0) return true;
        // Android may deliver faster than requested. Advance on a fixed grid
        // to avoid accumulating rounding error, but don't catch up after a gap.
        if (timestamp < nextNs) return false;
        if (nextNs == 0 || timestamp - nextNs >= periodNs) nextNs = timestamp;
        nextNs += periodNs;
        return true;
    }
}
