package io.github.localsensorbridge;

import android.content.Context;
import android.content.pm.FeatureInfo;
import android.content.pm.PackageManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Map;

final class ComputeFeatures {
    interface NpuBackend {
        JSONObject status() throws Exception;
        JSONObject selfTest() throws Exception;
        JSONArray models() throws Exception;
        JSONObject infer(String model, JSONObject inputs) throws Exception;
    }

    private final Context context;
    private final NpuBackend npu;
    private final String npuState;

    ComputeFeatures(Context context) {
        this.context = context;
        NpuBackend backend = null;
        String state = "not_packaged";
        try {
            Class<?> optional = Class.forName("io.github.localsensorbridge.ComputeQnnBackend");
            backend = (NpuBackend) optional.getConstructor(Context.class).newInstance(context);
            state = "packaged";
        } catch (ClassNotFoundException ignored) {
            // The default build runs on phones without the optional Qualcomm runtime.
        } catch (ReflectiveOperationException | LinkageError error) {
            state = "load_failed";
            Log.w("PhoneHwCompute", "Could not initialize the optional QNN adapter", error);
        }
        npu = backend;
        npuState = state;
    }

    private JSONObject vulkanStatus(JSONArray errors) throws Exception {
        PackageManager packageManager = context.getPackageManager();
        return vulkanStatus(packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION),
                packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_COMPUTE),
                SensorServer.probe(errors, "vulkan_features_probe_failed", null,
                        packageManager::getSystemAvailableFeatures));
    }

    static JSONObject vulkanStatus(boolean advertised, boolean compute, FeatureInfo[] features) throws Exception {
        JSONObject vulkan = new JSONObject()
                .put("android_advertised", advertised)
                .put("android_compute_advertised", compute)
                .put("ubuntu_access", "requires_device_specific_driver")
                .put("ubuntu_runtime_probed", false);
        if (features == null) return vulkan;
        for (FeatureInfo feature : features) {
            if (feature == null) continue;
            if (PackageManager.FEATURE_VULKAN_HARDWARE_VERSION.equals(feature.name)) {
                int version = feature.version;
                vulkan.put("android_version", (version >>> 22 & 0x7f) + "."
                        + (version >>> 12 & 0x3ff) + "." + (version & 0xfff));
            } else if (PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL.equals(feature.name)) {
                vulkan.put("android_level", feature.version);
            }
        }
        return vulkan;
    }

    JSONObject capabilities(JSONArray errors) throws Exception {
        JSONObject vulkan = SensorServer.probe(errors, "vulkan_probe_failed",
                new JSONObject().put("ubuntu_runtime_probed", false), () -> vulkanStatus(errors));
        JSONObject unavailable = new JSONObject().put("backend", "qnn_htp")
                .put("state", npu == null ? npuState : "probe_failed").put("available", false);
        JSONObject npuStatus = npu == null ? unavailable
                : SensorServer.probe(errors, "npu_probe_failed", unavailable, npu::status);
        return new JSONObject().put("vulkan", vulkan).put("npu", npuStatus);
    }

    boolean handle(String method, String path, Map<String, String> query, byte[] body,
                   SensorServer.Response output) throws Exception {
        switch (method + " " + path) {
            case "GET /v1/compute/status" -> {
                JSONArray errors = new JSONArray();
                JSONObject status = capabilities(errors);
                if (errors.length() > 0) status.put("probe_errors", errors);
                output.json(status);
            }
            case "POST /v1/compute/npu/selftest" -> output.json(requireNpu().selfTest());
            case "GET /v1/compute/npu/models" -> output.json(new JSONObject().put("models", requireNpu().models()));
            case "POST /v1/compute/npu/infer" -> {
                JSONObject inputs;
                try {
                    inputs = new JSONObject(new String(body, StandardCharsets.UTF_8)).getJSONObject("inputs");
                } catch (org.json.JSONException error) {
                    throw new SensorServer.ApiException(400, "invalid_inference_inputs");
                }
                output.json(requireNpu().infer(query.get("model"), inputs));
            }
            default -> { return false; }
        }
        return true;
    }

    private NpuBackend requireNpu() throws SensorServer.ApiException {
        if (npu == null) throw new SensorServer.ApiException(503, "npu_" + npuState);
        return npu;
    }
}
