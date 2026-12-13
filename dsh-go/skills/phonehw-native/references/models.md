# 本地资源、WASM 和独立模型

查询 `sh "$S" capabilities`。仅当对应的 `host.assetFetch`、`host.wasm`、`host.modelFiles` 为 true 时使用新接口。宿主允许加载不代表设备支持某个模型、运行时或指令集。还应在目标 WebView 检查 `WebAssembly` 及实际运行要求。

## 资源布局

- 工程用 schema 3、minRuntime 5。普通二进制资源放 `assets/`，通过同源相对地址读取。普通单文件最多 32 MiB，包内文件总计最多 64 MiB。页面不访问外网，脚本和样式必须是随包文件。
- 需要 WebAssembly 才声明 `wasm`。仅编译工程中审查过的固定版本字节。不要编译用户导入或模型文件。宿主只放行 WebAssembly 编译，不允许任意字符串求值。WASM 文件使用 `application/wasm`。不要假定线程、Worker、SIMD 或跨源隔离可用，优先单线程构建。
- 需要较大的独立模型时声明 `model.files`。一个名称绑定一个文件，最大 512 MiB。支持小写扩展名 onnx、tflite、bin、gguf、task、safetensors、weights、model。文件主名限 1–64 位英文字母、数字、下划线或短横线。文件格式支持取决于另行准备的推理库。
- 只有在确实需要相机画面时才加入 `camera.web`。可基于 `new vision 视觉助手 webcamera` 模板改造，保留原有权限与模块，先准备模型再让用户点按启动。不要在 2.1 秒的就绪检查中阻塞等待大模型。

## 导入和更新

在工程目录按[依赖获取](dependencies.md)准备已核验的 `imports/detector/model.bin`。除了该文件，目录内不能有其他条目。名称遵循小写字母开头、最多 32 位小写英文、数字或短横线。

```sh
sh "$S" status
# 更新已有应用时使用刚查到的 revision，并在导入后再次读取，再做其他变更。
PHONEHW_EXPECTED_REVISION="$revision" sh "$S" import-model imports/detector detector
```

导入会改变应用修订号，当前已打开的页面仍使用旧快照。关闭后重开，用 `models/detector/model.bin` 读取。已有应用优先使用带版本的绑定名，避免旧版应用在重开后误用新模型。模型存储与发布代码分开，回滚代码不会自动回滚同名模型。普通卸载保留导入数据，永久清除应用数据会移除宿主副本。Ubuntu 工程和下载缓存须分别管理。检查可用空间时应计入下载缓存、工程文件、暂存文件和宿主副本。

## 页面示例

```js
// 尝试加载经核验的本地 WASM。实际 imports 由所选库定义。
const response = await fetch('assets/engine.wasm')
if (!response.ok) throw Error('engine_load_failed')
const engine = await WebAssembly.instantiateStreaming(response, imports)

// 读取模型前 16 字节，避免为检查文件头加载整个文件。
const part = await fetch('models/detector/model.bin', { headers: { Range: 'bytes=0-15' } })
if (part.status !== 206) throw Error('model_range_unavailable')
const header = new Uint8Array(await part.arrayBuffer())
```

单次只支持一个字节范围。遇到 416 要重新核对大小和偏移。分段读取不能降低一个要求完整权重的推理库本身的内存需求。大模型优先选择适合手机的量化版，确认推理时峰值内存。

实时分析时只处理最新帧，避免积压。用低分辨率画布推理，把裁剪、镜像、旋转和缩放映射回预览坐标，叠加层单独绘制。测量推理耗时、掉帧和温升。网页路径不满足目标时检查 DEX Camera2、原生计算或 Ubuntu I420 路线，切换前先退出占用相机的页面。
