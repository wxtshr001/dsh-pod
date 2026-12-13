package io.github.localsensorbridge;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.ConsumerIrManager;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.net.wifi.rtt.RangingRequest;
import android.net.wifi.rtt.RangingResult;
import android.net.wifi.rtt.RangingResultCallback;
import android.net.wifi.rtt.WifiRttManager;
import android.nfc.NdefMessage;
import android.nfc.NfcAdapter;
import android.nfc.tech.Ndef;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class PeripheralFeatures {
    private static final String USB_PERMISSION_PREFIX = "io.github.localsensorbridge.USB_PERMISSION.";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static WeakReference<Activity> nfcActivity = new WeakReference<>(null);
    private static CompletableFuture<JSONObject> nfcRead;

    private final Context context;
    private final PeripheralBle ble;

    PeripheralFeatures(Context context) {
        this.context = context.getApplicationContext();
        ble = new PeripheralBle(this.context);
    }

    // These hooks run on the activity's main thread. Reader mode is armed by a request.
    static void resumeNfc(Activity activity) {
        nfcActivity = new WeakReference<>(activity);
    }

    static void pauseNfc(Activity activity) {
        if (nfcActivity.get() != activity) return;
        nfcActivity.clear();
        if (nfcRead != null) {
            stopNfc(activity, nfcRead);
        }
    }

    JSONObject capabilities(JSONArray errors) throws JSONException {
        ConsumerIrManager ir = SensorServer.probe(errors, "ir_probe_failed", null,
                () -> context.getSystemService(ConsumerIrManager.class));
        JSONArray bands = new JSONArray();
        boolean hasIr = ir != null && SensorServer.probe(errors, "ir_probe_failed", false, ir::hasIrEmitter);
        if (hasIr && SensorServer.probe(errors, "ir_permission_probe_failed", false,
                () -> granted(Manifest.permission.TRANSMIT_IR))) {
            bands = SensorServer.probe(errors, "ir_carriers_probe_failed", new JSONArray(), () -> {
                JSONArray found = new JSONArray();
                ConsumerIrManager.CarrierFrequencyRange[] ranges = ir.getCarrierFrequencies();
                if (ranges != null) {
                    for (ConsumerIrManager.CarrierFrequencyRange range : ranges) {
                        found.put(new JSONObject().put("min_hz", range.getMinFrequency())
                                .put("max_hz", range.getMaxFrequency()));
                    }
                }
                return found;
            });
        }
        return new JSONObject()
                .put("ble", SensorServer.probe(errors, "ble_probe_failed", false,
                        () -> context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)))
                .put("ble_scan_permission", SensorServer.probe(errors, "ble_permission_probe_failed", false,
                        () -> granted(Manifest.permission.BLUETOOTH_SCAN)))
                .put("ble_connect_permission", SensorServer.probe(errors, "ble_permission_probe_failed", false,
                        () -> granted(Manifest.permission.BLUETOOTH_CONNECT)))
                .put("nfc", SensorServer.probe(errors, "nfc_probe_failed", false,
                        () -> context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_NFC)))
                .put("usb_host", SensorServer.probe(errors, "usb_probe_failed", false,
                        () -> context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_USB_HOST)))
                .put("ir", hasIr)
                .put("ir_carriers", bands)
                .put("wifi_rtt", SensorServer.probe(errors, "wifi_rtt_probe_failed", false,
                        () -> context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WIFI_RTT)));
    }

    boolean handle(String method, String path, Map<String, String> query, byte[] body,
                   SensorServer.Response output) throws Exception {
        switch (method + " " + path) {
            case "GET /v1/ble/scan" -> output.json(ble.scan(integer(query, "seconds", 5, 1, 15)));
            case "GET /v1/ble/gatt/services" -> output.json(ble.services(query));
            case "GET /v1/ble/gatt/read" -> output.bytes("application/octet-stream", ble.read(query));
            case "POST /v1/ble/gatt/write" -> output.json(ble.write(query, body));
            case "GET /v1/ble/gatt/subscribe" -> ble.subscribe(query, output);
            case "GET /v1/nfc/tag" -> output.json(readNfc(integer(query, "timeout", 15, 1, 60)));
            case "GET /v1/usb/devices" -> output.json(usbDevices());
            case "POST /v1/usb/permission" -> output.json(requestUsbPermission(query));
            case "GET /v1/usb/bulk" -> output.bytes("application/octet-stream", usbBulk(query, null));
            case "POST /v1/usb/bulk" -> {
                byte[] result = usbBulk(query, body);
                output.json(new JSONObject().put("written", result.length));
            }
            case "POST /v1/ir/transmit" -> output.json(transmitIr(query, body));
            case "GET /v1/wifi/rtt/peers" -> output.json(wifiPeers());
            case "GET /v1/wifi/rtt" -> output.json(rangeWifi(query));
            default -> { return false; }
        }
        return true;
    }

    private JSONObject readNfc(int timeout) throws Exception {
        NfcAdapter adapter = NfcAdapter.getDefaultAdapter(context);
        if (adapter == null) throw failure(503, "nfc_unavailable");
        if (!adapter.isEnabled()) throw failure(503, "nfc_disabled");
        requirePermission(Manifest.permission.NFC);
        CompletableFuture<JSONObject> result = new CompletableFuture<>();
        MAIN.post(() -> {
            Activity activity = nfcActivity.get();
            if (activity == null) {
                result.completeExceptionally(failure(409, "open_bridge_activity_for_nfc"));
                return;
            }
            if (nfcRead != null) {
                result.completeExceptionally(failure(409, "nfc_read_busy"));
                return;
            }
            if (result.isDone()) return;
            nfcRead = result;
            try {
                adapter.enableReaderMode(activity, tag -> {
                    try {
                        JSONObject data = new JSONObject().put("id_base64", base64(tag.getId()))
                                .put("technologies", new JSONArray(Arrays.asList(tag.getTechList())));
                        Ndef ndef = Ndef.get(tag);
                        if (ndef != null) {
                            NdefMessage message = ndef.getCachedNdefMessage();
                            if (message != null) data.put("ndef_base64", base64(message.toByteArray()));
                        }
                        result.complete(data);
                    } catch (JSONException error) {
                        result.completeExceptionally(error);
                    }
                }, NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B
                        | NfcAdapter.FLAG_READER_NFC_F | NfcAdapter.FLAG_READER_NFC_V
                        | NfcAdapter.FLAG_READER_NFC_BARCODE, null);
            } catch (RuntimeException error) {
                nfcRead = null;
                result.completeExceptionally(error);
            }
        });
        try {
            return waitFor(result, timeout, "nfc_timeout");
        } finally {
            result.cancel(false);
            MAIN.post(() -> stopNfc(nfcActivity.get(), result));
        }
    }

    private static void stopNfc(Activity activity, CompletableFuture<JSONObject> request) {
        if (nfcRead != request) return;
        nfcRead = null;
        request.completeExceptionally(failure(409, "bridge_activity_no_longer_visible"));
        if (activity == null) return;
        NfcAdapter adapter = NfcAdapter.getDefaultAdapter(activity);
        if (adapter != null) {
            try {
                adapter.disableReaderMode(activity);
            } catch (IllegalStateException ignored) {
                // Android already disables reader mode when the activity pauses.
            }
        }
    }

    private UsbManager usb() throws SensorServer.ApiException {
        UsbManager manager = context.getSystemService(UsbManager.class);
        if (manager == null || !context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_USB_HOST)) {
            throw failure(503, "usb_host_unavailable");
        }
        return manager;
    }

    private JSONObject usbDevices() throws Exception {
        UsbManager usb = usb();
        JSONArray devices = new JSONArray();
        for (UsbDevice device : usb.getDeviceList().values()) {
            JSONArray interfaces = new JSONArray();
            for (int i = 0; i < device.getInterfaceCount(); i++) {
                UsbInterface intf = device.getInterface(i);
                JSONArray endpoints = new JSONArray();
                for (int j = 0; j < intf.getEndpointCount(); j++) {
                    UsbEndpoint endpoint = intf.getEndpoint(j);
                    endpoints.put(new JSONObject().put("address", endpoint.getAddress())
                            .put("direction", endpoint.getDirection() == UsbConstants.USB_DIR_IN ? "in" : "out")
                            .put("type", endpoint.getType()).put("max_packet_size", endpoint.getMaxPacketSize()));
                }
                interfaces.put(new JSONObject().put("index", i).put("id", intf.getId())
                        .put("class", intf.getInterfaceClass()).put("endpoints", endpoints));
            }
            devices.put(new JSONObject().put("device", device.getDeviceName())
                    .put("vendor_id", device.getVendorId()).put("product_id", device.getProductId())
                    .put("permission", usb.hasPermission(device)).put("interfaces", interfaces));
        }
        return new JSONObject().put("devices", devices);
    }

    private JSONObject requestUsbPermission(Map<String, String> query) throws Exception {
        UsbManager usb = usb();
        UsbDevice device = usbDevice(usb, query);
        if (usb.hasPermission(device)) return new JSONObject().put("granted", true);
        int timeout = integer(query, "timeout", 30, 1, 60);
        String action = USB_PERMISSION_PREFIX + UUID.randomUUID();
        CompletableFuture<Boolean> result = new CompletableFuture<>();
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (action.equals(intent.getAction())) result.complete(usb.hasPermission(device));
            }
        };
        IntentFilter filter = new IntentFilter(action);
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else context.registerReceiver(receiver, filter);
        PendingIntent reply = PendingIntent.getBroadcast(context, 0, new Intent(action)
                .setPackage(context.getPackageName()), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT);
        try {
            usb.requestPermission(device, reply);
            return new JSONObject().put("granted", waitFor(result, timeout, "usb_permission_timeout"));
        } finally {
            reply.cancel();
            context.unregisterReceiver(receiver);
        }
    }

    private static UsbDevice usbDevice(UsbManager manager, Map<String, String> query) throws SensorServer.ApiException {
        String name = required(query, "device");
        UsbDevice device = manager.getDeviceList().get(name);
        if (device == null) throw failure(404, "usb_device_not_connected");
        return device;
    }

    private byte[] usbBulk(Map<String, String> query, byte[] payload) throws Exception {
        UsbManager manager = usb();
        UsbDevice device = usbDevice(manager, query);
        if (!manager.hasPermission(device)) throw failure(403, "usb_permission_required");
        if (device.getInterfaceCount() == 0) throw failure(503, "usb_no_interfaces");
        UsbInterface intf = device.getInterface(integer(query, "interface", 0, 0, device.getInterfaceCount() - 1));
        int address = integer(query, "endpoint", -1, 1, 255);
        int timeout = integer(query, "timeout", 1000, 1, 10000);
        UsbEndpoint found = null;
        for (int i = 0; i < intf.getEndpointCount(); i++) {
            UsbEndpoint endpoint = intf.getEndpoint(i);
            if (endpoint.getAddress() == address) found = endpoint;
        }
        int direction = payload == null ? UsbConstants.USB_DIR_IN : UsbConstants.USB_DIR_OUT;
        if (found == null || found.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK
                || found.getDirection() != direction) throw failure(400, "invalid_usb_bulk_endpoint");
        byte[] buffer = payload == null ? new byte[integer(query, "length", 64, 1, 65536)] : payload;
        if (buffer.length < 1 || buffer.length > 65536) throw failure(400, "invalid_usb_transfer_length");
        UsbDeviceConnection connection = manager.openDevice(device);
        if (connection == null) throw failure(503, "usb_open_failed");
        try {
            if (!connection.claimInterface(intf, false)) throw failure(409, "usb_interface_busy");
            try {
                int n = connection.bulkTransfer(found, buffer, buffer.length, timeout);
                if (n < 0) throw failure(504, "usb_bulk_failed_or_timed_out");
                return Arrays.copyOf(buffer, n);
            } finally {
                connection.releaseInterface(intf);
            }
        } finally {
            connection.close();
        }
    }

    JSONObject transmitIr(Map<String, String> query, byte[] body) throws Exception {
        requirePermission(Manifest.permission.TRANSMIT_IR);
        ConsumerIrManager ir = context.getSystemService(ConsumerIrManager.class);
        if (ir == null || !ir.hasIrEmitter()) throw failure(503, "ir_unavailable");
        int frequency = integer(query, "frequency", 38000, 1000, 1000000);
        JSONArray array;
        try {
            array = new JSONObject(new String(body, StandardCharsets.UTF_8)).getJSONArray("pattern");
        } catch (JSONException error) {
            throw failure(400, "invalid_ir_pattern");
        }
        if (array.length() == 0 || array.length() > 2048) throw failure(400, "invalid_ir_pattern_length");
        int[] pattern = new int[array.length()];
        long duration = 0;
        for (int i = 0; i < pattern.length; i++) {
            Object value = array.get(i);
            if (!(value instanceof Integer pulse) || pulse < 1 || pulse > 2_000_000) {
                throw failure(400, "invalid_ir_pulse_microseconds");
            }
            pattern[i] = pulse;
            duration += pulse;
        }
        if (duration > 2_000_000) throw failure(400, "ir_pattern_exceeds_two_seconds");
        ConsumerIrManager.CarrierFrequencyRange[] ranges = ir.getCarrierFrequencies();
        if (ranges != null && ranges.length > 0 && Arrays.stream(ranges).noneMatch(range ->
                frequency >= range.getMinFrequency() && frequency <= range.getMaxFrequency())) {
            throw failure(400, "unsupported_ir_carrier_frequency");
        }
        ir.transmit(frequency, pattern);
        return new JSONObject().put("frequency_hz", frequency).put("duration_us", duration);
    }

    // Nearby Devices is checked here, and wifiScanResults checks precise location.
    @SuppressLint("MissingPermission")
    private JSONObject rangeWifi(Map<String, String> query) throws Exception {
        WifiRttManager rtt = context.getSystemService(WifiRttManager.class);
        if (rtt == null || !rtt.isAvailable()) throw failure(503, "wifi_rtt_unavailable");
        if (Build.VERSION.SDK_INT >= 33) requirePermission(Manifest.permission.NEARBY_WIFI_DEVICES);
        String bssid = required(query, "bssid");
        int timeout = integer(query, "timeout", 10, 1, 30);
        ScanResult found = null;
        for (ScanResult entry : wifiScanResults()) {
            if (bssid.equalsIgnoreCase(entry.BSSID)) {
                found = entry;
                break;
            }
        }
        if (found == null) throw failure(404, "wifi_bssid_not_in_scan_cache");
        if (!found.is80211mcResponder()) throw failure(400, "wifi_rtt_requires_80211mc_responder");
        CompletableFuture<List<RangingResult>> result = new CompletableFuture<>();
        rtt.startRanging(new RangingRequest.Builder().addAccessPoint(found).build(),
                context.getMainExecutor(), new RangingResultCallback() {
                    @Override public void onRangingFailure(int code) {
                        result.completeExceptionally(failure(503, "wifi_rtt_failure_" + code));
                    }
                    @Override public void onRangingResults(List<RangingResult> results) { result.complete(results); }
                });
        List<RangingResult> readings = waitFor(result, timeout, "wifi_rtt_timeout");
        if (readings.isEmpty()) throw failure(503, "wifi_rtt_no_result");
        RangingResult reading = readings.get(0);
        if (reading.getStatus() != RangingResult.STATUS_SUCCESS) {
            throw failure(503, "wifi_rtt_result_" + reading.getStatus());
        }
        return new JSONObject().put("bssid", bssid).put("distance_mm", reading.getDistanceMm())
                .put("distance_stddev_mm", reading.getDistanceStdDevMm()).put("rssi", reading.getRssi())
                .put("elapsed_realtime_ms", reading.getRangingTimestampMillis());
    }

    private JSONObject wifiPeers() throws Exception {
        JSONArray peers = new JSONArray();
        for (ScanResult result : wifiScanResults()) {
            if (!result.is80211mcResponder()) continue;
            peers.put(new JSONObject().put("bssid", result.BSSID).put("rssi", result.level)
                    .put("frequency_mhz", result.frequency).put("seen_elapsed_us", result.timestamp));
        }
        return new JSONObject().put("peers", peers);
    }

    // getScanResults uses location permission even on systems where ranging uses Nearby Devices.
    @SuppressLint("MissingPermission")
    private List<ScanResult> wifiScanResults() throws SensorServer.ApiException {
        requirePermission(Manifest.permission.ACCESS_FINE_LOCATION);
        WifiManager wifi = context.getSystemService(WifiManager.class);
        if (wifi == null) throw failure(503, "wifi_unavailable");
        return wifi.getScanResults();
    }

    private boolean granted(String permission) {
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void requirePermission(String permission) throws SensorServer.ApiException {
        if (!granted(permission)) throw failure(403, "permission_required:" + permission);
    }

    static String required(Map<String, String> query, String field) throws SensorServer.ApiException {
        String value = query.get(field);
        if (value == null || value.isBlank()) throw failure(400, "missing_" + field);
        return value;
    }

    static int integer(Map<String, String> query, String field, int fallback, int min, int max)
            throws SensorServer.ApiException {
        String value = query.get(field);
        try {
            int parsed = value == null ? fallback : Integer.parseInt(value);
            if (parsed >= min && parsed <= max) return parsed;
        } catch (NumberFormatException ignored) { }
        throw failure(400, "invalid_" + field);
    }

    static String base64(byte[] data) {
        return Base64.encodeToString(data, Base64.NO_WRAP);
    }

    static <T> T waitFor(CompletableFuture<T> result, int seconds, String timeout) throws Exception {
        try {
            return result.get(seconds, TimeUnit.SECONDS);
        } catch (TimeoutException error) {
            throw failure(504, timeout);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof Exception cause) throw cause;
            throw error;
        }
    }

    static SensorServer.ApiException failure(int status, String code) {
        return new SensorServer.ApiException(status, code);
    }
}

