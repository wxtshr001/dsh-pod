package io.github.localsensorbridge;

/** Bounds for data handed to Android system applications and speech engines. */
final class PageSystemArgs {
    static boolean text(String value, int max) {
        return value != null && !value.trim().isEmpty() && value.length() <= max && value.indexOf('\0') < 0;
    }

    static boolean calendar(String title, long begin, long end) {
        return text(title, 200) && begin >= 0 && end > begin && end - begin <= 366L * 24 * 60 * 60 * 1000;
    }
}
