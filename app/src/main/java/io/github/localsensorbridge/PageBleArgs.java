package io.github.localsensorbridge;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

/** Bounds and query parsing for read-only managed-page BLE calls. */
final class PageBleArgs {
    static final int MAX_PAYLOAD = 8192;
    static final int DEFAULT_SCAN_SECONDS = 5;
    static final int MAX_SCAN_SECONDS = 15;

    static boolean bluetoothAddress(String address) {
        return address != null && address.matches("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}");
    }

    static boolean uuid(String value) {
        return value != null && (value.matches("[0-9a-fA-F]{4}") ||
                value.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"));
    }

    static Map<String, String> query(String action, String payload) {
        if (action == null || payload == null || payload.length() > MAX_PAYLOAD) return null;
        JSONObject args;
        try {
            args = payload.isEmpty() ? new JSONObject() : new JSONObject(payload);
        } catch (JSONException invalid) {
            return null;
        }
        Map<String, String> result = new HashMap<>();
        switch (action) {
            case "scan" -> {
                Object raw = args.opt("seconds");
                int seconds = DEFAULT_SCAN_SECONDS;
                if (raw != null && raw != JSONObject.NULL) {
                    if (!(raw instanceof Integer value) || value < 1 || value > MAX_SCAN_SECONDS) return null;
                    seconds = value;
                }
                result.put("seconds", Integer.toString(seconds));
                return result;
            }
            case "services" -> {
                String address = args.optString("address", "");
                if (!bluetoothAddress(address)) return null;
                result.put("address", address.toUpperCase(Locale.ROOT));
                return result;
            }
            case "read" -> {
                String address = args.optString("address", "");
                String service = args.optString("service", "");
                String characteristic = args.optString("characteristic", "");
                if (!bluetoothAddress(address) || !uuid(service) || !uuid(characteristic)) return null;
                result.put("address", address.toUpperCase(Locale.ROOT));
                result.put("service", service);
                result.put("characteristic", characteristic);
                return result;
            }
            default -> {
                return null;
            }
        }
    }
}
