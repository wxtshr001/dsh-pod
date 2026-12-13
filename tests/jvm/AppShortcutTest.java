package io.github.localsensorbridge;

public final class AppShortcutTest {
    public static void main(String[] args) {
        String id = "dsh-go-reader.v2";
        AppShortcut before = new AppShortcut(id, "纸间阅读");
        AppShortcut after = new AppShortcut(id, "  📚 书架  ");
        assert before.key.equals("phonehw." + id);
        assert before.key.equals(after.key) && before.address.equals(after.address);
        assert AppShortcut.parse(before.address).equals(id);
        assert before.initial.equals("纸") && after.initial.equals("📚");
        assert after.label.equals("📚 书架");
        assert new AppShortcut(id, null).label.equals(id);
        assert new AppShortcut(id, " ").initial.equals("R");
        assert AppShortcut.parse(null) == null;
        for (String malformed : new String[] {"", "/abc", "A", "a/b", "a%2Fb", "a?x=1", "a#1",
                "../abc", "a\n", "a".repeat(65)}) {
            assert !AppShortcut.valid(malformed);
            assert AppShortcut.parse("phonehw://app/" + malformed) == null;
        }
        assert AppShortcut.parse("phonehw://other/app/" + id) == null;
        assert AppShortcut.parse("phonehw://app:42/" + id) == null;
        assert AppShortcut.valid("a".repeat(64));
        System.out.println("AppShortcut tests passed");
    }
}
