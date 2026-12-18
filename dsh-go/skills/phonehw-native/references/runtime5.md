# 本机应用和实时预览

## 网页音视频

- 先查 `sh "$S" capabilities`。只有 `host.webCamera` 或 `host.webMicrophone` 明确为 true 才采用对应网页接口。旧版 Runtime 5 不一定支持。用 `sh "$S" new vision 视觉助手 webcamera` 取得仅请求视频的完整示例，模板放在技能的 `assets/webcamera/`。
- 托管工程采用 schema 3、minRuntime 5 和 `modules: []`。按实际需求声明 `permissions: ["camera.web"]` 或 `["microphone.web"]`，同时采集才声明二者。不要用 `camera` 或 `microphone` 代替，它们分别用于着色器/DEX 和原生音频会话。
- 先完成 `PhoneHW.ready()`，仅在已发布前台页面的真实点击回调中立即调用 `navigator.mediaDevices.getUserMedia({video:true,audio:false})`。仅需音频时改用 `{video:false,audio:true}`。宿主会提示用户确认，必要时再由 Android 请求系统权限。拒绝后说明原因和可选操作，不循环弹窗、不试图绕过。测试候选页不打开硬件。
- 把流设到本页静音 video 的 `srcObject`。要识别和叠加，可缩小画面到 canvas、降频分析、只画识别结果。模型和素材须本地可用。滤镜接口不回传像素，不能替代识别。未经明确授权不得保存或转发音视频。
- 停止、隐藏或离页时调用 `stream.getTracks().forEach(track => track.stop())`，清空 `srcObject` 并取消定时器。若离页后才拿到流，也须立即停止。网页获准采集后，即使已停止轨道，也要退出该页再切到其他相机或麦克风通道。授权后离开前台会关闭采集页。不要假设后台可继续运行。

先运行 `sh "$S" list`，确认宿主 runtime 至少为 5。保留原工程、已有加号入口和应用 ID。新能力用 schema 3、minRuntime 5、dataVersion 1。普通 web、dex、native、session 或 hybrid 不需要为此升版。托管应用按已发布 ID 打开，无需本地 index.mjs。

## 跨设备硬件检查

先查看 `sh "$S" capabilities`。仅当 `host.independentHaptic === true` 时，一次前台点按可在 1.5 秒内额外调用一次 `PhoneHW.haptic(20)`，主操作前后均可。旧宿主省略这次附带振动，避免消耗主操作的点击。多传感器联合启动和网页路由分别检查 [groupedSensorStart](streams.md) 与 [webMediaRoutes](capabilities.md)。

前台托管页面可先检查 `typeof PhoneHW.hardware === "function"`，再用 `JSON.parse(PhoneHW.hardware("camera"))` 查询本应用已声明的硬件。滤镜预览用 `camera`（后摄），DEX 相机用 `camera.dex`（任意摄像头），网页音视频分别用 `camera.web` 和 `microphone.web`，其他可查项为 `microphone`、`bluetooth`、`ir.transmit`、`haptic`、`sensors`（至少一种受支持的传感器）和 `location`（系统声明定位能力）。滤镜和 DEX 的相机清单权限仍写 `camera`。

`present: false` 时提示缺少硬件，保留其他功能。`present: true` 仅说明系统报告存在，仍需按原流程点按、授权并处理调用失败。旧宿主没有此方法，或探测返回 `hardware_probe_failed` 时可沿用原调用流程。查询不会启动硬件或获取权限。

## 独立打开

用户可从「我的应用」选择已发布的工具。Android 按 ID 打开当前版本，读取同一份应用数据，各应用有独立的最近任务。页面仍需调用 ready()。用于开发的 Ubuntu 停止后，依赖 Linux 的逻辑不可用。旧内联应用需要先迁移成托管包。对外展示时优先使用用户熟悉的标题。

## 多份资料和清理

- `sh "$S" import imports/book-a first` 绑定名为 first 的快照。使用 `PhoneHW.readAsset("imports/first/book.json")` 读文本。新导入后重开页面，旧页面保留原快照。省略名称仍更新 library/。名称以小写字母开头，限 32 位小写英文、数字或短横线。
- `sh "$S" gc` 只预览。当前、上一次激活和正在使用的版本，以及仍有引用的导入均保留。额外要留的版本写在末尾，例如 `sh "$S" gc 1.0.0`。旧宿主升级后可能没有 previous，先检查 status，明确保留所有仍要回滚的版本。只有用户确实要清理时，核对清单后按同一 revision 执行 `PHONEHW_EXPECTED_REVISION=7 sh "$S" gc --apply 1.0.0`，把 7 换成预览返回的 revision。工程外预览和执行时均在 `gc` 后加同一 `--id <应用 ID>`，保留版本列表也须一致。所有 `--apply` 操作都要求提供预览修订号。若修订号冲突，重新预览并让用户核对变动。已删版本无法直接回滚。普通更新不要自动清理。
- 只按需声明 permissions 中的 files.pick 或 haptic。单次真实点按可调用 `JSON.parse(PhoneHW.pickFile("image/*"))`，绑定 `window.onPhoneHWFile = result => { ... }` 处理 path、mime 或 error。文件由系统选择，流式复制到应用私有目录，最多 32 MiB。保存返回的 files/ 路径，图片用相对地址，文本用 readAsset。取消返回 cancelled。不要请求广泛存储权限。短触感用 `JSON.parse(PhoneHW.haptic(20))`，时长 1–200 毫秒。两者均检查 accepted 或 error。
- 轻量只读 BLE 扫描与 GATT 读取（`host.bleRead === true`）：清单声明 `bluetooth` 即可，无需 `dex.session`。真实点按调用 `PhoneHW.ble(action, payload, requestId)`（`action` 为 `"scan"`、`"services"` 或 `"read"`），立即返回 `accepted` 或错误；结果经 `window.onPhoneHWBle({requestId, action, result})` 返回。页面离开前台会立即取消进行中的 BLE 操作。持续监听、订阅通知或写入特性仍使用 DEX `session`（见下方「前台 DEX 会话」）。

## 前台 DEX 会话

先确认 `sh "$S" list` 返回 `dexSession: true`，手机端 phonehw-api.jar 包含 DexSession。用 `new ... dex` 创建 Java 工程，改用 schema 3、minRuntime 5、dataVersion 1 和原页面入口，删除顶层 backend、mode。会话模块示例如下。

~~~json
{"modules":[{"id":"device","type":"dex","mode":"session","entry":"local.plugin.Main","abi":1}],"permissions":["bluetooth"]}
~~~

不使用蓝牙时权限留空。Java 公开类 `local.plugin.Main` 有公开无参构造器，实现 `io.github.localsensorbridge.DexSession`。同一个对象在工作线程串行接收 `void start(android.content.Context context, String input, java.util.function.Consumer<String> emit)`、`void send(String input)`、`void stop()`。前两者快速返回，异步回调用 `emit.accept(text)`。stop 中注销监听、停止扫描、关闭 GATT，兼容部分启动失败。扫描、连接和订阅由应用实现。

1. 先绑定 `window.onPhoneHWDexSession = event => { ... }`。需要蓝牙时用户点按调用 `JSON.parse(PhoneHW.requestBluetooth())`，处理 `window.onPhoneHWBluetooth({granted,error})`。授权后另一次点按启动，不自动重试。
2. 点按启动时读取 `JSON.parse(PhoneHW.dexSession("start", input))` 的 accepted、id 或 error。只处理当前 id 的回调。state 为 running 后可用同一接口 send，每次收到 sent 再发下一条。event 的 output 是异步字符串，可能早于 running。命令最多 8192 字节，单条事件最多 32768 字节，密集回调在应用内合并。
3. 显式 `PhoneHW.dexSession("stop", "")`，处理 stopped、error。启动和发送限 10 秒，停止限 2 秒。页面暂停、退出或被替换即回收，恢复后重新点按。会话与单次 DEX 共用私有进程，占用时其他调用可能返回 dex_busy。会话不绑定 actions，不作后台服务。单 DEX 仍限 96 KiB。

### DEX 直接使用 Camera2

只做前台分析时，确认 list 返回 `dexCamera: true`。从 dex 工程开始，使用上面的会话模块，permissions 改为 `["camera"]`，不放 `assets/filter.glsl`。带着色器的应用沿用宿主滤镜预览，不能借预览接口取得原始帧。

1. 绑定 `window.onPhoneHWCameraPermission = ({granted, error}) => { ... }`，真实点按调用 `JSON.parse(PhoneHW.requestCamera())`。accepted 只代表请求已受理。获准后由用户另一次点按启动 dexSession。收到 camera_busy 时等占用方释放，禁止自动循环抢占。
2. 应用在 Java 中用 CameraManager 选相机及支持的输出尺寸，使用 ImageReader 的 Surface 建立采集会话。不要调用 `PhoneHW.camera("start", ...)`。在应用内分析，及时关闭每张 Image，只向页面发小型结果。
3. stop 时先禁止新打开请求，停止采集并关闭 CaptureSession、CameraDevice、ImageReader。对每个已受理的 openCamera 请求，包括 stop 后迟到的 onOpened，关闭设备并等待对应的 onClosed；同步失败的打开请求不需要等待。保持回调线程运行，直到所有请求结束，再退出线程并从 stop 返回；不要在回调线程上阻塞等待自身。部分启动失败和出错时也要清理。页面离开后不能继续采集。
4. stop 正常返回是相机释放的契约；插件应在 2 秒停止期限内完成。超时、进程断开或异常时，宿主解绑后最多保留锁 2 秒，并可在观察到相机从不可用变为可用时提前释放。这是尽力恢复，无法保证厂商回调或相机服务已完成清理；此后仍可能出现 camera_busy 或打开失败，不要自动循环重试。

真机验证：实现一个可记录 openCamera、onOpened、stop 和 onClosed 时间的测试插件。先确认 onClosed 先于 stopped，再反复立即切换到宿主滤镜预览及其他 DEX 相机会话；分别在打开刚受理、已打开和页面退出时停止。另模拟 stop 抛错、卡住超过 2 秒及服务进程断开，检查锁在恢复窗口内保持、窗口结束后可再次尝试，并记录打开失败和实际回调顺序。该步骤须在目标设备执行，不能由离线测试代替。

## 文件引用和另存为

确认 list 返回 `fileExport: true`。声明 files.pick，每一步由用户独立点按，解析调用返回的 JSON，检查 accepted 或 error。

- 从 onPhoneHWFile 取得 path。单次 DEX 可调用 `PhoneHW.requestFile(path, input, requestId)`，仅生成文件时 path 传空串。DexPlugin.call 收到 JSON 字符串，字段 input 是业务参数，source 是本应用私有文件路径或空串，destination 是待创建的缓存路径。按只读方式打开输入，写完输出并关闭文件后返回短字符串。不要把文件内容编码进消息。
- `onPhoneHWResult(requestId, result)` 成功时有 output 和新的 result.path，提交结果最多 32 MiB。只保留 files/ 引用。原始选入文件或生成文件均可调用 `PhoneHW.saveFile(path, mime, name)` 交给系统另存为，处理 `window.onPhoneHWSave({saved,path,error})`，取消为 cancelled。导出失败时外部提供方可能留有不完整文件。

## 助手调用

仅给用户明确需要的、可安全独立调用的单次模块增加动作。例如 modules 中有 ID 为 math 的 native 模块，在 phonehw 增加 `"actions":[{"id":"square","module":"math","description":"计算输入整数的平方"}]`。也可选 dex，不能绑定 session。默认每个模块限一个动作，按原协议接收输入。描述必须准确覆盖该动作可执行的操作，模块自身校验全部输入。不要把具有额外副作用的通用执行器当只读动作授权。同 UID 只运行可信代码。

无业务界面时，先写好 actions，再在工程目录运行 `sh "$S" grant-page` 生成极简授权页。只用于替换模板，保留手写页面。动作变化后同步更新授权页。候选试启动期间只渲染、绑定事件和报告就绪，不运行动作或写入正式数据。

1. 页面为每个动作提供授权和撤销入口。用户点按时调用 `JSON.parse(PhoneHW.grantAction("square"))`。accepted 仅表示已受理，系统对话框需用户明确确认。已有授权时同一入口可撤销。监听 `window.onPhoneHWGrant` 的 action、allowed 并刷新状态。
2. 已授权后在项目目录执行 `sh "$S" action square 12`，原样传递单个 UTF-8 字符串，最多 8192 字节。结果读取 output、pid、version 或 error。命令使用已认证本机会话，不打开 WebView。不可代替用户确认授权、绕过 tap_required 或在拒绝后自动重复调用。
3. status 查看 actions、grants 和最近 32 条 audit。动作审计省略输入和输出。发布或回滚后重新授权。在途操作可能已经产生效果，超时或切版后先核对状态。

## 一个模块提供多个动作

要求宿主和发布脚本支持 `actionProtocol`。独立插件如有自己的清单校验也需支持该字段。在 schema 3、minRuntime 5 的单次 dex 或 native 模块上显式选用 `json-v1`。所有模块合计最多 16 个动作，应用内 ID 唯一，逐个授权、撤销和审计。示例字段如下。

~~~json
{
  "modules": [{"id":"text","type":"dex","mode":"oneshot","entry":"local.plugin.Main","abi":1,"actionProtocol":"json-v1"}],
  "actions": [
    {"id":"count","module":"text","description":"计算文字的 Unicode 码点数"},
    {"id":"upper","module":"text","description":"把英文转为大写"}
  ]
}
~~~

命令仍传原始字符串。执行 `sh "$S" action count abc` 时，宿主核对 count 的独立授权后将 `{"action":"count","input":"abc"}` 传给模块。即使该模块暂时只注册一个动作也按此格式接收。后端须解析外层 JSON，按外层 action 精确分派，拒绝未知动作。input 始终是字符串，不能用其中的字段改派动作。8192 字节限制针对原输入。页面自行调用 native.call 或 dex.call 时仍需自行组织参数。红外动作继续使用单独的原始输入模块，不允许声明 json-v1。

## 无界面红外动作

需要包含 native.ir 动作支持的宿主和发布脚本。仅当应用声明 ir.transmit、动作显式声明 `"effect":"native.ir"` 和 `"stateKey":"remote"`，且绑定单次 native 模块，才会在授权后把编码结果交给红外发射器。普通动作仍只返回模块输出。宿主在调用编码器前和发射前都核对授权。编码器接收 `agent ` 前缀和原输入，必须自行限制允许的业务操作。输出包含 frequency、pattern 和非空 state 对象。发射成功后将 state 写到 stateKey，页面 native.ir 也用该键保存，单独切换动作可省略 state。

从 `agent find`、`agent help` 和按需读取的 `agent context` 获取已安装版本的目标、输入约束和设定含义。按[回执及状态版本协议](agent.md)保存请求 ID，依赖已有设定时使用条件执行。`sent_unconfirmed` 只表示手机已发射，设备是否收到未知。`stateSaved` 为 false 时说明保存失败，不要重发。

新版页面可用 `JSON.parse(PhoneHW.readVersioned(key))` 同时读取原始字符串 value 和非负整数 stateVersion。用 `PhoneHW.writeIfCurrent(key, value, stateVersion)` 条件写入，失败时重新读取。计数按应用、数据键和已绑定的资源分别保存，未写入时为 0。即使同值写入也会递增，异常中断可能跳号。版本仅用于比较。已有 writeData 也会推进版本。红外页面可用 `PhoneHW.requestIfCurrent('native.ir', input, stateVersion)`，冲突返回 state_conflict，不发射。

## 实时滤镜

`sh "$S" new my-filter "光感滤镜" camera`。使用模板的离线界面、permissions 中的 camera、空 modules 和 assets/filter.glsl。后置预览使用外部纹理，JS 只控制参数和接收统计，不能读取原始像素。不要把预览说成拍照、录像或识别。

- 入口函数为 `vec3 phonehwFilter(vec3 rgb, vec2 uv, float amount, int mode)`。用 GLSL ES 2.0 编写，0 保留原图。透明预览区露出下层 Surface。页面 ready 时不启动相机。
- 全屏预览真实点按用 `JSON.parse(PhoneHW.camera("start","{}"))`。有独立取景框时，按模板传 `JSON.stringify({viewport:[left,top,right,bottom]})`。四个边界取自 getBoundingClientRect()，以 WebView 左上角为原点，横向除以 innerWidth，纵向除以 innerHeight，均为 0–1。布局、旋转、滚动改变时调用 `PhoneHW.camera("viewport",payload)` 同步。旧宿主若不识别 viewport，需更新到含取景框修复的版本。宿主负责旋转和等比裁剪，着色器不要再次旋转画面。
- 检查 accepted 和 error，系统权限通过后仍须重新点按。用 `PhoneHW.camera("filter",JSON.stringify({mode:1,amount:0.8}))` 切换，模式 0–255，强度 0–1。结束用 `PhoneHW.camera("stop","{}")`。
- 验收要看真实画面。对准有水平线、文字和圆形的物体，确认方向正确、圆形未变成椭圆、画面居中且不覆盖控件。横竖屏、快速切换滤镜、先选滤镜再开预览都要验证，避免只看帧率和旋转日志。
- 新宿主的片元着色器优先使用 highp，旧宿主或不支持时使用 mediump。噪声、哈希和颜色计算都要限制中间值范围，避免大系数三角函数和精度丢失。每档都用有明暗层次的同一场景对比原片、默认强度和两端强度。0% 应还原原片，100% 黑白应保留明暗层次且没有明显偏色。全黑、纯白、局部黑块都视为失败，即使渲染帧率正常。
- 绑定 window.onPhoneHWCamera，处理 running、stopped 和 error。切后台释放资源，回来由用户重新开启。验证切换、横竖屏、退出重开和错误恢复。统计是预览管线采样，不能代表屏幕实际显示延迟。

## 权限请求与重试

麦克风会话在 `resume` 时若返回 `permission_pending`，宿主会结束旧会话。页面立即丢弃旧会话 ID，忽略它迟到的 `stopped`，显示「等待授权」并禁用启动和继续。收到 `onPhoneHWMicrophonePermission` 后恢复「开始」按钮，授权成功也必须由用户重新点按，调用 `session("start", "mic")` 创建新会话。不要继续使用旧 ID。相机和麦克风的授权回调仅在对应请求等待期间处理，`permission_cancelled` 表示取消，可返回待机重试。

原生相机 `camera("start", ...)`、原生会话麦克风 `session("start", "mic")` / `session("resume", ...)` 和 DEX `dexSession("start", ...)` 必须在前台由真实点按触发，且声明对应权限。权限缺失时返回 `{ "error": "permission_pending" }`，此时会话或预览尚未启动；另一权限请求正在进行时返回 `permission_busy`。分别监听 `onPhoneHWCameraPermission`、`onPhoneHWMicrophonePermission` 和 `onPhoneHWBluetooth`，结果为 `{granted, error}`：允许后提示用户再次点按，拒绝或请求不可用时显示 error，不自动启动。DEX 同时需要相机和蓝牙时先申请相机，再由后续点按申请蓝牙；两者获准后再点按启动。显式 `requestCamera()`、`requestBluetooth()` 仍返回 accepted 表示请求受理，结果由相同回调提供。
