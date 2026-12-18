# 托管应用能力与选择

先查本机能力，再为当前任务选择最少的接口：

```sh
sh "$S" capabilities
```

输出的 `host` 部分列出 runtime 和能力标记，例如 `dexSession`、`dexCamera`、`fileExport`、`webCamera`、`webMicrophone`，以及设备是否具备相机、麦克风、蓝牙和红外硬件。旧宿主没有上报的能力值为 `null`，不可据此假定支持。

`tools.dex` 和 `tools.native` 的值分别为 `bundled`（随包提供）、`local`（已有本机安装）、`missing` 或 `incomplete`。后两者不能用于该后端。它们只检查必需文件是否齐全，仍用对应的 `doctor` 检查环境和构建命令。

`bridge.state` 默认是 `not_checked`。`--bridge` 会额外查询当前运行的桥接服务，可能返回 `connected` 或 `unavailable`。

```sh
sh "$S" capabilities --bridge
```

默认查询不启动编译器、不申请权限，输出不含应用列表。旧宿主可能只支持 `list`，没有的布尔能力会显示为未知。硬件存在、接口已实现、系统权限已授予是不同状态，须分别判断。应用清单里的声明不会代替用户授权。PHW3 的具体传感器和外设支持以 `--bridge` 的当前响应为准。

## 按需查询

可组合 `sh "$S" capabilities --dev --system --bridge`。只查询任务需要的部分，避免把整份环境清单附到对话。遇到未知接口按[探索方法](exploration.md)确认。

| 目标 | 能力标记和下一步 |
| --- | --- |
| 检查环境和工程依赖 | `--dev` 提供当前目录的依赖声明和本机环境摘要。声明不保证已安装。详见[依赖与缓存](dependencies.md)。 |
| 系统应用和 Intent | `--system` 返回脚本可发现的工具名。查看[系统工具](system-tools.md)，由宿主继续管理授权。 |
| 传感器与定位 | `host.sensorStream`、`host.locationStream` 对应清单 `sensors`、`location`。见[前台订阅](streams.md)。 |
| 播放、语音和系统界面 | `host.systemActions` 对应 `system.actions`。见[页面系统动作](system-actions.md)。 |
| 二进制文件与推理 | `host.assetFetch` 允许同源读取，`host.wasm` 和 `host.modelFiles` 分别对应 `wasm`、`model.files`。见[本地模型](models.md)。 |

新增页面权限要求 schema 3、minRuntime 5。新工程可用 \`sh "$S" new level 水平仪 web sensors\` 或 \`sh "$S" new reader 朗读器 web files.pick,system.actions\` 自动生成对应清单。只请求项目所需权限。若从 `new ... web` 的 schema 2 模板起步，保留原 UI 与数据版本，改用 schema 3 的 `modules: []`，移除旧 `backend`、`mode`，只声明所需权限。旧宿主不能通过修改版本号获得新接口。

## 按任务选择接口

| 任务 | 选择 | 提供的能力与边界 |
| --- | --- | --- |
| 离线表单、阅读器、轻量交互 | Web | HTML、CSS、JavaScript；应用本地运行。适合不需要设备原始硬件数据的界面和业务逻辑。 |
| 让网页直接读取相机或麦克风 | Web `getUserMedia` | 清单声明 `camera.web` 或 `microphone.web` 后，用户点按触发应用说明和 Android 权限流程。相机提供浏览器视频流，麦克风提供音频流。页面离开前台时采集结束。 |
| 实时相机滤镜预览 | `PhoneHW.camera` + GLSL | 使用宿主 Camera2 预览管线，页面可调整 GLSL 参数并接收状态、帧率等统计，**页面不能读取原始像素**。需要识别、测量或保存处理帧时，请选 Camera2 DEX 或 PHW3。 |
| Java Camera2、蓝牙 GATT 等 Android API | DEX `session` | 在前台 Java 会话中调用设备公开 API，保留回调对象并处理连续事件。Camera2 DEX 可通过 `ImageReader` 读取图像帧。需要相应会话与能力标记。 |
| 一次性 Java 系统调用 | DEX `oneshot` | 适合一个请求、一个结果的任务。持续监听或保留 Android 对象时改用 DEX `session`。 |
| 一次数值计算、NDK、Vulkan | Native `oneshot` | 独立进程里执行 C 模块，适合短任务。 |
| 持续音频或 C 进程内连续处理 | Native `session` | 页面前台期间运行单一原生会话。系统麦克风输入须声明 `microphone`，在真实点按和系统权限获准后启动。 |
| 获取传感器、定位、录屏、编码媒体等 PHW3 数据 | Ubuntu PhoneHW CLI / SDK | Android 桥接服务与同 UID Ubuntu 客户端之间的接口，不是托管网页的直接 JS API。先在桥接界面启动服务并配置本次会话令牌。见[桥接 SDK 参考](hardware-bridge.md)。 |
| 选入或另存用户文件 | 系统文件选择器 | SAF 逐次交给用户选择。应用仅获得被选文件的应用私有引用，无须申请广泛存储权限。 |
| 短触感反馈 | `PhoneHW.haptic` | 每次由用户点按发起，设备须有振动器。 |

工具链是否存在用 `capabilities` 查询。调用前也可用 `sh "$S" doctor web|dex|native|session` 检查选中的构建和运行环境。完整模板、清单和验收步骤见[组合模块](runtime4.md)、[DEX 与文件引用](runtime5.md)及[前台会话](sessions.md)。

## 托管页面的共用接口

普通托管页面使用本机 `PhoneHW` 对象，不需要额外 Android 运行权限：

| API | 用途与限制 |
| --- | --- |
| `PhoneHW.ready()` | 页面和必要数据准备完毕后调用一次。宿主据此确认候选页已就绪；不要在此之前启动硬件。 |
| `PhoneHW.close()` | 关闭当前页面。 |
| `PhoneHW.version()` | 返回当前托管版本。 |
| `PhoneHW.readAsset(path)` | 读取已发布应用资源中的 UTF-8 文本，最多 4 MiB。 |
| `PhoneHW.readData(key)` / `writeData(key, value)` | 读写当前应用私有数据。键为 1–64 位 ASCII 字母、数字、下划线或短横线，单值最多 1 MiB。只有已激活的正式版本能写入；检查 `writeData` 返回值。 |
| `PhoneHW.readVersioned(key)` / `writeIfCurrent(key, value, expectedVersion)` | 原子读取 `{value,stateVersion}` 并按版本条件写入。写入冲突返回 `false`，此时重新读取再处理，适合可能被对话动作同时修改的数据。见[状态版本说明](runtime5.md#无界面红外动作)。 |
| `PhoneHW.report(message)` | 向本页诊断记录短错误信息；最多记录 512 个字符。不要写用户资料、令牌、密钥、图片或音频。 |

页面采用离线本机来源，WebView 禁止网络加载、文件访问、内容访问和外部跳转。应用工程的静态资源放入发布包；用户选入文件放私有 `files/` 引用，不把它们复制到源码或静态资源目录。

## 摄像头和麦克风

清单在 `phonehw.permissions` 中按实现声明能力。媒体使用权限应按当前任务单独声明：

| 清单权限 | 页面接口 | 适用情况 |
| --- | --- | --- |
| `camera.web` | `navigator.mediaDevices.getUserMedia({video:true})` | 网页要读取视频流或自行处理图像。 |
| `microphone.web` | `navigator.mediaDevices.getUserMedia({audio:true})` | 网页要读取音频流。 |
| `camera` | `PhoneHW.camera(action,payload)` | 使用宿主提供的 GLSL 相机滤镜预览。若改为 DEX，省略 `assets/filter.glsl` 并使用 DEX `session`，宿主会把该清单能力映射为内部 `camera.dex`。 |
| `microphone` | `PhoneHW.session(action,payload)` | Native `session` 获取 16 kHz 单声道 PCM。不要与 `microphone.web` 混为一类接口。 |

网页从本机托管入口 `index.html` 同源发起请求，先声明需要的媒体类型。用户点按后直接调用 `getUserMedia`，避免先启动传感器或调用 DEX。宿主会显示应用说明，再按需申请 Android 权限。若同时需要相机和麦克风，在同一次请求中声明两者。

`host.webMediaRoutes === true` 时，允许入口带查询串、片段以及同一文档内的 `history.pushState` 路由（例如 `/lab/vision?mode=rear`）。路径段使用英文字母、数字、下划线、短横线或波浪号。刷新或直接加载其他路径不能继承入口权限。宿主仅允许尚未用于其他主要操作的真实点按在 5 秒内触发网页媒体确认框，模型加载较久时应先加载完再显示启动按钮。旧宿主或能力未知时保留 `index.html`，优先直接点按启动。

```js
// 仅预览时不申请录音。用户明确要录制声音时才同时请求 audio。
const stream = await navigator.mediaDevices.getUserMedia({ video: true, audio: false })
video.srcObject = stream
await video.play()
```

界面需要明确的「开始相机」或「开始录音」按钮。网页使用 `getUserMedia` 失败时，不要调用仅供 DEX 相机会话的 `requestCamera()` 或伪造点击重试。请求获准后才能呈现画面或处理音频。结束时停止每条轨道并清空 `srcObject`：

```js
stream.getTracks().forEach(track => track.stop())
video.srcObject = null
```

相机和麦克风都是独占的前台资源。系统或其他会话正在使用相机时，请提示用户关闭占用项后再试，不要循环抢占。网页媒体获准后页面切后台会终止采集并关闭当前页面；返回时由用户重新打开并点按开始。`NotAllowedError` 也可能由点击失效、请求冲突或声明缺失引起，不要直接断言用户拒绝。提示重新点按并提供不需硬件的备用操作。

选择**实时滤镜预览**时，用 `PhoneHW.camera("start", payload)`，处理 `window.onPhoneHWCamera` 的 `running`、`stopped` 和 `error` 状态。真实点按启动，回前台后由用户重新点按。页面只能调 GLSL 参数，拿不到 Camera2 图像帧。完整视口与滤镜接口见[实时滤镜](runtime5.md#实时滤镜)。

选择**图像识别或原始帧分析**时，用 Java DEX `session` 与 Camera2 `ImageReader`，并声明 `camera`、不放 `assets/filter.glsl`。先查 `sh "$S" capabilities` 的 `dexCamera` 和 `sh "$S" doctor dex`。页面点按时调用 `PhoneHW.requestCamera()`，处理 `window.onPhoneHWCameraPermission({granted,error})`；只有获准后，再由用户点按 `PhoneHW.dexSession("start", input)` 启动。Camera2 生命周期、相机释放和 `camera_busy` 恢复要求见[DEX 直接使用 Camera2](runtime5.md#dex-直接使用-camera2)。

网页流、GLSL 预览、DEX Camera2 会争用相机。不要尝试同时启动两种方案。PHW3 的相机帧走 Ubuntu 桥接 SDK，与托管 WebView 的媒体流分开，见[PHW3 媒体与图像帧](hardware-bridge.md)。

## 文件、触感和蓝牙

- 文件选择声明 `files.pick`。真实点按调用 `JSON.parse(PhoneHW.pickFile("image/*"))`，处理 `window.onPhoneHWFile` 的 `path`、`mime` 或 `error`。系统选择器选入的文件最多 32 MiB。导出用 `PhoneHW.saveFile(path, mime, name)` 并处理 `window.onPhoneHWSave`。托管页面不能通过文件系统路径任意读写手机文件。
- 触感声明 `haptic`。真实点按调用 `JSON.parse(PhoneHW.haptic(20))`，参数为 1–200 毫秒，检查返回的 `accepted` 或 `error`。
- 蓝牙低功耗扫描或 GATT 声明 `bluetooth`。若使用 `host.bleRead === true` 的宿主轻量只读接口（无需 DEX `session`，可与 `oneshot` 模块和动作共存）：真实点按先调用 `PhoneHW.requestBluetooth()`（或直接发起操作触发授权），处理 `window.onPhoneHWBluetooth({granted, error})`；获准后另一次真实点按调用 `JSON.parse(PhoneHW.ble(action, payload, requestId))`，通过 `window.onPhoneHWBle({requestId, action, result})` 接收结果。支持 `scan`（`{seconds}`，1–15 秒，返回 `devices`）、`services`（`{address}`，返回 `services`）和 `read`（`{address, service, characteristic}`，返回 `{value_base64}`）；不开放写入或通知订阅，离开前台时取消进行中的扫描和读取。需要持续 GATT 订阅或写入时再使用 DEX `session`，并在页面离开时停止扫描并关闭 GATT。

详细示例见[前台 DEX 会话](runtime5.md#前台-dex-会话)及[文件引用和另存为](runtime5.md#文件引用和另存为)。

## Native、Action 与 PHW3 的边界

- 通用 C 单次调用需 Native `oneshot` 后端。页面真实点按调用 `PhoneHW.request("native.call", input)`，输入字符串最多 32 KiB，检查并解析返回 JSON。长计算、连续调参或收音使用 `native.session`，调用 `PhoneHW.session(action,payload)` 并监听 `window.onPhoneHWSession`。每页只允许一个会话，切后台、退出或替换会结束它。见[前台会话](sessions.md)。
- `ir.transmit` 用于已授权的红外发送接口；`native.ir` 可先用本机 C 编码器生成数据再发送。动作通过 `PhoneHW.grantAction(name)` 逐项授权，授权或撤销都需用户明确确认。发射回执不能证明目标设备已收到。见[红外动作和状态版本](runtime5.md#无界面红外动作)。
- PHW3 采集接口不能从 `PhoneHW` 页面对象直接调用。先在 Android「手机传感器桥接」启动服务，再在 Ubuntu 检查 `capabilities --bridge` 的连接状态；只在已有本次会话令牌时继续。桥接服务令牌与托管页面会话不同，禁止写入源码、日志或对话。传感器清单、GPS、相机 I420、录屏、音频、BLE、NFC、USB Host、红外、Wi-Fi RTT、编解码与 GPU/NPU 状态的实际覆盖，以设备桥接响应为准。

每次硬件调用都应检查即时返回与后续回调。真实点按仅代表本次操作的用户手势，不是后续操作的授权。宿主页面离开前台会回收相机、音频和原生会话；错误或能力未知时如实说明，并提供可以继续使用的离线路径。
