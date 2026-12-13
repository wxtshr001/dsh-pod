package io.github.localsensorbridge;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioAttributes;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.VibratorManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class DeviceFeatures implements AutoCloseable {
    private static final String NDJSON = "application/x-ndjson";
    private static final String ANDROID_SENSOR = "android.sensor.";
    private static final List<String> LOCATION_PROVIDERS = List.of("gps", "network", "fused", "passive");
    private static final int MAX_STREAM_SECONDS = 300;
    private static final int HEARTBEAT_MS = 3000;

    private final Context context;
    private final SensorManager sensors;
    private final LocationManager location;
    private final CameraManager cameras;
    private final VibratorManager vibrators;
    private final Handler callbacks = new Handler(Looper.getMainLooper());
    private String enabledTorchId;

    DeviceFeatures(Context context) {
        this.context = context;
        sensors = context.getSystemService(SensorManager.class);
        location = context.getSystemService(LocationManager.class);
        cameras = context.getSystemService(CameraManager.class);
        vibrators = context.getSystemService(VibratorManager.class);
    }

    JSONObject capabilities(JSONArray errors) throws Exception {
        JSONArray providers = new JSONArray();
        if (location != null) {
            for (String provider : LOCATION_PROVIDERS) {
                if (SensorServer.probe(errors, "location_providers_probe_failed", false,
                        () -> location.hasProvider(provider))) providers.put(provider);
            }
        }
        JSONArray availableSensors = new JSONArray();
        if (sensors != null) {
            List<Sensor> found = SensorServer.probe(errors, "device_sensors_probe_failed", List.of(),
                    () -> sensors.getSensorList(Sensor.TYPE_ALL));
            if (found != null) for (Sensor sensor : found) {
                JSONObject description = SensorServer.probe(errors, "device_sensors_probe_failed", null,
                        () -> sensorDescription(sensor));
                if (description != null) availableSensors.put(description);
            }
        }
        return new JSONObject()
                .put("sensors", availableSensors)
                .put("location", new JSONObject()
                        .put("providers", providers)
                        .put("enabled", location != null && SensorServer.probe(errors,
                                "location_enabled_probe_failed", false, location::isLocationEnabled))
                        .put("coarse_permission", SensorServer.probe(errors, "location_permission_probe_failed", false,
                                () -> permitted(Manifest.permission.ACCESS_COARSE_LOCATION)))
                        .put("fine_permission", SensorServer.probe(errors, "location_permission_probe_failed", false,
                                () -> permitted(Manifest.permission.ACCESS_FINE_LOCATION))))
                .put("torch", SensorServer.probe(errors, "torch_probe_failed", false,
                        () -> context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)))
                .put("vibration", vibrators != null && SensorServer.probe(errors, "vibration_probe_failed", false,
                        () -> vibrators.getDefaultVibrator().hasVibrator()))
                .put("device_status", true);
    }

    boolean handle(String method, String path, Map<String, String> query, byte[] body,
                   SensorServer.Response output) throws Exception {
        switch (method + " " + path) {
            case "GET /v1/sensors" -> output.json(new JSONObject().put("sensors", sensorList()));
            case "GET /v1/sensors/sample" -> output.json(sampleSensor(query));
            case "GET /v1/sensors/stream" -> streamSensor(query, output);
            case "GET /v1/location" -> output.json(currentLocation(query));
            case "GET /v1/location/stream" -> streamLocation(query, output);
            case "GET /v1/device/status" -> output.json(deviceStatus());
            case "GET /v1/device/stream" -> streamStatus(query, output);
            case "POST /v1/torch" -> {
                String value = query.get("enabled");
                if (!"true".equals(value) && !"false".equals(value)) {
                    throw new SensorServer.ApiException(400, "invalid_enabled");
                }
                boolean enabled = Boolean.parseBoolean(value);
                setTorch(enabled);
                output.json(new JSONObject().put("enabled", enabled));
            }
            case "POST /v1/vibrate" -> {
                int milliseconds = integer(query, "milliseconds", 150, 1, 1000);
                vibrate(milliseconds);
                output.json(new JSONObject().put("milliseconds", milliseconds));
            }
            default -> { return false; }
        }
        return true;
    }

    private JSONArray sensorList() throws Exception {
        JSONArray results = new JSONArray();
        if (sensors != null) {
            for (Sensor sensor : sensors.getSensorList(Sensor.TYPE_ALL)) {
                results.put(sensorDescription(sensor));
            }
        }
        return results;
    }

    private JSONObject sensorDescription(Sensor sensor) throws Exception {
        String type = sensor.getStringType();
        String simpleType = type.startsWith(ANDROID_SENSOR) ? type.substring(ANDROID_SENSOR.length()) : type;
        return new JSONObject()
                .put("id", sensor.getId())
                .put("type", simpleType)
                .put("android_type", type)
                .put("type_id", sensor.getType())
                .put("name", sensor.getName())
                .put("vendor", sensor.getVendor())
                .put("reporting_mode", sensor.getReportingMode())
                .put("min_delay_us", sensor.getMinDelay())
                .put("max_delay_us", sensor.getMaxDelay())
                .put("resolution", finite(sensor.getResolution()))
                .put("maximum_range", finite(sensor.getMaximumRange()))
                .put("wake_up", sensor.isWakeUpSensor())
                .put("permission_granted", !isStepSensor(sensor) || permitted(Manifest.permission.ACTIVITY_RECOGNITION));
    }

    private Sensor selectSensor(Map<String, String> query) throws Exception {
        if (sensors == null) throw new SensorServer.ApiException(404, "sensor_unavailable");
        String type = query.getOrDefault("type", "accelerometer");
        if (type.equals("compass") || type.equals("magnetometer")) type = "magnetic_field";
        if (type.equals("barometer")) type = "pressure";
        String name = query.get("name");
        Sensor match = null;
        if (query.containsKey("id")) {
            int id = integer(query, "id", 0, Integer.MIN_VALUE, Integer.MAX_VALUE);
            if (id == 0 || id == -1) throw new SensorServer.ApiException(400, "use_sensor_type_and_name");
            for (Sensor sensor : sensors.getSensorList(Sensor.TYPE_ALL)) {
                if (sensor.getId() == id) {
                    match = sensor;
                    break;
                }
            }
        } else {
            for (Sensor sensor : sensors.getSensorList(Sensor.TYPE_ALL)) {
                if (!type.equals(sensor.getStringType())
                        && !sensor.getStringType().equals(ANDROID_SENSOR + type)
                        && !type.equals(Integer.toString(sensor.getType()))) continue;
                if (name != null && !name.equals(sensor.getName())) continue;
                Sensor preferred = name == null ? sensors.getDefaultSensor(sensor.getType()) : null;
                match = preferred != null ? preferred : sensor;
                break;
            }
        }
        if (match == null) throw new SensorServer.ApiException(404, "sensor_unavailable");
        if (isStepSensor(match) && !permitted(Manifest.permission.ACTIVITY_RECOGNITION)) {
            throw new SensorServer.ApiException(403, "activity_recognition_permission_required");
        }
        return match;
    }

    private JSONObject sampleSensor(Map<String, String> query) throws Exception {
        Sensor sensor = selectSensor(query);
        int count = integer(query, "count", 8, 1, 200);
        int hz = integer(query, "hz", 25, 1, 200);
        int timeout = integer(query, "timeout", Math.min(30, 2 + count / hz), 1, 30);
        boolean trigger = sensor.getReportingMode() == Sensor.REPORTING_MODE_ONE_SHOT;
        int expectedCount = trigger ? 1 : count;
        long deadline = now() + TimeUnit.SECONDS.toMillis(timeout);
        JSONArray results = new JSONArray();
        try (SensorSubscription subscription = new SensorSubscription(sensor, hz)) {
            while (results.length() < expectedCount) {
                Sample next = subscription.queue.poll(Math.max(0, deadline - now()), TimeUnit.MILLISECONDS);
                if (next == null) break;
                results.put(next.json());
            }
        }
        if (results.length() == 0) throw new SensorServer.ApiException(504, "sensor_sample_timeout");
        return new JSONObject().put("sensor", sensorDescription(sensor))
                .put("samples", results).put("complete", results.length() == expectedCount);
    }

    private void streamSensor(Map<String, String> query, SensorServer.Response response) throws Exception {
        Sensor sensor = selectSensor(query);
        int hz = integer(query, "hz", 25, 1, 200);
        int seconds = integer(query, "seconds", 20, 1, MAX_STREAM_SECONDS);
        boolean trigger = sensor.getReportingMode() == Sensor.REPORTING_MODE_ONE_SHOT;
        try (SensorSubscription subscription = new SensorSubscription(sensor, hz)) {
            response.stream(NDJSON, stream -> {
                long deadline = now() + TimeUnit.SECONDS.toMillis(seconds);
                while (now() < deadline) {
                    Sample next = subscription.queue.poll(pollTimeout(deadline), TimeUnit.MILLISECONDS);
                    if (next == null) {
                        if (now() < deadline) line(stream, heartbeat());
                    } else {
                        line(stream, next.json());
                        if (trigger) break;
                    }
                }
            });
        }
    }

    private record Sample(long timestamp, int accuracy, float[] values) {
        JSONObject json() throws Exception {
            JSONArray data = new JSONArray();
            for (float value : values) data.put(finite(value));
            return new JSONObject().put("event", "sample").put("timestamp_ns", timestamp)
                    .put("accuracy", accuracy).put("values", data);
        }
    }

    private final class SensorSubscription implements AutoCloseable {
        private final Sensor sensor;
        private final SensorEventListener listener;
        private final TriggerEventListener triggerListener;
        private final ArrayBlockingQueue<Sample> queue = new ArrayBlockingQueue<>(200);

        SensorSubscription(Sensor sensor, int hz) throws Exception {
            this.sensor = sensor;
            boolean registered;
            if (sensor.getReportingMode() == Sensor.REPORTING_MODE_ONE_SHOT) {
                listener = null;
                triggerListener = new TriggerEventListener() {
                    @Override public void onTrigger(TriggerEvent event) {
                        queue.offer(new Sample(event.timestamp, 0, event.values.clone()));
                    }
                };
                registered = sensors.requestTriggerSensor(triggerListener, sensor);
            } else {
                triggerListener = null;
                boolean rotation = switch (sensor.getType()) {
                    case Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR,
                            Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR -> true;
                    default -> false;
                };
                SensorSamples samples = new SensorSamples(rotation,
                        sensor.getReportingMode() == Sensor.REPORTING_MODE_CONTINUOUS ? hz : 0);
                listener = new SensorEventListener() {
                    @Override public void onSensorChanged(SensorEvent event) {
                        if (!samples.accept(event.timestamp, event.values)) return;
                        Sample item = new Sample(event.timestamp, event.accuracy, event.values.clone());
                        if (!queue.offer(item)) {
                            queue.poll();
                            queue.offer(item);
                        }
                    }

                    @Override public void onAccuracyChanged(Sensor changed, int accuracy) { }
                };
                registered = sensors.registerListener(listener, sensor, 1_000_000 / hz, callbacks);
            }
            if (!registered) throw new SensorServer.ApiException(503, "sensor_registration_failed");
        }

        @Override public void close() {
            if (triggerListener != null) sensors.cancelTriggerSensor(triggerListener, sensor);
            if (listener != null) sensors.unregisterListener(listener, sensor);
        }
    }

    private String locationProvider(Map<String, String> query) throws Exception {
        if (!permitted(Manifest.permission.ACCESS_COARSE_LOCATION)
                && !permitted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            throw new SensorServer.ApiException(403, "location_permission_required");
        }
        String provider = query.getOrDefault("provider", "gps");
        if (!LOCATION_PROVIDERS.contains(provider)) throw new SensorServer.ApiException(400, "invalid_provider");
        if (provider.equals("gps") && !permitted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            throw new SensorServer.ApiException(403, "precise_location_permission_required");
        }
        if (location == null || !location.hasProvider(provider)) {
            throw new SensorServer.ApiException(404, "location_provider_unavailable");
        }
        if (!location.isLocationEnabled() || !location.isProviderEnabled(provider)) {
            throw new SensorServer.ApiException(503, "location_provider_disabled");
        }
        return provider;
    }

    @SuppressLint("MissingPermission")
    private JSONObject currentLocation(Map<String, String> query) throws Exception {
        String provider = locationProvider(query);
        int timeout = integer(query, "timeout", 10, 1, 30);
        CompletableFuture<Location> fix = new CompletableFuture<>();
        CancellationSignal cancel = new CancellationSignal();
        try {
            location.getCurrentLocation(provider, cancel, context.getMainExecutor(), fix::complete);
            Location result = fix.get(timeout, TimeUnit.SECONDS);
            if (result != null) return locationJson(result);
        } catch (TimeoutException ignored) {
            // Represent both an empty fix and a local timeout with the same status.
        } finally {
            cancel.cancel();
        }
        throw new SensorServer.ApiException(504, "location_fix_timeout");
    }

    @SuppressLint("MissingPermission")
    private void streamLocation(Map<String, String> query, SensorServer.Response response) throws Exception {
        String provider = locationProvider(query);
        int seconds = integer(query, "seconds", 20, 1, MAX_STREAM_SECONDS);
        int interval = integer(query, "interval_ms", 1000, 100, 60_000);
        ArrayBlockingQueue<Location> queue = new ArrayBlockingQueue<>(4);
        LocationListener listener = fix -> {
            if (!queue.offer(fix)) {
                queue.poll();
                queue.offer(fix);
            }
        };
        location.requestLocationUpdates(provider, interval, 0f, context.getMainExecutor(), listener);
        try {
            response.stream(NDJSON, stream -> {
                long deadline = now() + TimeUnit.SECONDS.toMillis(seconds);
                while (now() < deadline) {
                    Location fix = queue.poll(pollTimeout(deadline), TimeUnit.MILLISECONDS);
                    if (fix != null) line(stream, locationJson(fix));
                    else if (now() < deadline) line(stream, heartbeat());
                }
            });
        } finally {
            location.removeUpdates(listener);
        }
    }

    private static JSONObject locationJson(Location fix) throws Exception {
        return new JSONObject().put("event", "location").put("provider", fix.getProvider())
                .put("latitude", finite(fix.getLatitude())).put("longitude", finite(fix.getLongitude()))
                .put("altitude_m", fix.hasAltitude() ? finite(fix.getAltitude()) : JSONObject.NULL)
                .put("accuracy_m", fix.hasAccuracy() ? finite(fix.getAccuracy()) : JSONObject.NULL)
                .put("speed_m_s", fix.hasSpeed() ? finite(fix.getSpeed()) : JSONObject.NULL)
                .put("bearing_deg", fix.hasBearing() ? finite(fix.getBearing()) : JSONObject.NULL)
                .put("timestamp_ns", fix.getElapsedRealtimeNanos()).put("unix_time_ms", fix.getTime());
    }

    private JSONObject deviceStatus() throws Exception {
        PowerManager power = context.getSystemService(PowerManager.class);
        JSONObject powerStatus = new JSONObject();
        if (power != null) {
            powerStatus.put("thermal_status", power.getCurrentThermalStatus())
                    .put("power_save", power.isPowerSaveMode()).put("interactive", power.isInteractive())
                    .put("idle", power.isDeviceIdleMode());
        }
        return new JSONObject().put("event", "status").put("timestamp_ns", SystemClock.elapsedRealtimeNanos())
                .put("battery", batteryStatus()).put("power", powerStatus).put("network", networkStatus());
    }

    private JSONObject batteryStatus() throws Exception {
        JSONObject result = new JSONObject();
        Intent state = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (state != null) {
            int level = state.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = state.getIntExtra(BatteryManager.EXTRA_SCALE, 0);
            int temperature = state.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            int status = state.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
            result.put("level_percent", level >= 0 && scale > 0 ? 100.0 * level / scale : JSONObject.NULL)
                    .put("temperature_c", temperature == Integer.MIN_VALUE ? JSONObject.NULL : temperature / 10.0)
                    .put("status", status).put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING
                            || status == BatteryManager.BATTERY_STATUS_FULL)
                    .put("plugged", state.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0))
                    .put("voltage_mv", state.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0));
        }
        BatteryManager battery = context.getSystemService(BatteryManager.class);
        if (battery != null) {
            int current = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            result.put("current_ua", current == Integer.MIN_VALUE ? JSONObject.NULL : current);
        }
        return result;
    }

    @SuppressLint("MissingPermission")
    private JSONObject networkStatus() throws Exception {
        if (!permitted(Manifest.permission.ACCESS_NETWORK_STATE)) return new JSONObject();
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        NetworkCapabilities caps = manager == null ? null : manager.getNetworkCapabilities(manager.getActiveNetwork());
        JSONArray transports = new JSONArray();
        if (caps != null) {
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transports.put("wifi");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transports.put("cellular");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transports.put("ethernet");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH)) transports.put("bluetooth");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transports.put("vpn");
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)) transports.put("usb");
        }
        return new JSONObject().put("connected", caps != null).put("transports", transports)
                .put("validated", caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                .put("metered", caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
    }

    private void streamStatus(Map<String, String> query, SensorServer.Response response) throws Exception {
        int seconds = integer(query, "seconds", 20, 1, MAX_STREAM_SECONDS);
        int interval = integer(query, "interval_ms", 1000, 250, HEARTBEAT_MS);
        response.stream(NDJSON, stream -> {
            long deadline = now() + TimeUnit.SECONDS.toMillis(seconds);
            while (now() < deadline) {
                line(stream, deviceStatus());
                Thread.sleep(Math.max(0, Math.min(interval, deadline - now())));
            }
        });
    }

    @SuppressLint("MissingPermission")
    private synchronized void setTorch(boolean enabled) throws Exception {
        if (!permitted(Manifest.permission.CAMERA)) throw new SensorServer.ApiException(403, "camera_permission_required");
        String camera = enabledTorchId;
        if (camera == null && cameras != null) {
            for (String id : cameras.getCameraIdList()) {
                CameraCharacteristics characteristics = cameras.getCameraCharacteristics(id);
                if (!Boolean.TRUE.equals(characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) continue;
                camera = id;
                if (Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK).equals(
                        characteristics.get(CameraCharacteristics.LENS_FACING))) break;
            }
        }
        if (camera == null) throw new SensorServer.ApiException(404, "torch_unavailable");
        cameras.setTorchMode(camera, enabled);
        enabledTorchId = enabled ? camera : null;
    }

    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    private void vibrate(int milliseconds) throws Exception {
        if (!permitted(Manifest.permission.VIBRATE)) throw new SensorServer.ApiException(403, "vibration_permission_required");
        if (vibrators == null || !vibrators.getDefaultVibrator().hasVibrator()) {
            throw new SensorServer.ApiException(404, "vibration_unavailable");
        }
        VibrationEffect effect = VibrationEffect.createOneShot(milliseconds, VibrationEffect.DEFAULT_AMPLITUDE);
        // The Ubuntu client can request this alert while the bridge Activity is hidden.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrators.getDefaultVibrator().vibrate(effect,
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION));
        } else {
            vibrators.getDefaultVibrator().vibrate(effect,
                    new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build());
        }
    }

    private boolean permitted(String permission) {
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean isStepSensor(Sensor sensor) {
        return sensor.getType() == Sensor.TYPE_STEP_COUNTER || sensor.getType() == Sensor.TYPE_STEP_DETECTOR;
    }

    private static Object finite(double value) {
        return Double.isFinite(value) ? value : JSONObject.NULL;
    }

    private static long now() {
        return SystemClock.elapsedRealtime();
    }

    private static long pollTimeout(long deadline) {
        return Math.max(0, Math.min(HEARTBEAT_MS, deadline - now()));
    }

    private static JSONObject heartbeat() throws Exception {
        return new JSONObject().put("event", "heartbeat").put("timestamp_ns", SystemClock.elapsedRealtimeNanos());
    }

    private static void line(OutputStream output, JSONObject event) throws Exception {
        output.write((event + "\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    private static int integer(Map<String, String> query, String name, int fallback, int min, int max) throws Exception {
        String input = query.get(name);
        if (input == null) return fallback;
        try {
            int value = Integer.parseInt(input);
            if (value >= min && value <= max) return value;
        } catch (NumberFormatException ignored) { }
        throw new SensorServer.ApiException(400, "invalid_" + name);
    }

    @Override public synchronized void close() {
        if (enabledTorchId == null) return;
        try {
            cameras.setTorchMode(enabledTorchId, false);
        } catch (Exception ignored) {
            // Another camera client can take control before the bridge stops.
        } finally {
            enabledTorchId = null;
        }
    }
}
