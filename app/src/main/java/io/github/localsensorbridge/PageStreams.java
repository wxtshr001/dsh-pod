package io.github.localsensorbridge;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Foreground-only streams for a managed page. All Android resources live on the UI thread. */
final class PageStreams {
    static final int LOCATION_PERMISSION_REQUEST = 78;
    private static final String ACCEPTED = "{\"accepted\":true}";
    private static final String INVALID = "{\"error\":\"invalid_parameters\"}";
    private static final long SENSOR_INTERVAL_MS = 250;
    private static final long TOTAL_INTERVAL_MS = 100;
    private static final long LOCATION_INTERVAL_MS = 5000;

    private final Activity activity;
    private final PagePermissions permissionGate;
    private final BooleanSupplier authorized;
    private final Consumer<String> emit;
    private final SensorManager sensors;
    private final LocationManager locations;
    private final Map<String, SensorEventListener> listeners = new HashMap<>();
    private final AtomicLong generation = new AtomicLong();
    private LocationListener locationListener;
    private AlertDialog locationDialog;
    // Allow a burst for simultaneous readings. A global minimum gap would starve
    // the second sensor when the platform delivers both on the same clock tick.
    private long windowStart;
    private int delivered;
    private String locationPermissionResult;
    private boolean closed;

    PageStreams(Activity activity, PagePermissions permissionGate, BooleanSupplier authorized, Consumer<String> emit) {
        this.activity = activity;
        this.permissionGate = permissionGate;
        this.authorized = authorized;
        this.emit = emit;
        sensors = (SensorManager) activity.getSystemService(Context.SENSOR_SERVICE);
        locations = (LocationManager) activity.getSystemService(Context.LOCATION_SERVICE);
    }

    /** Called by the bridge after capability, foreground and tap checks. */
    String control(String action, String payload) {
        String type = type(payload);
        if (type == null || !("start".equals(action) || "stop".equals(action))) return INVALID;
        long current = generation.get();
        activity.runOnUiThread(() -> {
            if (closed || current != generation.get() || !authorized.getAsBoolean()) return;
            if ("stop".equals(action)) stop(type, true);
            else if ("location".equals(type)) confirmLocation();
            else startSensor(type);
        });
        return ACCEPTED;
    }

    static String type(String payload) {
        try {
            if (payload == null || payload.length() > 128) return null;
            JSONObject args = new JSONObject(payload);
            if (args.length() != 1 || !(args.opt("type") instanceof String)) return null;
            String type = args.getString("type");
            return "location".equals(type) || sensorType(type) != -1 ? type : null;
        } catch (Exception e) { return null; }
    }

    static int sensorType(String type) {
        return switch (type) {
            case "accelerometer" -> Sensor.TYPE_ACCELEROMETER;
            case "gyroscope" -> Sensor.TYPE_GYROSCOPE;
            case "magnetometer" -> Sensor.TYPE_MAGNETIC_FIELD;
            case "light" -> Sensor.TYPE_LIGHT;
            case "proximity" -> Sensor.TYPE_PROXIMITY;
            case "pressure" -> Sensor.TYPE_PRESSURE;
            default -> -1;
        };
    }

    boolean hasSupportedSensor() {
        if (sensors == null) return false;
        for (String type : new String[]{"accelerometer", "gyroscope", "magnetometer", "light", "proximity", "pressure"}) {
            if (sensors.getDefaultSensor(sensorType(type)) != null) return true;
        }
        return false;
    }

    private void startSensor(String type) {
        if (listeners.containsKey(type)) { state(type, "started", null); return; }
        Sensor sensor = sensors == null ? null : sensors.getDefaultSensor(sensorType(type));
        if (sensor == null) { state(type, "error", "unavailable"); return; }
        SensorEventListener listener = new SensorEventListener() {
            private long last;
            @Override public void onAccuracyChanged(Sensor s, int accuracy) { }
            @Override public void onSensorChanged(SensorEvent event) {
                if (listeners.get(type) != this || !authorized.getAsBoolean()) return;
                long now = SystemClock.elapsedRealtime();
                if (now - last < SENSOR_INTERVAL_MS) return;
                if (now - windowStart >= 1000) { windowStart = now; delivered = 0; }
                if (delivered >= 1000 / TOTAL_INTERVAL_MS) return;
                int count = ("light".equals(type) || "pressure".equals(type) || "proximity".equals(type)) ? 1 : 3;
                if (event.values.length < count) return;
                try {
                    JSONArray values = new JSONArray();
                    for (int i = 0; i < count; i++) {
                        if (!Float.isFinite(event.values[i])) return;
                        values.put((double) event.values[i]);
                    }
                    last = now;
                    delivered++;
                    send(new JSONObject().put("type", type).put("state", "sample").put("values", values));
                } catch (Exception ignored) { }
            }
        };
        try {
            // UI looper callbacks make unregistering and page lifetime checks serial.
            if (!sensors.registerListener(listener, sensor, 250000)) {
                state(type, "error", "unavailable"); return;
            }
            listeners.put(type, listener);
            state(type, "started", null);
        } catch (RuntimeException e) {
            try { sensors.unregisterListener(listener); } catch (RuntimeException ignored) { }
            state(type, "error", "unavailable");
        }
    }

    private void confirmLocation() {
        if (locationListener != null) { state("location", "started", null); return; }
        if (!permissionGate.begin(LOCATION_PERMISSION_REQUEST)) {
            state("location", "error", "busy"); return;
        }
        locationDialog = new AlertDialog.Builder(activity)
                .setTitle("允许此页面使用位置？")
                .setMessage("仅在此页面位于前台时持续获取位置。离开页面后将停止。")
                .setPositiveButton("允许", (dialog, which) -> {
                    locationDialog = null;
                    if (!authorized.getAsBoolean() || closed) {
                        permissionGate.finish(LOCATION_PERMISSION_REQUEST);
                        return;
                    }
                    if (!hasLocationPermission()) {
                        try {
                            activity.requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION}, LOCATION_PERMISSION_REQUEST);
                        } catch (RuntimeException e) {
                            permissionGate.finish(LOCATION_PERMISSION_REQUEST);
                            state("location", "error", "permission_unavailable");
                        }
                    } else {
                        permissionGate.finish(LOCATION_PERMISSION_REQUEST);
                        startLocation();
                    }
                })
                .setNegativeButton("取消", (dialog, which) -> {
                    locationDialog = null;
                    permissionGate.finish(LOCATION_PERMISSION_REQUEST);
                    state("location", "error", "cancelled");
                })
                .setOnCancelListener(dialog -> {
                    locationDialog = null;
                    permissionGate.finish(LOCATION_PERMISSION_REQUEST);
                    state("location", "error", "cancelled");
                }).create();
        try { locationDialog.show(); }
        catch (RuntimeException unavailable) {
            locationDialog = null;
            permissionGate.finish(LOCATION_PERMISSION_REQUEST);
            state("location", "error", "permission_unavailable");
        }
    }

    private boolean hasLocationPermission() {
        return activity.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /** Call from Activity.onRequestPermissionsResult; result never restarts a subscription. */
    void permissionResult(int requestCode, int[] grants) {
        if (requestCode != LOCATION_PERMISSION_REQUEST || !permissionGate.finish(requestCode) || closed) return;
        locationPermissionResult = hasLocationPermission() ? "permission_granted"
                : grants == null || grants.length == 0 ? "cancelled" : "permission_denied";
        deliverPermissionResult();
    }

    // The Android permission dialog can return before the WebView has resumed.
    void deliverPermissionResult() {
        if (closed || locationPermissionResult == null || !authorized.getAsBoolean()) return;
        String result = locationPermissionResult;
        locationPermissionResult = null;
        if ("permission_granted".equals(result)) state("location", result, null);
        else state("location", "error", result);
    }

    private void startLocation() {
        if (locations == null) { state("location", "error", "unavailable"); return; }
        LocationListener listener = new LocationListener() {
            private long last;
            @Override public void onLocationChanged(Location location) {
                if (locationListener != this || !authorized.getAsBoolean() || !hasLocationPermission()) return;
                long now = SystemClock.elapsedRealtime();
                if (now - last < LOCATION_INTERVAL_MS) return;
                double lat = location.getLatitude(), lon = location.getLongitude();
                if (!Double.isFinite(lat) || !Double.isFinite(lon) || lat < -90 || lat > 90 || lon < -180 || lon > 180) return;
                try {
                    JSONObject message = new JSONObject().put("type", "location").put("state", "sample")
                            .put("latitude", lat).put("longitude", lon);
                    if (location.hasAccuracy() && Float.isFinite(location.getAccuracy()) && location.getAccuracy() >= 0)
                        message.put("accuracy", (double) location.getAccuracy());
                    last = now;
                    send(message);
                } catch (Exception ignored) { }
            }
        };
        try {
            boolean registered = false;
            if (locations.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
                    && (activity.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    || activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED)) {
                locations.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, LOCATION_INTERVAL_MS, 0, listener, Looper.getMainLooper());
                registered = true;
            }
            if (activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    && locations.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, LOCATION_INTERVAL_MS, 0, listener, Looper.getMainLooper());
                registered = true;
            }
            if (!registered) { state("location", "error", "unavailable"); return; }
            locationListener = listener;
            state("location", "started", null);
        } catch (RuntimeException e) {
            try { locations.removeUpdates(listener); } catch (RuntimeException ignored) { }
            state("location", "error", "unavailable");
        }
    }

    private void stop(String type, boolean notify) {
        if ("location".equals(type)) {
            if (locationDialog != null) {
                locationDialog.dismiss();
                locationDialog = null;
                permissionGate.finish(LOCATION_PERMISSION_REQUEST);
            }
            if (locationListener != null && locations != null) {
                try { locations.removeUpdates(locationListener); } catch (RuntimeException ignored) { }
                locationListener = null;
            }
        } else {
            SensorEventListener listener = listeners.remove(type);
            if (listener != null && sensors != null) {
                try { sensors.unregisterListener(listener); } catch (RuntimeException ignored) { }
            }
        }
        if (notify) state(type, "stopped", null);
    }

    /** UI thread: call on pause and before any top-level page navigation. */
    void stopAll() {
        generation.incrementAndGet();
        for (String type : listeners.keySet().toArray(new String[0])) stop(type, false);
        stop("location", false);
    }

    /** UI thread: call before destroying the WebView. */
    void close() { stopAll(); closed = true; }

    private void state(String type, String state, String error) {
        try {
            JSONObject value = new JSONObject().put("type", type).put("state", state);
            if (error != null) value.put("error", error);
            send(value);
        } catch (Exception ignored) { }
    }

    private void send(JSONObject event) {
        if (!closed && authorized.getAsBoolean()) emit.accept(event.toString());
    }
}
