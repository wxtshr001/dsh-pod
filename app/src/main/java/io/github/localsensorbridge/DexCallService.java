package io.github.localsensorbridge;

/** Runtime 6 calls use a process independent of the foreground DEX session. */
public final class DexCallService extends DexService {
    @Override boolean sessionSlot() { return false; }
}
