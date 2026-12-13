package io.github.localsensorbridge;

import android.content.Context;
import java.util.function.Consumer;

/** Foreground Java ABI 1. The three calls run serially on a worker; callbacks may emit from any thread. */
public interface DexSession {
    void start(Context context, String input, Consumer<String> emit) throws Exception;
    void send(String input) throws Exception;
    /** Release registrations and devices, including after a partially failed start.
     * Camera2 users must wait for every accepted open request and its device's
     * onClosed callback before returning, including late onOpened callbacks.
     * Keep the callback thread running until that cleanup completes. */
    void stop() throws Exception;
}
