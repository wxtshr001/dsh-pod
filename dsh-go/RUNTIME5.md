# PhoneHW Runtime 5 · 独立应用与实时滤镜

对应 0b89039 中路线图的 P1 前两项。2026-12-12 在荣耀 WKL-AN80、Android 17、DSH Go 1.8.2 测试包 io.github.ccch1mneyyy.dsh_app.test 上验证。沿用原 Flutter 组件，未更新正式版。手机和本机调试签名 APK 的 SHA-256 均为 `4235d63b7a2d0af55bcd4a78892d85e5a6f43c23c9cfc7771f8968e8b17de45b`。Skill 另行安装，22 个文件哈希与工作区一致，模型和用户均可调用。

[开发使用说明](skills/phonehw-native/references/runtime5.md) · [相机模板](skills/phonehw-native/assets/camera/) · [设备回归脚本](test/runtime5.mjs)

## P1-1 · 独立启动、存储和授权

从桌面「我的应用」选择已安装的托管包。PhoneApps 只把规范化的应用 ID 交给私有 PluginPage，每个 ID 对应独立文档任务。宿主从 Android 私有目录重新解析已发布版本，无需 Ubuntu、DSH 引擎或令牌。PageHost 仍随宿主进程初始化，为后续开发连接准备本机会话。schema 2 没有 title 时列表显示包 ID。未提供逐应用的桌面快捷方式。

用 adb 强停测试包，确认该 UID 的进程退出，然后显式启动。两项冷启动分别从进程退出状态开始，耗时均为单次观测。启动后只有宿主和 companion_reminder，未出现 Node 或 Ubuntu 进程。三个应用同时保有不同的任务 ID，切回遥控器时复用了原 Activity。

| 应用 | am start -W 冷启动 TotalTime | 页面 onCreate 到 ready | 同进程再次打开 TotalTime |
|---|---:|---:|---:|
| 纸间阅读 | 279 ms | 225 ms | 89 ms |
| 空调遥控器 | 258 ms | 199 ms | 60 ms |

~~~sh
P=io.github.ccch1mneyyy.dsh_app.test
adb shell am start -W -a android.intent.action.VIEW -n "$P/io.github.localsensorbridge.PhoneApps" -d phonehw://app/dsh-go-tide-reader
~~~

- 阅读器恢复第 2 章、插图和原书签。遥控器显示上次温度，未发射红外。旧版屏幕查看器点按后列出 7 个模式。前台音频会话用合成信号测得 1000 Hz。未重新申请麦克风或相机权限。
- AppStore 保留默认 library/，增加 imports/名称/ 快照。清理默认预览，显式执行保护当前版、previous、额外指定的版本及在用快照。旧版状态可能尚无 previous，清理前通过 keep 指明要保留的旧版本。只对合成测试包执行过清理。系统文件选择器测试了取消和导入，私有副本内容与 27 字节的测试文本一致。触感 API 返回 accepted。
- 无界面调用仅走已认证的本地页面会话，复用已校验的 SO 或 DEX。一个动作绑定一个单次模块，页面保留真实点按检查。授权弹窗明确显示应用、版本和动作。授权仅对本次激活有效。审计保留最近 32 条事件，省略输入和输出。同 UID 仍需信任全部代码。撤权不能取消已经开始的外部副作用。
- 在干净的隔离测试 ID 下运行 `node /tmp/runtime5.mjs setup`。脚本依赖手机现有的 p02-native 平方模块和 display-runtime 屏幕查询模块。验证双命名快照、默认资源、非法路径、手势、非法模块、漏声明着色器文件、清理和 revision 冲突。分别确认两个测试授权并退出页面后运行 allowed，平方输出 144，屏幕查询得到 1320×2868、约 60 Hz。前台仍是 DSH Go。运行 reset 后升级与回滚均拒绝两个动作，grants 为空。测试包已移出安装目录。
- 旧版 runtime4.mjs 的 ready 前写入耗时 45 ms，并发导入、慢候选与状态读取、损坏候选和错误日志回归通过。

### 整合版扩展 · 单模块多动作

新版宿主和技能支持为单次 Native 或 DEX 模块选择 [json-v1 协议](skills/phonehw-native/references/runtime5.md)。操作 ID 来自宿主验证过的请求，逐项授权和撤权。旧模块的原始输入保持不变。专用红外编码器不可复用为共享模块。

真机测试可将 [multi-action.sh](test/multi-action.sh) 复制到手机 Ubuntu 后执行 `sh /tmp/multi-action.sh multi-action-check`，要求该项目名未占用。测试脚本创建并发布一个没有设备权限的 DEX 应用。在页面只授权计数，执行 `sh "$S" agent run dsh-go-multi-action-check count abc` 应得到 3，改为 upper 应返回 needs_confirm。再授权大写并撤销计数，upper 应得到 ABC，count 应返回 needs_confirm。测试结束后仅清理本次新建的应用及项目。

## P1-2 · 前台实时滤镜

从 DSH Go 加号或「我的应用」打开「光感滤镜」。点按开启后使用后置 Camera2，SurfaceTexture 将最新帧交给外部 OES 纹理，GLSurfaceView 运行应用包自带的 GLSL。WebView 发送模式和强度，接收状态与统计。预览帧留在 Android 侧，未保存或上传画面。该版本没有拍照、录像、CPU 像素读取或通用推理接口。

- 真机 1280×720。原片、暖调胶片、青橙电影和银盐黑白均已切换。横屏和竖屏切换时渲染旋转量为 90° → 0° → 90°，输出持续。停止后约 0.4 秒重新点按，成功重开。回桌面后系统相机服务记录 DISCONNECT，再次打开保持待机。已恢复手机原有旋转设置。
- 采样读取 PhoneHWCamera 日志，在同一预览中分别保持原片、暖调约 7 秒。各跳过首个报告，取后续连续 5 个一秒窗口的平均值。延迟取每次报告前最近一帧的相机时间戳到 GL 取得纹理的间隔，不含显示合成和屏幕扫描。丢帧只统计渲染前合并的帧回调。电池温度由 dumpsys battery 读取，短测无法判断持续负载温升。另一次短测帧率曾降至约 20 fps。

| 模式 | 平均 fps | 纹理采样延迟 | 合并丢帧 | 电池温度 |
|---|---:|---:|---:|---:|
| 原片 | 29.77 | 101.51 ms | 0 | 22 → 23 °C |
| 暖调胶片 | 29.95 | 110.09 ms | 0 | 23 → 23 °C |

### 光感滤镜 0.1.1 画面校准

初次验收只确认了旋转事件和持续出帧，遗漏了实际画面的方向和比例。荣耀后摄的 SurfaceTexture 在竖屏提供 `(1-v, 1-u)` 采样映射，包含一次 90° 旋转。旧渲染器又叠加了一次传感器旋转，且按整个窗口裁剪。修复版由 CameraGeometry 计算剩余旋转，使用纹理的实际裁剪范围，按 WebView 回报的取景框等比居中。帧就绪标记也与切换滤镜时重置的统计计数分开。

在独立测试包中把 [校准着色器](test/camera-grid.glsl) 作为 assets/filter.glsl，使用真实的 1280×720 后摄输入，切换到非零滤镜。按原始纹理坐标绘制的红色圆环在竖屏量得 543×544 px，中心 (660, 1119.5)，强制横屏 497×497 px，中心 (1011, 742)。两次均与取景框准星对齐。另在正式示例验证原片、连续切换滤镜、旋转和后台释放。横屏使用系统旋转命令，手机自身位置固定。

运行 [Java 几何测试](../tests/java/io/github/localsensorbridge/CameraGeometryTest.java) 和 [页面布局测试](test/camera.test.mjs) 可分别检查纹理变换和取景框通知。更新后宿主调试 APK 的 SHA-256 为 `c1010a85d18a27c499f0c1957bdc830efd3d5467b0b7fe2e2b77927c08bf4a46`，原版哈希仅供追溯。

### 光感滤镜 0.1.3 黑白与相机回收

片元着色器优先 highp，模板采用有界颗粒和保留暗部的黑白曲线。预览停止后等相机设备关闭再释放共享锁。详见[真机像素、灰阶、并发和硬件复测](HARDWARE-CHECK.md)。

## 构建与检查

Android App 和 bridge AAR 构建通过。两项 Android lint 无错误，保留原有 5 条警告。Node 44 项、阅读器 6 项、SDK 9 项及手机上的遥控器路由测试通过。Skill 校验、脚本语法、设备发现和加号实开通过。仓库保留 App 与 AAR 的清单。用本机调试重打包流程时，需将 bridge/AndroidManifest.xml 中的 PhoneApps 声明也合入测试包，替换对应 applicationId。本机 build/ 下的调试脚本、签名、备份和产物没有纳入 Git。
