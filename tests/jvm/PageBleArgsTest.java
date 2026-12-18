package io.github.localsensorbridge;

import java.util.Map;

/** Pure argument checks for read-only managed BLE requests; no Bluetooth stack required. */
public final class PageBleArgsTest {
    public static void main(String[] args) {
        assert Map.of("seconds", "5").equals(PageBleArgs.query("scan", "{}"));
        assert Map.of("seconds", "5").equals(PageBleArgs.query("scan", ""));
        assert Map.of("seconds", "15").equals(PageBleArgs.query("scan", "{\"seconds\":15}"));
        assert PageBleArgs.query("scan", "{\"seconds\":0}") == null;
        assert PageBleArgs.query("scan", "{\"seconds\":16}") == null;
        assert PageBleArgs.query("scan", "{\"seconds\":\"5\"}") == null;
        assert PageBleArgs.query("scan", "{\"seconds\":true}") == null;

        assert Map.of("address", "AA:BB:CC:DD:EE:FF")
                .equals(PageBleArgs.query("services", "{\"address\":\"aa:bb:cc:dd:ee:ff\"}"));
        assert PageBleArgs.query("services", "{}") == null;
        assert PageBleArgs.query("services", "{\"address\":\"invalid\"}") == null;

        assert Map.of("address", "01:23:45:67:89:AB", "service", "180f", "characteristic", "2a19")
                .equals(PageBleArgs.query("read",
                        "{\"address\":\"01:23:45:67:89:ab\",\"service\":\"180f\",\"characteristic\":\"2a19\"}"));
        assert Map.of("address", "01:23:45:67:89:AB",
                "service", "0000180f-0000-1000-8000-00805f9b34fb",
                "characteristic", "00002a19-0000-1000-8000-00805f9b34fb")
                .equals(PageBleArgs.query("read",
                        "{\"address\":\"01:23:45:67:89:AB\",\"service\":\"0000180f-0000-1000-8000-00805f9b34fb\",\"characteristic\":\"00002a19-0000-1000-8000-00805f9b34fb\"}"));
        assert PageBleArgs.query("read", "{\"address\":\"01:23:45:67:89:AB\",\"service\":\"180f\"}") == null;
        assert PageBleArgs.query("read",
                "{\"address\":\"01:23:45:67:89:AB\",\"service\":\"bad\",\"characteristic\":\"2a19\"}") == null;

        assert PageBleArgs.query("write", "{}") == null;
        assert PageBleArgs.query("subscribe", "{}") == null;
        assert PageBleArgs.query(null, "{}") == null;
        assert PageBleArgs.query("scan", null) == null;
        assert PageBleArgs.query("scan", "not-json") == null;
        assert PageBleArgs.query("scan", "x".repeat(PageBleArgs.MAX_PAYLOAD + 1)) == null;
        System.out.println("PageBleArgsTest passed");
    }
}
