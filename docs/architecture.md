# DSH Pod 系统架构

以一次阅读器更新为例，DSH Pod 的对话层确认要改的工具，手机 Ubuntu 构建候选版本，PhoneHW 试启动后再切换。用户与 AI 看到的是同一份应用目录。

---

## 1. 核心设计原则

1. **Agent 直接维护源码**。工程保存在手机 Ubuntu 的 `~/apps/<slug>`。AI 可以结合 `SPEC.md`、源码和已有的 Git 历史理解需求，复用项目组件和开源库。需要让对话直接调用某项功能或定位到页面时，再声明相应的动作和上下文。
2. **把“生成 → 构建 → 部署 → 执行 → 反馈修正”连成闭环**：AI 能力提升带来的收益取决于整条迭代链路是否顺畅。系统提供编译报错、运行日志、页面诊断与构建缓存，必要时由用户补充截图，让 AI 每次改动都能获得明确反馈。
3. **宿主最小化，非 APK 轻交付**：宿主 APK 负责处理 Android 系统边界（权限申请、硬件生命周期、隔离执行进程、系统文件选入/另存为、原子发布与回滚）。业务逻辑按需求以脚本、离线页面、DEX、SO 或会话形式交付，更新无需重装独立 APK。
4. **同时面向人和 AI，开发态与运行态解耦**：同一套工具、数据与版本，人通过界面使用，AI 通过结构化协议或源码理解直接调用与复用，双方可在对话与使用现场双向交接。Ubuntu 既负责开发构建，也可按需作为 Linux 运行后端；纯依赖 Android 本地资源的已发布工具可在停止 Ubuntu 后独立冷启动。

---

## 2. 四层系统架构

```mermaid
flowchart TB
    subgraph L1["1. 交互与编排层（DSH Pod）"]
        Chat["DSH 对话 + phonehw-native Skill"]
        Hub["统一入口「我的应用」（对话 ＋ 菜单）"]
    end

    subgraph L2["2. 源码与构建层（手机 Ubuntu · 按需运行）"]
        Workspace["~/apps/&lt;slug&gt;（源码 / SPEC.md / Git 近 10 次提交）"]
        Toolchain["手机端工具链（Clang 18 + NDK 27 / JDK + D8 / Node / Python）"]
        CLI["plugin.sh · release.mjs · agent.mjs"]
    end

    subgraph L3["3. Android 宿主运行时（PhoneHW · 稳定内核）"]
        PageHost["PageHost（本地认证会话）"]
        AppStore["AppStore（版本库 / 数据隔离 / 授权 / 回执 / 审计）"]
        PluginPage["PluginPage（离线 WebView / 点按校验 / ✦ 现场交接）"]
        PhoneApps["PhoneApps & ToolMenu（桌面「我的应用」/ 快捷方式 / 管理）"]
        HwGate["硬件与系统边界（Camera2 / GLSL / Audio / IR / BLE / SAF）"]
    end

    subgraph L4["4. 独立执行进程（同 UID · 崩溃隔离）"]
        DexService["DexService（单次 DexPlugin & 前台 DexSession）"]
        NativeRunner["libphonehw_runner（单次 SO & 前台 NativeSession）"]
    end

    Chat <--> CLI
    Hub <--> PageHost
    Chat --> Workspace --> Toolchain --> CLI
    CLI <-->|"PHW3 本地会话"| PageHost
    PageHost --> AppStore
    PhoneApps --> AppStore
    PhoneApps --> PluginPage
    PluginPage <--> AppStore
    PluginPage <--> HwGate
    AppStore --> DexService
    AppStore --> NativeRunner
```

### 各层职责边界

| 层级 | 负责什么 | 刻意不做什么 |
| --- | --- | --- |
| **DSH Pod** | 对话入口、检索已有工具、编程调试、统一入口「我的应用」 | 新建托管应用默认共用同一个入口 |
| **手机 Ubuntu** | 工程源码、`SPEC.md`、现场编译 DEX/SO、脚本测试 | 不参与已发布本地应用的常规冷启动 |
| **PhoneHW 宿主** | 版本存储、试运行门禁、逐项授权、原生入口与硬件生命周期 | 不内嵌 PDF/BLE/空调等具体业务代码 |
| **AI 生成的应用** | 业务规则、算法、界面以及可选的 AI 动作与路由声明 | 业务知识随版本交付，不污染全局 Skill |

### 开发依赖与离线运行

开发期由手机 Ubuntu 获取[项目依赖](../dsh-go/skills/phonehw-native/references/dependencies.md)，按固定摘要缓存模型和二进制资源。发布时应用代码仍受单文件 32 MiB、整包 64 MiB 限制。通过 `import-model` 导入的权重有独立快照，每次只接受一个不超过 512 MiB 的模型。新绑定在重开页面后生效，更新同名模型与回滚代码相互独立。

激活后的前台页面使用 `sensors`、`location`、`system.actions` 和各自的真实点按调用订阅或系统动作。网页音视频走 `camera.web`、`microphone.web`。托管资源可同源读取，`wasm` 单独启用 WebAssembly 编译，`model.files` 允许读取该应用的模型快照。新接口需查能力标记，仅凭 Runtime 5 版本号无法确定是否支持。

### PhoneHW 三层能力边界

开发和调试时需明确区分三类能力入口，避免把完整硬件桥接接口和托管页面默认权限混为一谈：

| 能力面 | 通道与执行环境 | 可用能力 | 生命周期与前提 |
| --- | --- | --- | --- |
| **Runtime 5 托管应用边界** | `PageHost` / `PluginPage` / `DexService` / `libphonehw_runner` | 离线 WebView、SAF 文件选入与另存为（`pickFile` / `saveFile` / `requestFile`）、触感、单次/前台 `DexSession`（受系统权限和设备支持限制的 Android 公开 API，含 `bluetooth` 与 `dexCamera`）、单次/音频 `NativeSession`（NDK / Vulkan / 16 kHz PCM）、红外发射（`native.ir`）、Camera2 GLSL 滤镜预览 | 脱离 Ubuntu 独立运行；硬件与动作需前台点按或逐项授权，离页自动回收前台会话 |
| **PhoneHW 0.3（PHW3 底层桥接）** | `SensorServer` + 抽象 Unix Socket + `SCM_RIGHTS` 共享内存（支持 DMA-BUF） | 设备实际提供的传感器、GPS、拍照/录像/原始 I420 帧、麦克风、录屏、编解码器、BLE、NFC、USB Host、红外、Wi-Fi RTT、电量/温控/网络、GPU/NPU 状态及原生插件单次调用（详见 [phonehw-bridge.md](phonehw-bridge.md)） | 需在「手机传感器桥接」手动启动服务并配置本次会话令牌，面向手机 Ubuntu 的 CLI / Python / C 客户端 |
| **上游 DSH 与手机 Ubuntu 生态** | DSH 引擎 + tawcroot Ubuntu | 屏幕操控、通知、剪贴板、日历、应用启动，以及 Python / Node / Git 及按构建配置提供的 Clang / JDK | 仅在开启 DSH 引擎 / Ubuntu 环境时可用 |

---

## 3. 六种运行时形态

托管应用在 `package.json` 的 `phonehw` 字段声明形态（主线 `schema: 3`、`minRuntime: 5`）。一次性脚本可直接留在 Ubuntu，无需打包。

| 形态 | 声明与入口 | 执行方式 | 关键边界 |
| --- | --- | --- | --- |
| **Offline Web** | `modules: []`，离线 `index.html / style.css / ui.js` | 隔离 origin 的 `PluginPage` WebView | 禁止内联脚本/样式、外网与 `iframe`。支持系统文件选入（`pickFile`）与另存为（`saveFile`），单文件上限 32 MiB |
| **单次 DEX** | `type: "dex", mode: "oneshot"`，实现 `DexPlugin#call` | 独立 `DexService` 进程，`InMemoryDexClassLoader` 加载 | 单 DEX 上限 96 KiB，限时 10 秒。支持 `requestFile` 直接传递私有文件路径，避免消息内编码大文件 |
| **前台 DEX Session** | `type: "dex", mode: "session"`，实现 `DexSession` | 复用私有 `DexService` 进程，单线程串行处理 `start / send / stop` | `emit` 异步推送事件。支持 `bluetooth` 与 `dexCamera`（Camera2 原始帧）。页面离屏/退出即回收 |
| **单次 Native SO** | `type: "native", mode: "oneshot"`，导出 `phonehw_call` | `libphonehw_runner.so` 独立子进程，SHA-256 校验 | SO 上限 8 MiB，限时 10 秒，输出上限 4095 字节。可链接 Android NDK 公开库与 Vulkan |
| **前台 Native Session** | `type: "native", mode: "session"`，导出 `phonehw_session` | 常驻独立子进程，本地 Socket 控制面 + 共享内存音频槽 | 每次借用 2048 字节 PCM（16 kHz 单声道 64 ms），慢处理自动丢旧块。暂停/退后台立即释放麦克风 |
| **GLSL 实时相机** | `permissions: ["camera"]` + `assets/filter.glsl` | Camera2 → `SurfaceTexture` → OES 外部纹理 → `GLSurfaceView` | 入口 `phonehwFilter(rgb, uv, amount, mode)`，优先 `highp`。宿主负责旋转与按 `viewport` 等比裁剪 |

---

## 4. 存储隔离、发布门禁与一致性

### 4.1 按应用 ID 分开的四类存储

在 Android 宿主私有目录中，每个稳定 `appId` 严格划分四个区域：
1. **不可变版本目录**：按版本号保存校验后的页面与后端产物，激活后只读，支持多版本并存与回滚。
2. **持久化用户数据**：通过 `readData / writeData` 与带版本号的 `readVersioned / writeIfCurrent` 存取，数据与版本分开保存。默认卸载保留数据，回滚不会恢复历史数据。
3. **资源快照与文件**：`imports/<sha256>/` 存放导入快照，具名导入将名称映射到摘要。用户选入或生成的私有文件保存在 `documents/` 下，页面用 `files/` 路径引用。
4. **运行元数据**：当前版、上一回滚版本 `previous`、递增 `revision`、逐项授权记录、审计日志与红外回执。

### 4.2 原子发布与最小动作路径

```mermaid
sequenceDiagram
    participant AI as 手机端 AI (release.mjs)
    participant Store as Android AppStore
    participant Page as 候选 PluginPage

    AI->>Store: 1. 上传产物 + SHA-256 + expectedRevision
    Store->>Store: 2. 校验清单、ABI、摘要与数据格式兼容性
    Store->>Page: 3. 启动候选试运行（禁止访问硬件与写正式数据）
    Page->>Page: 4. 渲染 DOM 并执行可选 phonehwHealthCheck()
    alt 2.1 秒内调用 PhoneHW.ready() 且检查通过
        Store->>Store: 5. 复核 revision，原子切换版本
        Store-->>AI: 返回新 version / revision
    else 白屏 / 报错 / 超时
        Store->>Store: 保留原激活版本不变
        Store-->>AI: 返回失败，按需另查日志与可用截图
    end
```

- **单次动作调用**：无界面调用动作时，`AppStore.invoke()` 先验证清单、版本与逐项授权，再仅按需准备该动作对应的单个模块（DEX 或 SO），不初始化页面，也不受同应用内无关模块缺失影响。
- **单模块多动作（`json-v1`）**：每个应用最多声明 16 个动作，宿主按已鉴权动作名将动作名称与输入包装为 JSON 分派，逐项授权、撤权与审计。

### 4.3 三层一致性与副作用保护

| 标识 | 约束对象 | 作用 |
| --- | --- | --- |
| `revision` | 应用版本与导入资源 | `context / run` 用 `--at <version> <revision>` 绑定读取时的版本，切版或回滚后自动报 `revision_conflict` |
| `stateVersion` | 单个业务数据键 | 页面与 Agent 共用条件写入（`writeIfCurrent` / `--state`），防止基于过期基准做相对修改 |
| `requestId` | 单次物理副作用（如 `native.ir`） | 保留最近 32 条红外回执。重复请求复用回执不重发，超时先查回执。结果如实标注 `sent_unconfirmed` |

---

## 5. 双界面协议（人 ↔ AI 协作）

### AI 发现与调用链路

- **标准流程**：`find → help → context / run → open / handoff`。
- **可选声明 `assets/agent.json`**：应用按需声明 `summary`、`uiWhen`、公开的持久化字段 `context`（最多 8 KiB）、离线关键词索引 `lookup`（`agent-index.jsonl`，无需启动后台 WebView）以及结构化深链 `routes`。
- **精准交接（Handoff）**：对话检索命中后返回带版本的路由锚点，点开页面时应用经 `PhoneHW.openRoute()` 定位并调用 `acceptRoute()`。

### 页面内双向交接（`✦` 入口）

除全屏相机预览外，托管页面提供 `✦` 悬浮入口，严格区分两种意图：
- **问 AI（`ask`）**：调用页面可选的 `window.phonehwContext()`，携带当前内容摘要与返回锚点放入可预览的草稿（可复制，支持时可带到新对话，不自动发送），处理完可跳回原位置。
- **让 AI 修改（`edit`）**：带回 `id`、`version`、`expectedRevision` 及可选现场上下文。AI 先核对本地工程与版本，需要时另查诊断记录。

### 应用入口和清理边界

DSH Pod 的「我的应用」面板（`dsh-go-phonehw-hub`）和 Android 桌面的「我的应用」读取同一份目录。发布托管工具时，无需为每个应用单独注册插件。面板与桌面都支持归档、恢复和保留数据管理。面板的「存储管理」还可以盘点 Ubuntu 工程，盘点本身不删除文件。旧独立插件的注册、Android 版本、保留数据与 Ubuntu 源码分别管理。

卸载前，客户端核对当前版本、修订号和宿主能力。宿主先写入修订号递增的 `uninstallPending` 墓碑，再清理文件和同步快捷方式。若进程中断，下次读取会继续清理。普通卸载保留数据，只有明确请求并且宿主声明 `supportsClearDataOnUninstall` 时，客户端才会组合卸载与永久清除。保留数据也可单独清除。GC 保护当前版本、上一版及在用快照。详见[管理说明](../dsh-go/PACKAGES.md)。

## 6. 安全边界与非目标（Non-Goals）

| 机制 | 真正保护什么 | 不能保证什么 |
| --- | --- | --- |
| **同 UID 校验 + 会话令牌** | 阻断手机上其他第三方 App 访问本机接口 | 不能隔离同 UID 下可信插件代码彼此访问私有目录 |
| **独立进程（`DexService` / `libphonehw_runner`）** | 宿主可以终止超时的执行进程，降低崩溃对主进程的影响 | 不是针对恶意二进制代码的安全沙箱 |
| **逐项授权 + 真实点按 + 升版撤权** | 防止 AI 未经确认触发硬件或外部副作用 | 无法阻止同 UID 恶意原生代码绕过协议直调系统 |
| **离线 WebView + 隔离 Origin** | 阻断页面联网、外链脚本与跨应用数据串读 | 不替代机主对本机代码的基本信任判断 |

**刻意不做的事**：第三方应用商店与签名分发、跨租户重型沙箱 / WASM 隔离层、通用后台常驻服务管理器（相机/音频/DEX 会话限定前台）、自建声明式原生 UI 框架、以及将具体业务模型固化进宿主接口。
