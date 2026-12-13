package io.github.localsensorbridge;

import android.content.pm.FeatureInfo;
import org.json.JSONArray;
import org.json.JSONObject;

/** Run with java -ea and org.json before android.jar on the classpath. */
public final class CapabilityFallbackTest {
    public static void main(String[] args) throws Exception {
        JSONArray errors = new JSONArray().put("location_probe_failed");
        JSONObject empty = PhoneSensors.cameraProfiles(null, new String[0], errors);
        assert !empty.getBoolean("camera_profiles_incomplete");
        assert errors.length() == 1;
        JSONObject failed = PhoneSensors.cameraProfiles(null, null, errors);
        assert failed.getBoolean("camera_profiles_incomplete");
        assert errors.length() == 2 && errors.getString(1).equals("camera_probe_failed");
        PhoneSensors.cameraProfiles(null, null, errors);
        assert errors.length() == 2;
        assert !PhoneSensors.cameraProfiles(null, new String[0], errors).getBoolean("camera_profiles_incomplete");

        for (FeatureInfo[] features : new FeatureInfo[][]{null, {}, {null}}) {
            JSONObject status = ComputeFeatures.vulkanStatus(true, false, features);
            assert status.getBoolean("android_advertised");
            assert !status.getBoolean("android_compute_advertised");
            assert !status.has("android_version") && !status.has("android_level");
            assert !status.getBoolean("ubuntu_runtime_probed");
        }
        System.out.println("Capability fallback tests passed");
    }
}
