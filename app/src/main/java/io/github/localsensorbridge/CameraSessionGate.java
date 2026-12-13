package io.github.localsensorbridge;

import java.util.HashSet;
import java.util.Set;

/** Main-thread state for the best-effort camera recovery after an unconfirmed stop. */
final class CameraSessionGate {
    private boolean dispatched, confirmed, sawUnavailable;
    private final Set<String> unavailable = new HashSet<>();

    void startDispatched() { dispatched = true; }
    void stopConfirmed() { confirmed = true; }
    boolean mayRelease() { return !dispatched || confirmed; }
    void unavailable(String id) { sawUnavailable = true; unavailable.add(id); }
    boolean available(String id) {
        unavailable.remove(id);
        return sawUnavailable && unavailable.isEmpty();
    }
}
