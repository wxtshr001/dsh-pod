package io.github.localsensorbridge;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtEpDevice;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtHardwareDevice.OrtHardwareDeviceType;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

public final class ComputeQnnBackend implements ComputeFeatures.NpuBackend {
    private static final String BACKEND = "qnn_htp";
    private static final String EP = "QNNExecutionProvider";
    private static final String SMOKE_MODEL = "phonehw_htp_add.onnx";
    private static final String LOG_TAG = "PhoneHwCompute";
    private static final int MAX_INPUTS = 262_144;
    private static final int MAX_OUTPUTS = 65_536;
    private static final int MAX_TENSORS = 8;
    private static final long MAX_MODEL_BYTES = 64L * 1024 * 1024;
    private static final ReentrantLock RUN_LOCK = new ReentrantLock();

    // The ORT environment and plugin registration live for the process lifetime.
    private static Runtime runtime;
    private static volatile String state = "unverified";

    private final Context context;
    private final File modelDirectory;
    private final File pluginFile;
    private final File htpFile;

    public ComputeQnnBackend(Context context) {
        this.context = context.getApplicationContext();
        modelDirectory = new File(context.getFilesDir(), "phonehw-models");
        File libraries = new File(context.getApplicationInfo().nativeLibraryDir);
        pluginFile = new File(libraries, "libonnxruntime_providers_qnn.so");
        htpFile = new File(libraries, "libQnnHtp.so");
    }

    @Override
    public JSONObject status() throws Exception {
        String current = pluginFile.isFile() && htpFile.isFile() ? state : "runtime_files_missing";
        return new JSONObject().put("backend", BACKEND).put("state", current)
                .put("available", current.equals("operational"));
    }

    @Override
    public JSONObject selfTest() throws Exception {
        byte[] model;
        try (InputStream asset = context.getAssets().open(SMOKE_MODEL);
             ByteArrayOutputStream contents = new ByteArrayOutputStream()) {
            byte[] block = new byte[1024];
            int count;
            while ((count = asset.read(block)) != -1) contents.write(block, 0, count);
            model = contents.toByteArray();
        }
        JSONArray a = new JSONArray();
        JSONArray b = new JSONArray();
        for (int index = 0; index < 64; index++) {
            a.put(index);
            b.put(3 * index + 1);
        }
        JSONObject input = new JSONObject().put("a", a).put("b", b);
        JSONObject result = run(input, (env, options) -> env.createSession(model, options));
        JSONArray values = result.getJSONObject("sum").getJSONArray("data");
        int matches = 0;
        if (values.length() == 64) {
            for (int index = 0; index < 64; index++) {
                if (values.getDouble(index) == 4 * index + 1) matches++;
            }
        }
        if (matches != 64) {
            state = "selftest_mismatch";
            throw new SensorServer.ApiException(503, "npu_selftest_mismatch");
        }
        state = "operational";
        return new JSONObject().put("backend", BACKEND).put("matches", matches).put("elements", 64);
    }

    @Override
    public JSONArray models() {
        File[] files = modelDirectory.listFiles();
        JSONArray models = new JSONArray();
        if (files == null) return models;
        Arrays.sort(files);
        for (File file : files) {
            String filename = file.getName();
            if (!filename.endsWith(".onnx") || !supportedFile(file)) continue;
            String name = filename.substring(0, filename.length() - ".onnx".length());
            if (validModelName(name)) models.put(name);
        }
        return models;
    }

    @Override
    public JSONObject infer(String model, JSONObject inputs) throws Exception {
        if (!validModelName(model)) throw new SensorServer.ApiException(400, "invalid_model_name");
        File file = new File(modelDirectory, model + ".onnx");
        if (!supportedFile(file)) throw new SensorServer.ApiException(404, "model_not_found");
        JSONObject outputs = run(inputs, (env, options) -> env.createSession(file.getAbsolutePath(), options));
        state = "operational";
        return new JSONObject().put("backend", BACKEND).put("outputs", outputs);
    }

    private static boolean validModelName(String name) {
        return name != null && name.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}");
    }

    private static boolean supportedFile(File file) {
        return Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
                && file.length() > 0 && file.length() <= MAX_MODEL_BYTES;
    }

    private JSONObject run(JSONObject input, SessionFactory factory) throws Exception {
        if (!RUN_LOCK.tryLock()) throw new SensorServer.ApiException(409, "npu_busy");
        try {
            Runtime qnn = getRuntime();
            try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
                options.addConfigEntry("session.disable_cpu_ep_fallback", "1");
                options.addExecutionProvider(List.of(qnn.device()), Map.of(
                        "backend_path", htpFile.getAbsolutePath(), "offload_graph_io_quantization", "0"));
                try (OrtSession session = factory.open(qnn.env(), options)) {
                    return execute(qnn.env(), session, input);
                }
            } catch (OrtException | LinkageError error) {
                Log.w(LOG_TAG, "QNN HTP inference failed", error);
                throw new SensorServer.ApiException(422, "npu_model_or_driver_failed");
            }
        } finally {
            RUN_LOCK.unlock();
        }
    }

    private Runtime getRuntime() throws SensorServer.ApiException {
        if (runtime != null) return runtime;
        if (!pluginFile.isFile() || !htpFile.isFile()) {
            throw new SensorServer.ApiException(503, "npu_runtime_files_missing");
        }
        OrtEnvironment env = null;
        boolean registered = false;
        try {
            String libraryDirectory = pluginFile.getParent();
            String inherited = Os.getenv("ADSP_LIBRARY_PATH");
            if (inherited == null || inherited.isEmpty()) {
                Os.setenv("ADSP_LIBRARY_PATH", libraryDirectory, true);
            } else if (!inherited.equals(libraryDirectory) && !inherited.startsWith(libraryDirectory + ";")) {
                Os.setenv("ADSP_LIBRARY_PATH", libraryDirectory + ";" + inherited, true);
            }
            env = OrtEnvironment.getEnvironment();
            env.setTelemetry(false);
            env.registerExecutionProviderLibrary(EP, pluginFile.getAbsolutePath());
            registered = true;
            for (OrtEpDevice device : env.getEpDevices()) {
                if (EP.equals(device.getEpName()) && device.getDevice().getType() == OrtHardwareDeviceType.NPU) {
                    runtime = new Runtime(env, device);
                    return runtime;
                }
            }
        } catch (ErrnoException | OrtException | LinkageError error) {
            Log.w(LOG_TAG, "Could not load QNN execution provider", error);
        } finally {
            if (registered && runtime == null) {
                try {
                    env.unregisterExecutionProviderLibrary(EP);
                } catch (OrtException error) {
                    Log.w(LOG_TAG, "Could not release QNN execution provider", error);
                }
            }
        }
        state = "runtime_unavailable";
        throw new SensorServer.ApiException(503, "npu_runtime_unavailable");
    }

    private static JSONObject execute(OrtEnvironment env, OrtSession session, JSONObject input) throws Exception {
        Map<String, NodeInfo> inputInfo = session.getInputInfo();
        Map<String, NodeInfo> outputInfo = session.getOutputInfo();
        if (inputInfo.size() != input.length() || inputInfo.size() > MAX_TENSORS
                || outputInfo.size() > MAX_TENSORS) {
            throw new SensorServer.ApiException(400, "invalid_inference_inputs");
        }

        int remainingOutputs = MAX_OUTPUTS;
        for (NodeInfo info : outputInfo.values()) {
            remainingOutputs -= elements(info, remainingOutputs);
        }

        Map<String, OnnxTensor> tensors = new LinkedHashMap<>();
        int remainingInputs = MAX_INPUTS;
        try {
            for (Map.Entry<String, NodeInfo> entry : inputInfo.entrySet()) {
                String name = entry.getKey();
                NodeInfo info = entry.getValue();
                int count = elements(info, remainingInputs);
                remainingInputs -= count;
                JSONArray values = input.optJSONArray(name);
                if (values == null || values.length() != count) {
                    throw new SensorServer.ApiException(400, "invalid_tensor_length");
                }
                float[] data = new float[count];
                for (int index = 0; index < count; index++) {
                    Object value = values.opt(index);
                    if (!(value instanceof Number number) || !Float.isFinite(number.floatValue())) {
                        throw new SensorServer.ApiException(400, "invalid_tensor_value");
                    }
                    data[index] = number.floatValue();
                }
                long[] shape = ((TensorInfo) info.getInfo()).getShape();
                tensors.put(name, OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape));
            }
            JSONObject outputs = new JSONObject();
            try (OrtSession.Result result = session.run(tensors)) {
                for (Map.Entry<String, OnnxValue> entry : result) {
                    if (!(entry.getValue() instanceof OnnxTensor tensor)) {
                        throw new SensorServer.ApiException(422, "unsupported_tensor_type");
                    }
                    FloatBuffer data = tensor.getFloatBuffer();
                    int expected = elements(outputInfo.get(entry.getKey()), MAX_OUTPUTS);
                    if (data == null || data.remaining() != expected) {
                        throw new SensorServer.ApiException(422, "unsupported_tensor_shape");
                    }
                    JSONArray values = new JSONArray();
                    while (data.hasRemaining()) {
                        float value = data.get();
                        if (!Float.isFinite(value)) throw new SensorServer.ApiException(422, "nonfinite_tensor_output");
                        values.put((double) value);
                    }
                    JSONArray shape = new JSONArray();
                    for (long dim : tensor.getInfo().getShape()) shape.put(dim);
                    outputs.put(entry.getKey(), new JSONObject().put("shape", shape).put("data", values));
                }
            }
            return outputs;
        } finally {
            for (OnnxTensor tensor : tensors.values()) tensor.close();
        }
    }

    private static int elements(NodeInfo node, int limit) throws SensorServer.ApiException {
        if (node == null || !(node.getInfo() instanceof TensorInfo info) || info.type != OnnxJavaType.FLOAT) {
            throw new SensorServer.ApiException(422, "unsupported_tensor_type");
        }
        int count = 1;
        for (long dimension : info.getShape()) {
            if (dimension <= 0 || dimension > limit / count) {
                throw new SensorServer.ApiException(422, "unsupported_tensor_shape");
            }
            count *= (int) dimension;
        }
        if (count > limit) throw new SensorServer.ApiException(422, "unsupported_tensor_shape");
        return count;
    }

    @FunctionalInterface
    private interface SessionFactory {
        OrtSession open(OrtEnvironment env, OrtSession.SessionOptions options) throws OrtException;
    }

    private record Runtime(OrtEnvironment env, OrtEpDevice device) {}
}
