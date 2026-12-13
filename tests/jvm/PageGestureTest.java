package io.github.localsensorbridge;

public final class PageGestureTest {
    private static void check(boolean value) { if (!value) throw new AssertionError(); }

    public static void main(String[] args) throws Exception {
        PageGesture g = new PageGesture();
        check(!g.primary(100));
        g.tap(100);
        check(g.haptic(100));
        check(!g.haptic(101));
        check(g.sensor("accelerometer", 102));
        check(g.sensor("gyroscope", 103));
        check(!g.sensor("accelerometer", 104));
        check(!g.primary(105));
        check(!g.webMedia(106));
        g.tap(200);
        check(g.primary(1700));
        check(g.haptic(1700));
        check(!g.sensor("light", 1700));
        g.tap(2000);
        check(!g.primary(3501));
        check(g.webMedia(7000));
        check(!g.primary(7000));
        g.tap(8000);
        check(!g.webMedia(13001));
        g.tap(13002);
        check(g.haptic(13002));
        check(!g.haptic(13003));
        check(g.webMedia(18002));
        check(!g.webMedia(18002));
        g.tap(14000);
        check(g.webMedia(14001));
        check(!g.primary(14002));
        check(!g.sensor("light", 14003));
        check(g.haptic(14004));
        g.tap(14000);
        check(!g.primary(13999));
        g.clear();
        check(!g.haptic(14000));
        check(!g.webMedia(14000));
        check(!g.sensor("light", 14000));
        g.tap(15000);
        check(g.primary(15000)); // Location uses the exclusive primary operation.
        check(!g.sensor("light", 15000));
        g.tap(15001);
        check(g.sensor("light", 15001));
        check(!g.sensor("pressure", 16502));
        check(!g.haptic(16502));
        g.tap(16000);
        Thread[] threads = new Thread[16];
        java.util.concurrent.atomic.AtomicInteger successes = new java.util.concurrent.atomic.AtomicInteger();
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> { if (g.primary(16000)) successes.incrementAndGet(); });
            threads[i].start();
        }
        for (Thread thread : threads) thread.join();
        check(successes.get() == 1);
        System.out.println("PageGestureTest passed");
    }
}
