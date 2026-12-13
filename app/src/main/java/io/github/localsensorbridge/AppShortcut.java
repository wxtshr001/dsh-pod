package io.github.localsensorbridge;

/** A launcher target refers only to a stable installed app ID. Never persist a release or a route. */
final class AppShortcut {
    private static final String PREFIX = "phonehw://app/";
    final String key;
    final String address;
    final String label;
    final String initial;

    AppShortcut(String id, String title) {
        key = "phonehw." + id;
        address = address(id);
        String name = title == null ? "" : title.trim();
        label = name.isEmpty() ? id : name;
        String iconText = label.equals(id) && id.startsWith("dsh-go-") && id.length() > 7
                ? id.substring(7) : label;
        initial = new String(Character.toChars(Character.toUpperCase(iconText.codePointAt(0))));
    }

    static boolean valid(String id) {
        return id != null && id.matches("[a-z][a-z0-9.-]{0,63}");
    }

    static String address(String id) {
        if (!valid(id)) throw new IllegalArgumentException("invalid_app_id");
        return PREFIX + id;
    }

    static String parse(String address) {
        if (address == null || !address.startsWith(PREFIX)) return null;
        String id = address.substring(PREFIX.length());
        return valid(id) ? id : null;
    }
}
