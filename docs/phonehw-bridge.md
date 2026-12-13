# DSH Pod PhoneHW 0.3 硬件桥接与 SDK 参考

本文说明 **PhoneHW 0.3（PHW3）** 的底层跨进程传输协议、Ubuntu 客户端（CLI / Python / C）及 `/v1/*` 硬件接口。如果你关注的是通过 DSH Pod 对话创建与管理个人应用，请先看 [用户使用指南](user-guide.md) 与 [架构说明](architecture.md)。

---

## 从手机助手查询可用能力

在手机 Ubuntu 中，助手可以先执行以下命令。第一条只查托管宿主和本地编译文件，第二条还会尝试连接已经配置好的 PHW3 服务。

```sh
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"
sh "$S" capabilities
sh "$S" capabilities --bridge
sh "$S" capabilities --system --dev
```

`host` 分别报告接口支持、硬件特性和相机、麦克风系统权限。旧宿主缺少的字段显示为 `null`。`tools` 只表示文件是否齐全，实际编译还需进行相应验证。`bridge.state` 为 `unavailable` 时，不能断定设备缺少相应硬件。两条查询均不会打开相机、麦克风或启动采样。

网页需要读取画面时，可用声明 `camera.web` 的 [webcamera 模板](../dsh-go/skills/phonehw-native/assets/webcamera/)，由用户点按并确认。网页收音另需 `microphone.web`。这两项权限不开放 PHW3 令牌。详见[能力选择表](../dsh-go/skills/phonehw-native/references/capabilities.md)和[硬件调用参考](../dsh-go/skills/phonehw-native/references/hardware-bridge.md)。

`--system` 枚举当前会话给 Ubuntu 脚本提供的[系统工具](../dsh-go/skills/phonehw-native/references/system-tools.md)。`--dev` 读取开发环境、剩余存储和当前工程的依赖摘要。它们可与 `--bridge` 组合。没有连接完整桥接服务时，仍可用宿主提供的[前台传感器与定位](../dsh-go/skills/phonehw-native/references/streams.md)和[系统动作](../dsh-go/skills/phonehw-native/references/system-actions.md)。

`--bridge` 下的 `bridge.cameraProfiles` 报告前后镜头的 YUV 尺寸和曝光帧率区间。数据来自系统静态特性，尺寸和帧率不能任意组合。列表过长会截断，`cameraProfilesIncomplete` 表示枚举不完整。传感器摘要不含厂商原始名称和标识符。查完整能力需要在本机查看 `phonehw capabilities`，不要整份发送到远端。

## 1. 概述与信任前提

PhoneHW 0.3 在 DSH Pod 的 Android 进程内完成采集和编码，手机内的 Ubuntu 进程通过 **PHW3 共享内存协议**调用。桥接服务校验**同一应用 UID** 和**每次服务启动生成的新令牌**。命令中的 `GET`、`POST` 与 `/v1/...` 仅保留为操作名，共享页内以整数标识操作类型。

- 令牌在 Android 桥接服务重启后失效。
- Ubuntu 内各进程与 Android 宿主共享同一应用 UID，**只运行机主完全信任的来宾程序**。
- 打开集成版的「手机传感器桥接」桌面入口，可按需授予权限并启停服务。通知栏可随时停止服务。录屏需按次单独授权，NFC 读标签时需保持桥接界面可见。

---

### 选哪个入口

| 目标 | 入口 | 需要准备 |
| --- | --- | --- |
| 直接使用本地工具 | 桌面「我的应用」 | 已发布的 Android 本地版本 |
| 在对话里创建或修改工具 | DSH Pod 对话与「我的应用」面板 | 手机端技能、构建环境和面板注册 |
| 在 Ubuntu 采集硬件数据 | 「手机传感器桥接」和下方 SDK | 同一应用身份、桥接服务、对应权限和本次会话令牌 |

桥接服务令牌与托管页面的会话令牌用途不同，不能互换。不要把令牌写入工程、截图或对话。参见[部署步骤](build-and-deploy.md#4-手机侧-ubuntu-环境初始化)和[隐私说明](../PRIVACY.md)。

## 2. Ubuntu 快速开始

以下步骤适用于已集成完整桥接服务、并已将 SDK 归档写入 Ubuntu 根目录的源码构建。复用预编译 Flutter 的测试包只接入页面宿主，部署方式见[构建指南](build-and-deploy.md)。

```sh
work=$(mktemp -d)
tar -xzf /phonehw-ubuntu-0.3.tar.gz -C "$work"
sh "$work/install.sh" --user
export PATH="$HOME/.local/bin:$PATH"

phonehw configure   # 按提示粘贴 Android 侧显示的本次令牌
phonehw status
phonehw capabilities
```

Python 媒体借用接口（`camera_frames` / `audio_blocks`）与 C 语言完整生命周期详见 [ubuntu/README.md](../ubuntu/README.md)。

### 在 DSH Pod 会话中配合使用

安装到 DSH Pod 的 Ubuntu 后，会话终端可直接执行 `phonehw` 命令或导入 `phonehw` Python SDK：

- 自行启动 `dsh web` 时，可加载随包附带的只读 stdio MCP 配置（提供设备能力、状态、编解码器和运动传感器采样工具）：
  ```sh
  dsh web --patch "$HOME/.local/share/phonehw/phonehw.dsh.patch.yml"
  ```
- 在启用了 DSH Pod 原生 `phone` 通道的会话中，还可通过 `phonehw dsh-tools`、`phonehw dsh-call apps` 或 Python 的 `phonehw.DshPhone` 调用上游 DSH Go 提供的系统操作（应用、通知、日历、剪贴板、屏幕观察等，权限继续由 DSH Pod 管理）。

---

## 3. PHW3 共享内存传输机制

- **连接与鉴权**：每次请求或数据流建立一条抽象 Unix Socket 连接。32 字节握手包含协议版本、池类型与令牌证明（令牌前 16 个字符用于定位套接字，其余 27 个字符用于鉴权）。校验通过后，Android 经 `SCM_RIGHTS` 传递 1 块控制区与 4 个数据槽的 FD。连接保持到会话结束以检测对端断开。
- **同步机制**：请求、响应、时间戳和帧归还均走共享页。两端共用 [ubuntu/native/wire.h](../ubuntu/native/wire.h)，按 acquire/release 读写 32 位序号，并通过共享 `futex` 在等待时唤醒对方。
- **四槽位缓冲池与 DMA-BUF**：
  - 每个流独占 4 个槽：普通请求和音频每槽 `64 KiB`，视频每槽 `4 MiB`。
  - 默认使用 `ASharedMemory`。显式传入 `dma=True` 时，为每个视频槽分配线性 DMA-BUF（控制区仍为普通共享内存）。
  - 读取方未归还的槽不会被覆盖，池满等待超过 5 秒将结束流。
  - 摄像头回调只保留最新待处理图像。Camera2 的 `YUV_420_888` 先整理为紧凑 I420 字节数组，再由 JNI 写入共享槽（含 Android 侧复制，未直接导出相机 HAL 缓冲）。

---

## 4. `/v1/*` 硬件接口清单

完整桥接的 `GET /v1/capabilities` 和 `GET /v1/compute/status` 在部分探测失败时仍返回其他结果，并在响应顶层附加 `probe_errors` 数组。例如 `["camera_probe_failed"]` 表示相机清单可能不完整。遇到对应错误码时，将该项的空列表、缺失字段或 `false` 视为未知，可稍后重试。正常响应省略该数组。托管页面使用[按声明范围查询硬件的接口](../dsh-go/skills/phonehw-native/references/runtime5.md#跨设备硬件检查)。

通用命令：`phonehw request GET /v1/...` 或 `phonehw request POST /v1/...`。查询参数用 `-q 名称=值`，二进制请求用 `--data 文件`，JSON 请求用 `--input-json`，保存响应流用 `-o 文件`。

| 功能类别 | 路径与说明 |
| --- | --- |
| **能力与权限** | `GET /v1/capabilities`，报告设备硬件支持与当前权限状态 |
| **Android 传感器** | `GET /v1/sensors`、`/v1/sensors/sample`、`/v1/sensors/stream`。示例 `type=accelerometer&count=8&hz=25`，流接口用 `seconds`。带 Android 单调时钟时间戳 |
| **定位** | `GET /v1/location`、`/v1/location/stream`。如 `provider=gps&timeout=10`，持续定位用 `seconds` |
| **电池 / 热状态 / 网络** | `GET /v1/device/status`、`/v1/device/stream` |
| **手电筒与振动** | `POST /v1/torch?enabled=true`、`POST /v1/vibrate?milliseconds=150` |
| **原始音视频帧流** | `POST /v1/camera/frames` 返回紧凑 I420，`POST /v1/microphone/blocks` 返回 S16LE。Python 包接口提供流元数据与 `BOOTTIME` 时间戳 |
| **相机拍录** | `POST /v1/camera/photo?facing=back` 返回 JPEG。`POST /v1/camera/video?seconds=10` 返回 Annex B H.264（默认要求硬件编码） |
| **麦克风录音 / 流** | `POST /v1/microphone/record?seconds=3` 返回 WAV。`POST /v1/microphone/stream?seconds=10` 返回 16 kHz 单声道 S16LE 流 |
| **屏幕录制** | `POST /v1/screen/video?seconds=10` 返回 H.264。每次采集需 Android 系统录屏授权 |
| **编解码器** | `GET /v1/media/codecs`，列出系统编解码器、MIME 与硬件加速标记 |
| **BLE 蓝牙** | `GET /v1/ble/scan`、`/v1/ble/gatt/services`、`/v1/ble/gatt/read`、`/v1/ble/gatt/subscribe`，`POST /v1/ble/gatt/write`（使用 `address`、`service`、`characteristic`） |
| **NFC** | `GET /v1/nfc/tag?timeout=15`（需桥接 App 位于前台） |
| **USB Host** | `GET /v1/usb/devices`、`POST /v1/usb/permission`、`GET`/`POST /v1/usb/bulk`（指定 `device`、`interface`、`endpoint`，读操作另指定 `length`） |
| **红外发射** | `POST /v1/ir/transmit?frequency=38000`，JSON `pattern` 为脉冲与间隔交替的微秒数组 |
| **Wi-Fi RTT** | `GET /v1/wifi/rtt/peers`、`GET /v1/wifi/rtt?bssid=...`（需兼容 AP、系统开关与权限） |
| **GPU 与 NPU** | `GET /v1/compute/status`。Android 上的 [Vulkan 示例](../plugins/examples/gpu/README.md) 按版本与计算队列选设备。Ubuntu 需另行验证对应驱动，KGSL/Turnip 仅适用于相应高通设备。QNN HTP 为可选 APK 构建模块（见 [compute/README.md](../compute/README.md)） |

- 事件流采用 NDJSON，媒体接口支持边收边处理。音视频单次采集有时长上限。
- 相机、麦克风、蓝牙、定位权限可随时在 Android 系统设置中授予或撤销。USB 外设需另行确认。

---

## 5. 底层原生插件与硬件探针验证

- **手机端 C 原生插件**：先在手机端编译，再通过 `POST /v1/plugin/run` 交由 `libphonehw_runner.so` 独立子进程执行（默认关闭，仅对可信代码开启），详见 [plugins/README.md](../plugins/README.md)。
- **真机与模拟器探针**：
  - 真机通道探针：`./build.ps1 -Probe` 后运行 `python probe/run.py --serial <设备序列号>`。
  - 模拟器验证：在 Android 36 `x86_64` 模拟器运行 `./probe/emulator.ps1 -Serial <serial>`，覆盖 640×480 I420 与 16 kHz 单声道 S16LE 采集与原生客户端。
  - 完整通道检查结果见 [dsh-go/HARDWARE-CHECK.md](../dsh-go/HARDWARE-CHECK.md)。


探针测试需要相邻 GPU 实验提供的 tawcroot、Ubuntu rootfs 和 phonehw-validation 中的 Vulkan 测试程序。临时包只检查状态和合成载荷，不申请摄像头与录音权限。模拟器的采集验证没有在模拟器中启动 Ubuntu。这些记录不能代替当前构建的真机测试，也不覆盖真实音视频的持续负载、完整 Flutter 宿主运行、相机画面的 GPU 计算或 HTP 加速。

Linux 可运行 `sh tests/sdk.sh` 检查安装、CLI、MCP、Python 和 C 接口。纯 Java 布局测试位于 [tests/java](../tests/java/)。
