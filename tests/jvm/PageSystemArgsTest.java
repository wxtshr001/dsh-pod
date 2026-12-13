package io.github.localsensorbridge;

/** Pure argument checks; does not exercise Android system apps, engines, or devices. */
public final class PageSystemArgsTest {
    public static void main(String[] args) {
        assert PageSystemArgs.text("你好", 2);
        assert !PageSystemArgs.text(null, 2);
        assert !PageSystemArgs.text("  ", 2);
        assert !PageSystemArgs.text("a\0b", 5);
        assert !PageSystemArgs.text("abc", 2);
        assert PageSystemArgs.calendar("会议", 100, 200);
        assert !PageSystemArgs.calendar("", 100, 200);
        assert !PageSystemArgs.calendar("event", -1, 200);
        assert !PageSystemArgs.calendar("event", 200, 200);
        assert !PageSystemArgs.calendar("event", 200, 100);
        assert !PageSystemArgs.calendar("event", 0, 367L * 24 * 60 * 60 * 1000);
        assert !PageSystemArgs.calendar("event", Long.MAX_VALUE - 1, Long.MIN_VALUE);
    }
}
