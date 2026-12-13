package io.github.localsensorbridge;

public final class CameraSessionGateTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    public static void main(String[] args) {
        CameraSessionGate beforeStart = new CameraSessionGate();
        check(beforeStart.mayRelease());
        CameraSessionGate normal = new CameraSessionGate();
        normal.startDispatched();
        check(!normal.mayRelease());
        normal.stopConfirmed();
        check(normal.mayRelease());
        CameraSessionGate failed = new CameraSessionGate();
        failed.startDispatched();
        check(!failed.available("0")); // Initial available does not prove a close.
        failed.unavailable("0");
        failed.unavailable("1");
        check(!failed.available("0"));
        check(failed.available("1"));
        System.out.println("CameraSessionGateTest passed");
    }
}
