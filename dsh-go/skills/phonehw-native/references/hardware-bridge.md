# PhoneHW 底层硬件桥接

本文描述 Ubuntu 同 UID 进程通过 PHW3 调用 Android 手机硬件的接口。它与托管页面的 `PhoneHW.*` 页面 API、DEX 权限声明是不同通道。不要把传感器桥接令牌写入应用源码、日志、截图或对话。

## 先检查能力

操作前先确认当前 DSH Pod 包含 PhoneHW Android 服务及 ARM64 Ubuntu SDK。需要采集时，由用户在手机打开「手机传感器桥接」，按需点选相机/麦克风、定位/计步或蓝牙/附近设备授权，再启动服务并复制本次令牌。录屏另需启动服务后点「授权一次录屏」，并由用户确认 Android 系统对话框。服务令牌按启动会话更新。Ubuntu 若尚未配置当前令牌，运行 `phonehw configure`，在提示中粘贴手机显示的令牌。CLI 将令牌隐藏输入并以仅当前用户可读的权限保存。不要代用户启动需授权的采集，也不要将令牌发给模型。

```sh
phonehw capabilities
phonehw sensors
phonehw status
phonehw compute-status
```

`capabilities` 返回当前桥接可发现的传感器、位置提供方、设备状态、相机/麦克风/录屏、BLE、NFC、USB Host、红外、Wi-Fi RTT、编解码器与计算后端信息。设备型号、权限、系统版本和可选运行库会改变实际结果。每次任务据此选择能力，失败时查看返回码；不可用时不要猜测设备支持。

`phonehw mcp` 和随包的 `phonehw.dsh.patch.yml` 只提供只读发现工具，包括能力、状态、编解码器、计算后端、传感器清单和短时传感器样本。它们不会代替下面的 CLI/Python 调用，也不会自动启动采集。能力字段说明硬件或服务支持情况，不表示所有 Android 权限都已获准；例如相机、麦克风请求可能因权限未授予返回 403，需用户在手机桥接界面授权后再继续。

Python 可用同一发现接口：

```python
from phonehw import Phone

phone = Phone()
print(phone.capabilities())
```

遇到 `probe_errors` 或摘要中的 `probeErrors` 时，只把相应项视为未知。不要因为某个驱动异常否定其他接口。需要验证 Android GPU 时，首启安装的技能目录下有 `examples/gpu/`，含 Vulkan 1.2 计算示例及着色器源码。它选择具备计算队列的非 CPU 设备，不限定厂商。Ubuntu 是否有匹配驱动需要另行验证，不能仅凭 Android 支持推断。

## 能力目录

| 领域 | 发现与调用 | 用户确认或限制 |
| --- | --- | --- |
| 传感器 | `phonehw sensors`、`phonehw sample accelerometer`、`phonehw sensor-stream gyroscope --hz 50 --seconds 8`；Python `sensors()`、`sample()`、`sensor_events()` | 先读取传感器 `type`、`name`、`resolution`、`maximum_range`、`min_delay_us` 和 `reporting_mode`。使用 Android 定义的该传感器单位和轴向，不能把所有三轴读数当成相同物理量。单位见 [Android 传感器类型说明](https://developer.android.com/develop/sensors-and-location/sensors/sensors_overview)。采样率需在硬件能力内，短时订阅，完成或取消后关闭迭代器。步数类传感器还需要活动识别权限。 |
| 位置 | `phonehw location --provider gps --wait 10`；Python `location()`、`location_events()` | 需要 Android 粗略或精确位置授权；GPS 需要精确位置，且系统定位须开启。位置是敏感数据，按用户要求采集。 |
| 电量、温控和连接状态 | `phonehw status`、Python `status()`、`status_events()`；状态事件用 `phonehw request GET /v1/device/stream -q seconds=20 -q interval_ms=1000` | 返回 `battery.level_percent`（%）、`temperature_c`（°C）、`voltage_mv`（mV）、`current_ua`（µA）、Android 原始 `status` / `plugged` 数值及 `charging` 布尔值，`power` 下的省电/交互/待机状态，以及 `network` 下的连接、传输类型、系统验证和计费状态。缺少的系统值可能为 null 或字段为空。状态流间隔可设为 250–3000 ms，通常用 1–5 秒，结束后关闭流。 |
| 相机照片与视频 | `phonehw photo out.jpg --facing back`；Python `photo()`、`camera_video()`；或 `phonehw request POST /v1/camera/video -q seconds=5 -o out.h264` | 需要相机授权。相机由桥接独占，正被其他前台相机功能使用时返回 `camera_busy`。视频为 H.264 Annex B。 |
| 原始相机帧 | Python `camera_frames()`，见下方示例 | 需要相机授权并独占相机。Android YUV_420_888 被整理成连续 I420；不是托管网页滤镜的预览纹理。 |
| 麦克风 | `phonehw record out.wav --seconds 3`；`phonehw request POST /v1/microphone/stream -q seconds=5 -o out.s16le`；Python `record()`、`microphone_stream()`、`audio_blocks()` | 需要麦克风授权并独占麦克风。实时流默认 16 kHz 单声道小端 S16LE。仅在用户明确需要时开启，按最短时长采集。 |
| 屏幕录制 | `phonehw --timeout 150 request POST /v1/screen/video -q seconds=5 -o screen.h264`；Python `screen_video()` | Android 系统录屏确认必须由用户完成。只在用户确认后采集，及时停止。 |
| BLE | `phonehw request GET /v1/ble/scan -q seconds=3`、`/v1/ble/gatt/services`、`/v1/ble/gatt/read`、`/v1/ble/gatt/subscribe` 和 `POST /v1/ble/gatt/write`；Python `ble_scan()`、`ble_services()`、`ble_read()`、`ble_events()`、`ble_write()` | 需要蓝牙扫描与连接权限和设备支持。写特征会改变外设状态，必须由用户明确要求并确认目标设备及写入内容。 |
| NFC | `phonehw request GET /v1/nfc/tag -q timeout=15`；Python `nfc_tag()` | 手机须支持且已启用 NFC；桥接 App 须在前台。只读取用户要求读取的标签。 |
| USB Host | `phonehw request GET /v1/usb/devices`、`POST /v1/usb/permission -q device=…`、`GET/POST /v1/usb/bulk`；Python `usb_devices()`、`usb_permission()`、`usb_read()`、`usb_write()` | 系统 USB 权限弹窗由用户确认。传输前确认设备、接口、端点和方向；写入会影响外设。 |
| 红外 | Python `ir_transmit()` 或 `phonehw request POST /v1/ir/transmit` | 仅限具备红外发射器的设备。它会真实发射控制信号，执行前向用户复述目标和动作。 |
| Wi-Fi RTT | `phonehw request GET /v1/wifi/rtt/peers`、`GET /v1/wifi/rtt -q bssid=…`；Python `wifi_rtt_peers()`、`wifi_rtt()` | 需设备、Android 权限和可测距的 RTT 对端支持。返回距离估计，不等同 GPS 定位。 |
| 手电筒 | Python `torch(True)` / `torch(False)`，或 `POST /v1/torch -q enabled=true` | 需要相机权限和具备闪光灯的摄像头。它会实际点亮或关闭手机闪光灯。关闭时机应明确，不能把持续点亮留给后台任务。 |
| 振动 | Python `vibrate(milliseconds=150)`，或 `POST /v1/vibrate -q milliseconds=150` | 按用户要求进行短反馈。时长为 1–1000 毫秒。不要循环高频振动。 |
| 媒体编解码器 | `phonehw codecs`；Python `codecs()` | 返回 Android 所报告编解码器及支持范围，不保证每种组合都可成功初始化。 |
| GPU / NPU | `phonehw compute-status`；Python `compute_status()`、`npu_models()`、`npu_selftest()`、`npu_infer()` | Vulkan 字段描述 Android 侧公告能力，不证明 Ubuntu 可用 Vulkan。Ubuntu 访问取决于设备驱动，KGSL 与 Turnip 只适用于相应高通设备。NPU 依赖可选 QNN 后端和列出的模型。 |

设备级发现与调用端点来自 `phonehw capabilities`。传感器清单含厂商名称、Android 类型号、分辨率、最大量程、最小采样间隔、上报模式和逐项权限状态。通过当前 Skill 的 `sh "$S" capabilities --bridge` 可将经过筛选的清单提供给模型；诊断精细传感器类型时，再按需读取 `phonehw sensors`。这些能力只是系统报告的设备和权限状态，不保证正在可用或任务已经完成。

手电筒、振动等会产生可见或触觉效果。相机、麦克风、位置、BLE、NFC、USB 和红外操作会读取敏感数据或改变外设状态，须按请求逐项使用并遵守设备权限或系统确认。桥接只把端点暴露给带有效会话令牌的同 UID Ubuntu 客户端，不能由普通网页或未授权应用直接访问。

## 镜头能力与实时预览

`phonehw capabilities` 的 `camera_profiles` 按前后方向报告桥接实际选择的镜头。每个条目的 `yuv_sizes` 是满足单帧 4 MiB 上限的部分宽高组合，`ae_fps` 是独立的曝光帧率范围，二者不可随意配对推断实际帧率。字段缺失或 `camera_profiles_incomplete` 为真时，不能把枚举失败当成无相机。托管网页可先查[网页音视频](runtime5.md#网页音视频)，要用原始 I420 再选以下 SDK。

## Camera2 I420 帧示例

当需求需要图像识别或自定义像素处理时，优先使用 SDK 的帧接口；GLSL 滤镜仅接收渲染纹理，不能读取原始像素。

```python
from phonehw import Phone

phone = Phone()
print(phone.capabilities())  # 先核对 camera_frames 是否受设备支持
with phone.camera_frames(width=640, height=480, fps=10, seconds=2) as frames:
    print(frames.metadata)
    for frame in frames:
        # 在本地尽快处理当前借用帧，例如交给本地视觉模型。
        # 若必须跨帧保存，先执行 bytes(frame.data)。
        print(frame.timestamp_ns, len(frame.data))
```

metadata 的 `format` 为 `i420`，尺寸为正偶数，`frame_bytes` 等于 `width * height * 3 / 2`。数据按 Y、U、V 紧凑平面排列；方向由 `orientation` 给出，不应假设相机输出已旋转。每帧数据是只读借用缓冲，下一次迭代或退出 `with` 后失效；不要把视图交给异步线程后继续访问。默认约 1280×720、最高 30 fps，帧尺寸须受设备支持，服务单帧上限 4 MiB，单次时长 1 到 120 秒。先从较低分辨率和帧率开始，并在本机完成分析，避免把连续画面写入聊天记录。

可显式 `dma=True` 请求 DMA-BUF，但设备不支持时会失败。只有当本地 Vulkan 与对应设备驱动均已验证且确有需要时才用。DMA fd 归 SDK 管理，跨 GPU 使用要先复制 fd 并在缓冲归还前等待 GPU 完成；不可关闭 SDK 所有的原始 fd。

## 流、令牌和错误处理

- `phonehw` CLI 支持 `request GET|POST /v1/...`、重复 `-q NAME=VALUE`、`--input-json`、`--data` 和 `-o FILE`。相机帧、音频块使用 Python `camera_frames()` / `audio_blocks()` 的分包 API，不要把二进制流当 JSON。
- Python `Phone` 提供 `request_json()`、`request_bytes()`、`response()`、`events()` 和各领域快捷方法。NDJSON 事件通过 `events()` 读取，提前结束时用 `contextlib.closing` 关闭。
- 默认桥接超时 45 秒，可通过 CLI `--timeout` 或 `Phone(timeout=...)` 调整。较长的录屏/视频请求按其时长设置合理超时。
- Android 服务重启后旧令牌失效。只有用户在手机上启动服务并给出新令牌时，才重新运行 `phonehw configure`；绝不将令牌写入工程或自动打印。
- `phonehw` API 的权限、相机/麦克风忙碌和设备不可用错误会返回状态码或具体错误名。`camera_busy`、`microphone_busy`、权限拒绝、设备不支持时停止并报告原因，不进行高频重试或绕过授权。
- `phonehw plugin run` 会以 Android 桥接 UID 在隔离新进程中运行同 UID 原生库。只有已审阅且明确可信的插件可调用；不要运行模型临时生成或来源未知的 `.so`。
- DSH Go 自身的 `phonehw dsh-tools` / `phonehw dsh-call` 是另一组由宿主决定可用工具和权限的接口，不代表 PHW3 硬件服务已启动。

托管页面的权限与其他方案见[能力选择表](capabilities.md)。DSH Go 的系统应用、日历、通知、剪贴板和屏幕观察工具见[系统工具](system-tools.md)。在本机查阅 SDK 签名可用 `python3 -m pydoc phonehw.client.Phone`。



## 当前接口之外的硬件能力

PHW3 目前为 Ubuntu SDK 提供传感器和定位查询、相机照片/录像/I420 帧、麦克风录音/PCM、屏幕录像、BLE GATT、NFC 标签读取、USB Host Bulk、红外发射、Wi-Fi RTT、手电筒、振动、Android 编解码器及可选 GPU/NPU 查询。以下能力不应按已有接口对外承诺：

| 能力 | 当前接口覆盖 | 扩展时需要补齐的系统部分 |
| --- | --- | --- |
| 音频输出和路由 | 暂无扬声器/耳机播放、AudioTrack、音频焦点或蓝牙音频路由接口 | Android 音频输出会话、设备切换与焦点回调；Ubuntu SDK 的低延迟音频输出格式和生命周期 |
| 经典蓝牙或 BLE 广播 | 现有接口为 BLE 扫描与 GATT，未见 RFCOMM、经典蓝牙配对或 BLE 广播 API | Android 配对/连接授权、设备识别、会话取消和可控广播的 SDK 契约 |
| NFC 写入 | 现有 PHW3 接口为前台标签读取 | 明确限定的 NDEF 写入授权、写入确认和结果校验 |
| USB 串口、HID、控制或等时传输 | 当前实现为 USB Host 设备发现、系统授权和 Bulk 端点读写 | 按传输类型定义端点筛选、传输超时、断开恢复与写入结果回执 |
| 托管页面直接使用传感器和持续定位 | PHW3 通过 Ubuntu SDK 提供传感器流与定位流；网页页面 API 是另一个通道 | 如需页面直用，应提供权限声明、用户确认、采样限频、前台会话生命周期和数据单位约定 |
| LAN 服务发现 | Wi-Fi RTT 只寻找支持 RTT 的对端并估算距离；不提供一般 mDNS / SSDP / NAS 发现 | 若按真实用例增加，需限制广播域、扫描时长、网络权限和设备标识返回范围 |
| 模型运行时与模型包 | 存在可选 QNN/NPU 后端查询和推理端点，但不意味着内置视觉模型或 Android/Ubuntu 通用 NPU 环境 | 模型格式、来源与许可、校验、大小上限、缓存、可卸载及设备兼容性 |

开发新接入能力时，先检查 Android 系统 API 是否可以由受管 Java DEX 直接实现。只有权限请求、后台持续运行、高性能跨进程数据、硬件独占或复杂生命周期必须由宿主统一管理时，才新增专用桥接接口。保持查询、授权和有副作用的操作彼此区分，并在 Skill 中标明每条调用实际走的通道。
