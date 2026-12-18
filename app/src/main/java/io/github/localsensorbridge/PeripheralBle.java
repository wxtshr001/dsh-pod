package io.github.localsensorbridge;

import static io.github.localsensorbridge.PeripheralFeatures.base64;
import static io.github.localsensorbridge.PeripheralFeatures.failure;
import static io.github.localsensorbridge.PeripheralFeatures.integer;
import static io.github.localsensorbridge.PeripheralFeatures.required;
import static io.github.localsensorbridge.PeripheralFeatures.waitFor;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

// scan() and connect() check runtime permissions before any scanner or GATT operation.
// SensorServer maps SecurityException to 403 if Android revokes the grant mid-operation.
@SuppressLint("MissingPermission")
final class PeripheralBle {
    private static final UUID CLIENT_CONFIG = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final int OP_TIMEOUT = 12;

    private final Context context;
    private final AtomicBoolean scanning = new AtomicBoolean();
    private volatile Map<String, BluetoothDevice> scannedPeers = Map.of();
    private volatile CompletableFuture<Void> activeScan;
    private volatile GattSession activeGatt;
    private volatile boolean cancelled;

    PeripheralBle(Context context) {
        this.context = context;
    }

    void reset() {
        cancelled = false;
    }

    void cancel() {
        cancelled = true;
        CompletableFuture<Void> scan = activeScan;
        if (scan != null) scan.completeExceptionally(failure(409, "ble_cancelled"));
        GattSession session = activeGatt;
        if (session != null) session.cancel();
    }

    JSONObject scan(int seconds) throws Exception {
        require(Manifest.permission.BLUETOOTH_SCAN);
        require(Manifest.permission.BLUETOOTH_CONNECT);
        BluetoothLeScanner scanner = adapter().getBluetoothLeScanner();
        if (scanner == null) throw failure(503, "ble_scanner_unavailable");
        if (!scanning.compareAndSet(false, true)) throw failure(409, "ble_scan_busy");
        CompletableFuture<Void> failed = new CompletableFuture<>();
        activeScan = failed;
        Map<String, ScanResult> results = new HashMap<>();
        ScanCallback callback = new ScanCallback() {
            @Override public void onScanResult(int type, ScanResult result) {
                String address = result.getDevice().getAddress();
                synchronized (results) {
                    if (results.size() < 128 || results.containsKey(address)) results.put(address, result);
                }
            }
            @Override public void onScanFailed(int code) {
                failed.completeExceptionally(failure(503, "ble_scan_failed_" + code));
            }
        };
        boolean started = false;
        try {
            if (cancelled) throw failure(409, "ble_cancelled");
            scanner.startScan(null, new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback);
            started = true;
            if (cancelled) throw failure(409, "ble_cancelled");
            try {
                failed.get(seconds, TimeUnit.SECONDS);
            } catch (TimeoutException elapsed) {
                // The observation window ended normally.
            } catch (java.util.concurrent.ExecutionException error) {
                if (error.getCause() instanceof Exception cause) throw cause;
                throw error;
            }
        } finally {
            activeScan = null;
            try {
                if (started) scanner.stopScan(callback);
            } finally {
                scanning.set(false);
            }
        }
        List<ScanResult> list;
        synchronized (results) {
            list = new ArrayList<>(results.values());
        }
        list.sort(Comparator.comparingInt(ScanResult::getRssi).reversed());
        Map<String, BluetoothDevice> peers = new HashMap<>();
        JSONArray devices = new JSONArray();
        for (ScanResult result : list) {
            BluetoothDevice peer = result.getDevice();
            peers.put(peer.getAddress(), peer);
            JSONObject info = new JSONObject().put("address", peer.getAddress())
                    .put("rssi", result.getRssi()).put("timestamp_ns", result.getTimestampNanos())
                    .put("connectable", result.isConnectable());
            if (result.getScanRecord() != null) {
                info.put("name", result.getScanRecord().getDeviceName())
                        .put("advertisement_base64", base64(result.getScanRecord().getBytes()));
            }
            devices.put(info);
        }
        scannedPeers = peers;
        return new JSONObject().put("devices", devices);
    }

    byte[] read(Map<String, String> query) throws Exception {
        try (GattSession session = connectCharacteristic(query)) {
            if ((session.characteristic.getProperties() & BluetoothGattCharacteristic.PROPERTY_READ) == 0) {
                throw failure(400, "ble_characteristic_not_readable");
            }
            if (!session.gatt.readCharacteristic(session.characteristic)) throw failure(503, "ble_read_start_failed");
            return waitFor(session.read, OP_TIMEOUT, "ble_read_timeout");
        }
    }

    JSONObject write(Map<String, String> query, byte[] value) throws Exception {
        if (value.length == 0 || value.length > 512) throw failure(400, "invalid_ble_value_length");
        try (GattSession session = connectCharacteristic(query)) {
            if ((session.characteristic.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) == 0) {
                throw failure(400, "ble_characteristic_no_acknowledged_write");
            }
            if (!writeCharacteristic(session.gatt, session.characteristic, value)) {
                throw failure(503, "ble_write_start_failed");
            }
            waitFor(session.written, OP_TIMEOUT, "ble_write_timeout");
            return new JSONObject().put("written", value.length);
        }
    }

    void subscribe(Map<String, String> query, SensorServer.Response output) throws Exception {
        int seconds = integer(query, "seconds", 10, 1, 120);
        try (GattSession session = connectCharacteristic(query)) {
            BluetoothGattCharacteristic characteristic = session.characteristic;
            byte[] config;
            if ((characteristic.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                config = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
            } else if ((characteristic.getProperties() & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                config = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
            } else {
                throw failure(400, "ble_characteristic_not_subscribable");
            }
            BluetoothGattDescriptor descriptor = characteristic.getDescriptor(CLIENT_CONFIG);
            if (descriptor == null || !session.gatt.setCharacteristicNotification(characteristic, true)
                    || !writeDescriptor(session.gatt, descriptor, config)) {
                throw failure(503, "ble_subscription_start_failed");
            }
            waitFor(session.configured, OP_TIMEOUT, "ble_subscription_timeout");
            output.stream("application/x-ndjson", stream -> {
                long end = SystemClock.elapsedRealtime() + seconds * 1000L;
                while (SystemClock.elapsedRealtime() < end) {
                    Reading reading = session.notifications.poll(
                            Math.min(end - SystemClock.elapsedRealtime(), 1000), TimeUnit.MILLISECONDS);
                    if (reading == null) {
                        if (session.disconnected.isDone()) break;
                        continue;
                    }
                    JSONObject data = new JSONObject().put("value_base64", base64(reading.value()))
                            .put("timestamp_ns", reading.timestamp());
                    stream.write((data + "\n").getBytes(StandardCharsets.UTF_8));
                    stream.flush();
                }
            });
        }
    }

    JSONObject services(Map<String, String> query) throws Exception {
        try (GattSession session = connect(query)) {
            JSONArray services = new JSONArray();
            for (BluetoothGattService service : session.gatt.getServices()) {
                JSONArray characteristics = new JSONArray();
                for (BluetoothGattCharacteristic item : service.getCharacteristics()) {
                    characteristics.put(new JSONObject().put("uuid", item.getUuid())
                            .put("instance_id", item.getInstanceId()).put("properties", item.getProperties()));
                }
                services.put(new JSONObject().put("uuid", service.getUuid())
                        .put("instance_id", service.getInstanceId()).put("characteristics", characteristics));
            }
            return new JSONObject().put("services", services);
        }
    }

    private BluetoothAdapter adapter() throws SensorServer.ApiException {
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
        if (adapter == null) throw failure(503, "ble_unavailable");
        if (!adapter.isEnabled()) throw failure(503, "bluetooth_disabled");
        return adapter;
    }

    private void require(String permission) throws SensorServer.ApiException {
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            throw failure(403, "permission_required:" + permission);
        }
    }

    private GattSession connectCharacteristic(Map<String, String> query) throws Exception {
        UUID service = parseUuid(query, "service");
        UUID characteristic = parseUuid(query, "characteristic");
        GattSession session = connect(query);
        BluetoothGattService profile = session.gatt.getService(service);
        session.characteristic = profile == null ? null : profile.getCharacteristic(characteristic);
        if (session.characteristic == null) {
            session.close();
            throw failure(404, "ble_characteristic_not_found");
        }
        return session;
    }

    private GattSession connect(Map<String, String> query) throws Exception {
        require(Manifest.permission.BLUETOOTH_CONNECT);
        String address = required(query, "address").toUpperCase(Locale.ROOT);
        if (!BluetoothAdapter.checkBluetoothAddress(address)) throw failure(400, "invalid_ble_address");
        GattSession session = new GattSession();
        activeGatt = session;
        try {
            if (cancelled) throw failure(409, "ble_cancelled");
            BluetoothAdapter adapter = adapter();
            BluetoothDevice peer = scannedPeers.get(address);
            if (peer == null) peer = adapter.getRemoteDevice(address);
            BluetoothGatt gatt = peer.connectGatt(context, false, session.callback, BluetoothDevice.TRANSPORT_LE);
            if (gatt == null) throw failure(503, "ble_connect_start_failed");
            if (!session.attach(gatt) || cancelled) throw failure(409, "ble_cancelled");
            waitFor(session.connected, OP_TIMEOUT, "ble_connect_timeout");
            if (cancelled) throw failure(409, "ble_cancelled");
            if (!gatt.discoverServices()) throw failure(503, "ble_discover_start_failed");
            waitFor(session.discovered, OP_TIMEOUT, "ble_discover_timeout");
            return session;
        } catch (Exception error) {
            session.close();
            throw error;
        }
    }

    private static UUID parseUuid(Map<String, String> query, String field) throws SensorServer.ApiException {
        String text = required(query, field);
        if (text.matches("[0-9a-fA-F]{4}")) text = "0000" + text + "-0000-1000-8000-00805f9b34fb";
        if (!text.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
            throw failure(400, "invalid_ble_" + field + "_uuid");
        }
        return UUID.fromString(text);
    }

    @SuppressWarnings("deprecation")
    private static boolean writeCharacteristic(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic,
                                               byte[] value) {
        if (Build.VERSION.SDK_INT >= 33) {
            return gatt.writeCharacteristic(characteristic, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                    == BluetoothStatusCodes.SUCCESS;
        }
        characteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        return characteristic.setValue(value) && gatt.writeCharacteristic(characteristic);
    }

    @SuppressWarnings("deprecation")
    private static boolean writeDescriptor(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, byte[] value) {
        if (Build.VERSION.SDK_INT >= 33) return gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS;
        return descriptor.setValue(value) && gatt.writeDescriptor(descriptor);
    }

    private record Reading(byte[] value, long timestamp) { }

    private final class GattSession implements AutoCloseable {
        private BluetoothGatt gatt;
        private boolean closed;
        private volatile BluetoothGattCharacteristic characteristic;
        private final CompletableFuture<Void> connected = new CompletableFuture<>();
        private final CompletableFuture<Void> discovered = new CompletableFuture<>();
        private final CompletableFuture<byte[]> read = new CompletableFuture<>();
        private final CompletableFuture<Void> written = new CompletableFuture<>();
        private final CompletableFuture<Void> configured = new CompletableFuture<>();
        private final CompletableFuture<Void> disconnected = new CompletableFuture<>();
        private final ArrayBlockingQueue<Reading> notifications = new ArrayBlockingQueue<>(64);

        @SuppressWarnings("deprecation")
        private final BluetoothGattCallback callback = new BluetoothGattCallback() {
            @Override public void onConnectionStateChange(BluetoothGatt gatt, int status, int state) {
                if (status == BluetoothGatt.GATT_SUCCESS && state == BluetoothProfile.STATE_CONNECTED) {
                    connected.complete(null);
                } else if (status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED) {
                    SensorServer.ApiException error = failure(503, "ble_disconnected_" + status);
                    connected.completeExceptionally(error);
                    discovered.completeExceptionally(error);
                    read.completeExceptionally(error);
                    written.completeExceptionally(error);
                    configured.completeExceptionally(error);
                    disconnected.complete(null);
                }
            }

            @Override public void onServicesDiscovered(BluetoothGatt gatt, int status) {
                finish(discovered, null, status, "ble_discover");
            }

            @Override public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic item,
                                                       byte[] data, int status) {
                if (matches(item)) finish(read, data == null ? new byte[0] : data.clone(), status, "ble_read");
            }

            @Override public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic item, int status) {
                if (Build.VERSION.SDK_INT < 33 && matches(item)) {
                    byte[] value = item.getValue();
                    finish(read, value == null ? new byte[0] : value.clone(), status, "ble_read");
                }
            }

            @Override public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic item, int status) {
                if (matches(item)) finish(written, null, status, "ble_write");
            }

            @Override public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
                if (CLIENT_CONFIG.equals(descriptor.getUuid()) && matches(descriptor.getCharacteristic())) {
                    finish(configured, null, status, "ble_subscription");
                }
            }

            @Override public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic item,
                                                          byte[] value) {
                if (matches(item)) enqueue(value);
            }

            @Override public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic item) {
                if (Build.VERSION.SDK_INT < 33 && matches(item)) enqueue(item.getValue());
            }

            private boolean matches(BluetoothGattCharacteristic item) {
                BluetoothGattCharacteristic expected = characteristic;
                return expected != null && expected.getUuid().equals(item.getUuid())
                        && expected.getInstanceId() == item.getInstanceId()
                        && expected.getService().getUuid().equals(item.getService().getUuid());
            }

            private void enqueue(byte[] value) {
                if (value == null) return;
                Reading reading = new Reading(value.clone(), SystemClock.elapsedRealtimeNanos());
                if (!notifications.offer(reading)) {
                    notifications.poll();
                    notifications.offer(reading);
                }
            }
        };

        private static <T> void finish(CompletableFuture<T> result, T value, int status, String operation) {
            if (status == BluetoothGatt.GATT_SUCCESS) result.complete(value);
            else result.completeExceptionally(failure(503, operation + "_failed_" + status));
        }

        synchronized boolean attach(BluetoothGatt connectedGatt) {
            if (closed) {
                try {
                    connectedGatt.disconnect();
                } finally {
                    connectedGatt.close();
                }
                return false;
            }
            gatt = connectedGatt;
            return true;
        }

        void cancel() {
            SensorServer.ApiException error = failure(409, "ble_cancelled");
            connected.completeExceptionally(error);
            discovered.completeExceptionally(error);
            read.completeExceptionally(error);
            written.completeExceptionally(error);
            configured.completeExceptionally(error);
            close();
        }

        @Override public synchronized void close() {
            if (closed) return;
            closed = true;
            if (activeGatt == this) activeGatt = null;
            BluetoothGatt current = gatt;
            gatt = null;
            if (current == null) return;
            try {
                current.disconnect();
            } finally {
                current.close();
            }
        }
    }
}
