# Vulkan 和 Qualcomm HTP

`GET /v1/compute/status` 返回 Android 宣告的 Vulkan 版本与计算能力，以及 QNN HTP 后端状态。Vulkan 的 `ubuntu_runtime_probed` 为 `false`，表示此次查询没有在当前 Ubuntu 会话加载驱动。

Ubuntu 程序直接加载 `libvulkan.so.1`。在相邻的 [GPU 实验目录](../../dsh-gpu-experiment/README.md) 中已有 Turnip ICD、KGSL 设备映射补丁和计算测试。配置到目标会话后，在该会话运行 `vulkaninfo --summary` 和计算测试才能确认驱动可用。这个库没有给 Linux 应用安装 OpenCL ICD。

## 可选的 Hexagon 后端

默认 APK 不下载 QNN。给 Snapdragon arm64 手机本地构建 QNN 版本时，在项目根目录执行以下命令。

```powershell
.\gradlew.bat ':app:assembleDebug' '-Dorg.gradle.jvmargs=-Xmx2048m -XX:MaxMetaspaceSize=768m' -PphonehwQnn=true
```

可选配置从 Maven Central 获取 ONNX Runtime Android `1.30.0`、QNN 插件 `2.9.0` 和 Qualcomm AI Runtime `2.53.0`。插件为 MIT，Qualcomm AI Runtime 的分发受该 Maven 工件所列许可证约束。Windows 上已构建 arm64 APK，大小约 102 MiB。需要在手机执行 `selftest` 才能确认芯片驱动可用。[上游 Android 版本要求](https://github.com/onnxruntime/onnxruntime-qnn/blob/main/docs/execution_providers/QNN-ExecutionProvider.md#pre-built-packages) · [Qualcomm AI Runtime 工件](https://central.sonatype.com/artifact/com.qualcomm.qti/qnn-runtime/2.53.0)

| 调用 | 作用 |
| --- | --- |
| `GET /v1/compute/status` | 返回 `npu.state`。默认包为 `not_packaged`，打包后初始为 `unverified`，计算成功后为 `operational`。 |
| `POST /v1/compute/npu/selftest` | 用 HTP 执行自带的量化加法图，校验 64 个结果。只有 64 个全部匹配才返回成功。 |
| `GET /v1/compute/npu/models` | 列出 App 私有 `files/phonehw-models` 目录中的模型名称，省略 `.onnx` 扩展名。 |
| `POST /v1/compute/npu/infer?model=demo` | 让 HTP 执行本机已放入的 `demo.onnx`。请求体形如 `{"inputs":{"input":[0.0,0.5,1.0]}}`，结果按输出名包含 `shape` 和 `data`。 |

模型需由设备开发者通过受控的本地安装方式放入 App 私有目录。例如调试 APK 可以使用 `adb shell run-as io.github.localsensorbridge` 读取或写入该目录。模型与关联权重须来自开发者信任的来源。共享内存请求仅按名称引用已安装模型。支持固定形状的 float32 输入和输出，每边最多 8 个张量，合计最多 262144 个输入值和 65536 个输出值，模型文件最多 64 MiB。桥接服务的请求体限制同样适用。

已用 ADB 连接单台测试手机时，可在安装调试版后用下列 Bash 命令导入单文件模型。

```bash
staging="/data/local/tmp/phonehw-model-$$.onnx"
adb push ./demo.onnx "$staging" &&
  adb shell "cat '$staging' | run-as io.github.localsensorbridge sh -c 'mkdir -p files/phonehw-models && cat > files/phonehw-models/demo.onnx'"
adb shell rm -f "$staging"
```

读取模型清单后，以 `model=demo` 发起推理。

推理显式选择 QNN HTP，关闭 CPU EP 回退，驱动、模型或算子不兼容时返回错误。自检模型按 `sum[i] = i + (3i + 1)` 构造，使用两个动态输入，避免以常量折叠代替运行时计算。开发环境安装 `onnx` 后可用 `python compute/make_smoke_model.py` 重新生成。 [HTP 配置和回退语义](https://github.com/onnxruntime/onnxruntime-qnn/blob/main/docs/execution_providers/QNN-ExecutionProvider.md#configuration-options)
