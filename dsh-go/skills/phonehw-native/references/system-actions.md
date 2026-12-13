# system.actions

托管应用清单声明 `system.actions` 后，页面可在真实前台点击中调用 `PhoneHW.system(action, payload, requestId)`；`payload` 是 JSON 对象字符串，`requestId` 是 1–64 位字母、数字、下划线或连字符。立即返回的 JSON 中 `accepted` 仅表示请求已排队，具体结果经 `window.onPhoneHWSystem({requestId, action, result})` 返回。打开系统界面返回的 `accepted` 不代表用户完成后续操作。每次调用需要新点击；页面失去前台时音频和语音停止。

| action | 参数 | 结果或行为 |
| --- | --- | --- |
| `features` | `{}` | 返回 `usbHost`、`ble`、`nfc` 布尔值，只表示设备声明支持该硬件，不代表已开启、授权或可通信。 |
| `usbInterfaces` | `{}` | 返回最多 16 台已连接设备的接口类别、子类、协议、Bulk 输入输出端点数量和已有权限状态，总计最多 64 个接口。检查 `truncated`。不返回序列号、设备路径，不申请权限。实际读写见[桥接 SDK](hardware-bridge.md)。 |
| `settings` | `{"panel":"bluetooth"}` | 仅允许 bluetooth、nfc、sound、location。只打开相应系统设置，由用户决定是否修改。 |
| `audioDevices` | `{}` | 返回 `devices`，每项含系统临时 `id`、Android 音频设备 `type` 和 `name`。设备变化后应重新查询。 |
| `play` | `{"path":"files/...","deviceId":0}` | 播放当前托管应用已导入的文件；`deviceId` 为 0 使用默认输出，否则使用查询返回的输出设备作为首选。系统可能忽略首选或之后改变路由，不能保证实际输出设备。 |
| `stopAudio` | `{}` | 停止本页面音频。 |
| `speak` | `{"text":"你好"}` | 最多 2000 字符；选择系统默认语言的离线声音，找不到时尝试其他离线声音，无可用声音则拒绝。 |
| `stopSpeech` | `{}` | 停止并释放当前语音引擎。 |
| `shareText` | `{"text":"..."}` | 最多 4000 字符；打开系统分享选择器，由用户选应用并继续操作。 |
| `calendar` | `{"title":"会议","begin":1700000000000,"end":1700003600000}` | 打开系统新建日程界面。时间是 Unix 毫秒，结束晚于开始，最长 366 天；用户决定是否保存。 |
| `clock` | `{}` | 打开系统时钟应用，由用户操作闹钟或计时器。 |

`play` 和 `speak` 可在启动后通过 `window.onPhoneHWSystem` 的独立系统事件报告状态：`{"kind":"audio","state":"playing"}`、`ended`、`interrupted`、`error`，以及 `{"kind":"speech","state":"started"}`、`ended`、`interrupted`、`error`；失败事件附 `error`。语音事件的 `started` 只表示引擎接受请求，不代表朗读完成。播放与语音会申请音频焦点，失去焦点时停止；二者互相替换。页面暂停时静默停止，无完成事件。调用失败返回 `{"error":"..."}`。

系统 TTS 的离线判断依赖引擎报告的 `Voice.isNetworkConnectionRequired()`；宿主不能验证第三方语音引擎的实现。没有满足条件的声音时不回退到网络声音。Android 11 及以上目标版本如需发现已安装 TTS 服务，应用清单的根节点需要 `<queries><intent><action android:name="android.intent.action.TTS_SERVICE" /></intent></queries>`；这不是运行时权限。缺失或没有可用引擎时可能返回 `offline_voice_unavailable`。

不增加权限：日期通过 `ACTION_INSERT` 交给日历应用；时钟仅打开应用，因为预填系统闹钟/计时器接口需要 `SET_ALARM`。设备缺少处理应用时返回 `system_app_unavailable`。本模块不直接扫描、连接 USB/BLE/NFC 外设。照片和视频选择使用已有 `files.pick` 的 `pickFile("image/*")` 或 `pickFile("video/*")`，通过系统文件选择器导入应用私有文件；不获取相册批量权限。这里仅提供文本分享，不暴露文件 URI。
