package io.github.localsensorbridge;

import java.util.HashSet;
import java.util.Set;

/** A page touch grants one primary operation and one optional short haptic. */
final class PageGesture {
    private long tap = -1;
    private static final long TAP_MS = 1500;
    private boolean exclusive;
    private boolean haptic;
    private final Set<String> sensorTypes = new HashSet<>();

    synchronized void tap(long now) {
        tap = now;
        exclusive = false;
        haptic = false;
        sensorTypes.clear();
    }

    synchronized void clear() { tap = -1; }

    private boolean valid(long now, long limit) {
        return tap >= 0 && now >= tap && now - tap <= limit;
    }

    private boolean takeExclusive(long now, long limit) {
        if (!valid(now, limit) || exclusive || !sensorTypes.isEmpty()) return false;
        exclusive = true;
        return true;
    }

    synchronized boolean primary(long now) { return takeExclusive(now, TAP_MS); }

    // Only opens the host confirmation dialog, even if Android permissions already exist.
    synchronized boolean webMedia(long now) {
        return takeExclusive(now, 5000);
    }

    synchronized boolean sensor(String type, long now) {
        return valid(now, TAP_MS) && !exclusive && sensorTypes.add(type);
    }

    synchronized boolean haptic(long now) {
        if (!valid(now, TAP_MS) || haptic) return false;
        haptic = true;
        return true;
    }
}
