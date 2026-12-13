# Ubuntu 的 `phonehw` 系统库

需要包含 PhoneHW 模块的同一 DSH Go APK。Python 通过 ctypes 调用 libphonehw.so.3，原生客户端负责共享内存、FD 和 futex。Android 端控制权限与服务开关。

## 安装与配置

从集成版的 Ubuntu 根目录解压 phonehw-ubuntu-0.3.tar.gz，进入解压目录。arm64 包自带原生库，其他架构和源码安装需要系统 C 编译器与 Linux UAPI 头文件。在当前用户下安装 Python 库和命令需要 Python 3.8 或更高版本。

```sh
sh install.sh
export PATH="$HOME/.local/bin:$PATH"
phonehw configure
phonehw capabilities
```

需要给系统服务或多个 Ubuntu 用户提供 Python 库时，在会话的 root 用户下运行 `sh install.sh --system`。每个 Ubuntu 用户分别配置 token。`phonehw configure` 使用隐藏输入，将 Android App 当前显示的 token 写到 `~/.config/phonehw/token`，权限为 `0600`。可用 `PHONEHW_TOKEN_FILE` 指定服务的凭据文件，或提供环境变量 `PHONEHW_TOKEN`。原来的 `PHONE_SENSOR_TOKEN` 和 `from phone_sensors import PhoneSensors` 也可用。Android 服务重启生成新 token 后，更新 Ubuntu 凭据即可。

## 借用视频帧和音频块

```python
from phonehw import Phone

phone = Phone()
with phone.camera_frames(seconds=2) as frames:
    print(frames.metadata)
    for frame in frames:
        print(frame.timestamp_ns, len(frame.data))

with phone.audio_blocks(rate=16000, channels=1, block_ms=20, seconds=1) as blocks:
    print(blocks.metadata)
    for block in blocks:
        print(block.timestamp_ns, len(block.data))
```

`data` 是只读 memoryview，下一次迭代或离开 with 时归还。不要继续读衍生视图。需要跨帧保留时在归还前调用 `bytes(frame.data)`。默认后摄，自动选择接近 1280×720 的支持尺寸。显式设置 width、height 时要求匹配，实际紧凑 I420 布局以 metadata 的 width、height、frame_bytes 和 orientation 为准。默认帧率上限 30。音频为交错小端有符号 16 位，最后一块可能较短。时间戳单位纳秒，摄像头按设备支持选择传感器或到达时间，音频为估算的块起始时间。单次 1 到 120 秒。

显式传入 `dma=True` 请求线性 DMA-BUF。设备不支持时报告失败。若 Vulkan 接管外部内存 FD，先用 `os.dup(frame.dma_fd)`，等待 GPU 完成后才能归还该槽。原始 FD 由 SDK 管理，禁止关闭。Ubuntu 端还需匹配设备的 Vulkan 驱动与设备访问权限，例如部分高通设备使用 KGSL 和 Turnip。

## 从脚本调用

```python
from contextlib import closing
from pathlib import Path

from phonehw import Phone

phone = Phone()
print(phone.status())
print(phone.location("gps", timeout=12))
print(phone.ble_scan(seconds=3))
Path("photo.jpg").write_bytes(phone.photo("back"))

with closing(phone.sensor_events("gyroscope", hz=50, seconds=10)) as events:
    for sample in events:
        print(sample)
```

可查询设备、电量和温控状态，获取传感器、定位和状态的 NDJSON 事件流，使用灯光与振动，拍照、录音、采集视频和音频码流，调用 BLE、NFC、USB、红外、Wi‑Fi RTT，以及检查 Android NPU 后端。类 `Phone` 的 `request_json`、`request_bytes`、`response` 和 `events` 也可直接调用桥接 API。设备或权限不可用时，`PhoneError.status` 保留 服务错误码。

```sh
phonehw sensors
phonehw sensor-stream gyroscope --hz 50 --seconds 8
phonehw request GET /v1/usb/devices
phonehw request GET /v1/wifi/rtt/peers
phonehw request POST /v1/camera/video -q seconds=5 -o capture.h264
phonehw request POST /v1/microphone/stream -q seconds=5 -o microphone.s16le
phonehw --timeout 150 request POST /v1/screen/video -q seconds=5 -o screen.h264
phonehw compute-status
```

相机和录屏返回 H.264 Annex B 视频，麦克风流为 16 kHz 单声道 S16LE PCM。呈现 Android 录屏授权界面时需要在手机上确认。NFC 读标签需要桥接 App 在前台，USB 设备权限由 Android 系统弹窗处理。Android GPU 功能查询描述 Android 本机。要检查 Ubuntu 的 Vulkan，请在配置好对应驱动的 Ubuntu 会话中运行 `vulkaninfo --summary` 并核对实际设备名。

## 接入 DSH Go

当前 DSH Go 会话的终端可以直接运行以上命令，启动现有会话的方式保持原样。会话内置的手机桥接启用后，还可通过 `DshPhone` 或命令行访问它已有的应用、通知、Intent、日历、剪贴板和单次屏幕观察能力。可用工具和权限由 DSH Go 宿主决定。

```sh
phonehw dsh-tools
phonehw dsh-call apps
```

```python
from phonehw import DshPhone

dsh = DshPhone()
print(dsh.tools())
reply = dsh.call("notify", {"title": "采集服务", "text": "任务已完成"})
print(reply)
```

可自行启动 `dsh web` 时，随包安装的 `phonehw.dsh.patch.yml` 可以用 `--patch /路径/phonehw.dsh.patch.yml` 载入。该配置提供 `mcp__phonehw__*` 只读工具，包括能力、状态、传感器采样、编解码器和计算后端查询。CLI 和 Python/C 接口可执行用户授权的采集和外设操作。

## C 共享库

已安装 C 编译器和 Linux UAPI 头文件的 Ubuntu 会话可构建 `libphonehw.so.3`。旧 C 客户端需要用新头文件重新编译。默认安装在 `/usr/local`，也可以传入用户目录，例如 `$HOME/.local`。

```sh
sh native/install.sh
ldconfig
cc client.c -lphonehw -o client
```

```c
#include <phonehw.h>
#include <stdio.h>

static size_t write_bytes(const void *data, size_t length, void *user)
{
    return fwrite(data, 1, length, user);
}

int main(void)
{
    struct phonehw_request request = {
        .method = "GET", .path = "/v1/device/status",
        .write = write_bytes, .user = stdout,
    };
    char error[256];
    if (phonehw_request(&request, error, sizeof error)) {
        fprintf(stderr, "%s\n", error);
        return 1;
    }
    return 0;
}
```

`phonehw_request` 支持 JSON 请求和任意二进制响应。调用者可以在回调中逐块接收媒体或 NDJSON 流。C 库会读取 `phonehw configure` 保存的同一个 token。


需要按帧处理时，在 phonehw_request 结构中设置 pool 为 PHONEHW_VIDEO 或 PHONEHW_DMA，音频使用 PHONEHW_SMALL。调用 phonehw_open 后循环调用 phonehw_next。返回 1 时先检查 kind，首条 PHONEHW_METADATA 是 JSON，随后 PHONEHW_PACKET 附 timestamp_ns。每条处理完都调用 phonehw_release。返回 0 表示结束，负值为本地错误，大于 1 为服务错误。最终调用 phonehw_close。单个会话仅允许一个读取线程。请求体上限 1 MiB。
