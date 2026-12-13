package io.github.localsensorbridge;

import java.util.ArrayList;
import java.util.List;

public final class PagePermissionsTest {
    public static void main(String[] args) throws Exception {
        PagePermissions requests = new PagePermissions();
        int[] codes = {70, 72, 74, 75, 76, 78};
        for (int owner : codes) {
            assert requests.begin(owner);
            for (int other : codes) {
                assert !requests.begin(other);
                if (other != owner) assert !requests.finish(other);
            }
            assert requests.finish(owner);
            assert !requests.finish(owner);
        }
        var winners = new java.util.concurrent.ConcurrentLinkedQueue<Integer>();
        var start = new java.util.concurrent.CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int code : codes) {
            Thread t = new Thread(() -> {
                try { start.await(); } catch (InterruptedException e) { throw new AssertionError(e); }
                if (requests.begin(code)) winners.add(code);
            });
            threads.add(t);
            t.start();
        }
        start.countDown();
        for (Thread t : threads) t.join();
        assert winners.size() == 1;
        assert requests.finish(winners.remove());

        List<String> delivered = new ArrayList<>();
        requests.defer("CameraPermission", "cancelled");
        requests.defer("Bluetooth", "allowed");
        requests.drain((name, json) -> delivered.add(name + "/" + json));
        requests.drain((name, json) -> { throw new AssertionError("duplicate reply"); });
        assert delivered.equals(List.of("CameraPermission/cancelled", "Bluetooth/allowed"));
        System.out.println("Page permission checks passed");
    }
}
