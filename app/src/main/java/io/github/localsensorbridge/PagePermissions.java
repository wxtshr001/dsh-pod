package io.github.localsensorbridge;

import java.util.ArrayDeque;
import java.util.function.BiConsumer;

/** One outstanding permission flow per Activity, shared by JS and UI threads. */
final class PagePermissions {
    private int owner = -1;

    synchronized boolean begin(int code) {
        if (owner != -1) return false;
        owner = code;
        return true;
    }

    synchronized boolean finish(int code) {
        if (owner != code) return false;
        owner = -1;
        return true;
    }

    // Only the UI thread queues results while the WebView is paused.
    private record Reply(String event, String json) {}
    private final ArrayDeque<Reply> deferred = new ArrayDeque<>();

    void defer(String event, String json) {
        deferred.addLast(new Reply(event, json));
    }

    void drain(BiConsumer<String, String> deliver) {
        while (!deferred.isEmpty()) {
            Reply reply = deferred.removeFirst();
            deliver.accept(reply.event(), reply.json());
        }
    }
}
