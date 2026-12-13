# DSH Go + PhoneHW 个人 AI OS 实施交接

2026-12-13 · 讨论基线 `integrate/runtime5-agent` / `0ca292b` · 下文第一轮清单记录实施范围，勾选仅指代码已实现。

## 给下一个 Codex 会话

> 从当前 Git 仓库根目录工作。按用户最新安排先实现，后统一测试。保留旧应用、已有数据和并行改动。AI 可以自行选择 Ubuntu、托管应用或独立 APK。

**已实现。** 1A–1D 之后补了最小前台 DEX 会话、蓝牙授权、文件引用和系统另存为。旧 DexPlugin 与单 DEX 96 KiB 限制保留。详见 [Skill](skills/phonehw-native/references/runtime5.md) 和 [集成打包说明](packaging/README.md)。宿主不含扫描、GATT 或 PDF 业务。

**开发自检。** 前一轮 Node 106 项通过。此后只做定向编译和自检，覆盖会话声明、蓝牙权限选择、文件引用、App Java、Bridge AAR 和会话示例编译。旧 `build/DSH-Go-PhoneHW.apk` 仍为 `39a0b711…` 基线，未重打集成包、未部署。

**待统一验收。** 新版集成包、Skill 和 phonehw-api.jar 一起核对，重跑 1A–1D 回归。验证 [会话示例](test/dex-session-smoke.sh) 的异步事件、超时、离页切版、旧消息隔离和单次调用恢复。验证 PDF 选入、生成、另存、取消和失败清理，再验证 BLE 授权、扫描、连接、订阅和释放。

**旧包自由实验。** PDF 转独立 APK 后仍使用 WebView，系统 WebView 更新中断了实验，导出尚未通过。BLE 生成了 29155 字节独立 APK，未验证真实扫描、连接或订阅。

**相机增量。** 检测实验已分离到本地分支 `experiment/nanodet-f0350e0`，模型、原始文件和 SHA-256 清单在仓库同级的 `phonehw-experiments/nanodet-f0350e0/`。主线保留硬件 SDK、原有 QNN 和 GLSL 预览。前台 DEX 声明 camera 且不附着色器时，可独立申请授权并自行使用 Camera2。待统一验证授权拒绝与撤销、并发占用、停止、切版和异常重开。同步预览与分析仍需另行验证多输出、画面方向和 Surface 生命周期。

**工作区边界。** 同目录还有 `phone-sensor-bridge`，本次以带 `-integrated` 的仓库为准。保留已有修改和未跟踪文件，避免整文件替换、全仓格式化、批量暂存或还原。

```powershell
Set-Location -LiteralPath (git rev-parse --show-toplevel)
git status --short --branch
git log -3 --oneline
git diff --stat
git diff --cached --stat
```

## 1. 我们想证明什么

面向机主自己的可信 Android 手机和愿意折腾的用户。现阶段以探索和公开展示可行性为目标，商业化、应用商店和陌生第三方代码分发不在本轮范围。允许 AI 先做出粗糙但可用的工具，再通过真实使用、反馈和修改不断完善。

**核心问题是宿主 APK 保持不变时，手机上的 DSH Go 能独立创造、修改、复用多少种事先没有预设的能力。** 允许 AI 写代码、安装依赖、试错和排障。人负责表达意图、授权和判断真实世界的结果。每次准备修改宿主之前，先说明现有脚本、DEX、SO 或页面具体卡在哪里。

### 职责边界

| 归属 | 负责什么 | 设计约束 |
|---|---|---|
| DSH Go | 对话、发现已有能力、编程、调用、组合和维护，复用加号及 Hub | 先查已有工具。一次性需求直接解决，重复需求才沉淀工具，需要交互时再打开界面 |
| 手机 Ubuntu | 源码、脚本、编译器、依赖、测试及确需 Linux 的计算 | AI 可自行组织工程。编译语言可以变化，宿主只识别支持的产物及 ABI。依赖 Ubuntu 的工具明确标注 |
| PhoneHW 宿主 | Android 入口、硬件资源与生命周期、模块执行、版本激活、持久化、授权、诊断和恢复 | 让已发布的本地应用尽量脱离开发环境运行。保持边界小且稳定，按实测需要扩展 |
| AI 生成的应用 | 业务规则、算法、输入输出含义、数据结构、迁移和可选界面 | 声明真实动作及上下文。设备型号、温度范围等知识随应用版本交付 |

保留两条使用路径。用户可以通过「我的应用」直接打开已发布工具。AI 可以通过 `find → help → context / run` 完成任务，需要人查看或选择时再 `open / handoff`。普通脚本可留在 Ubuntu，不必一律包装成 PhoneHW 应用。

## 2. 先认清当前能力

| 已有事实 | 对实施的影响 |
|---|---|
| Runtime 5 已有独立启动、应用授权、动作调用、回滚、命名导入和诊断。整合版还有单模块多动作、状态版本与红外回执 | 复用 [ROADMAP 整合版复核](ROADMAP.md) 和 [Runtime 5 实测](RUNTIME5.md)。旧里程碑有历史描述，能力以当前源码、实际安装包和 `status` 为准 |
| 单次 DEX 拿到 Application Context，单 DEX 上限 96 KiB。单次 Native 和 DEX 有超时。已有前台 Native 会话与滤镜预览 | 不能由此推断已支持长期 Android 回调、任意 Activity 或通用图像流 |
| 托管应用发布需要三个页面文件，激活与回滚经过页面就绪和健康检查，逐项授权由页面触发。原生管理菜单目前能全部撤权 | 区分「日常调用无需打开页面」和「发布包完全没有页面」。本轮只解决前者的制作成本 |
| 基线的 [PageHost](../app/src/main/java/io/github/localsensorbridge/PageHost.java) 使用精简服务。完整硬件接口曾通过临时测试程序验证 | [硬件实测](HARDWARE-CHECK.md) 不能直接证明日常 DSH Go 包开放了原始相机帧。不要为了接 Ubuntu 放开整个 WebView 网络 |
| 同 UID 代码需要机主信任。独立进程主要用于故障隔离 | 保留授权、完整性检查、失败恢复与可追溯结果。不要承诺任意代码隔离、设备已响应或绝对不会改坏 |

## 3. 第一轮实施清单

### 1A · 让普通应用独立于 Cordis 插件

入口为 [plugin.sh](skills/phonehw-native/scripts/plugin.sh)、[release.mjs](skills/phonehw-native/scripts/release.mjs)、[agent.mjs](skills/phonehw-native/scripts/agent.mjs)、[旧入口模板](skills/phonehw-native/assets/index.mjs) 和 [Hub](skills/phonehw-native/hub/index.mjs)。

- [x] 普通 schema 2/3 托管项目默认只生成应用需要的文件和元数据。省去独立的 `index.mjs`、`cordis.patch.yml` 及对应注册声明。保留显式独立入口、Hub 安装和旧项目兼容路径。
- [x] 同步检查 `doctor`、`new`、`check`、`publish`、`install`、`open`。独立插件检查器仅在确需插件的路径使用。已声明插件但文件残缺应报错。旧式无 phonehw 字段或 schema 1 的内联包仍按旧方式打开。
- [x] 托管应用按已发布 ID 打开。复用 `agent open` 的结果判断或等价共用逻辑，保留现有命令约定。项目目录下只需可读的包名，避免加载本地草稿入口。直接指定 ID 继续支持脱离工程目录使用。
- [x] 修复 `release.mjs` 的 `open/status/diagnose` 错误处理。宿主报错或响应非法时非零退出，`open` 仅在 `opened === true` 时成功。只调用 `parseHostResponse()` 不能识别 `{"opened":false}`。保留有效诊断输出。

**验收**　没有 Cordis 文件和插件检查器的普通项目能发布、发现并打开。已发布应用的本地草稿入口损坏不影响打开。显式插件、旧内联包、已有遥控器加号入口和统一 Hub 均可用。模拟宿主返回失败，命令不会报告成功。

### 1B · 精简构建、发布与通用 Skill

- [x] 保留默认 C 和 Java 快捷构建及缓存。现有 `release.mjs` 已按产物收集文件，`backend.c` 限制在默认 Native 构建路径。打通并说明「自行编译 → 校验产物 → 发布」路径，无需新增语言注册表。默认构建缺少源码时仍应明确失败，避免误发布过期缓存。
- [x] 消除 `publish → check → release check → release publish` 中重复的客户端全量散列。保留独立 `check`、语法检查、发布时对实际暂存内容的校验、宿主收包校验及执行前必要校验。
- [x] 更新 [SKILL.md](skills/phonehw-native/SKILL.md)、[agent.md](skills/phonehw-native/references/agent.md) 和 [runtime5.md](skills/phonehw-native/references/runtime5.md)。让 AI 通过 `find/help/context` 读取已安装版本的真实能力。把具体遥控器包名、温度范围、模式和相对调温条件归回 [应用清单](ac-remote/package.json)、[应用上下文](ac-remote/assets/agent.json) 或应用内说明。迁移后验证 AI 仍能获得完成任务所需的信息。
- [x] 通用说明保留版本绑定、条件写入、去重、回执查询、未知结果不盲重试和 `sent_unconfirmed` 的含义。区分应用修订号 `revision`、业务键版本 `stateVersion`、单次操作标识 `requestId`。

**验收**　使用非默认源码布局生成的兼容产物能通过正常发布链。缺失、损坏或不匹配的产物仍被拒绝。普通发布只做必要的客户端处理。更换一个应用 ID 后，AI 仍能按发现结果正确调用，无需修改全局 Skill。

### 1C · 用现有页面机制支持纯动作工具

- [x] 参考 [multi-action.sh](test/multi-action.sh) 的最小页面。对没有业务界面的工具，允许 AI 或现有脚本在制作阶段按 `actions` 生成极简授权页。优先复用示例和模板，避免引入新包格式、运行时或独立 UI 框架。保留手写页面。
- [x] 每个动作单独显示说明和授权按钮。真实点按后调用 `PhoneHW.grantAction(id)`，由宿主确认，处理 `onPhoneHWGrant`。页面准备好再调用 `PhoneHW.ready()`。候选检查期间不执行动作、不写正式数据。

**验收**　以两个无副作用动作验证。只授权 A，退出页面后 A 可直接调用，B 返回 `needs_confirm`。授权 B、撤销 A 后结果反转。升级或回滚后须重新授权。此项无需修改 APK，暂缓零页面发布和新增原生管理界面。

### 1D · 缩小 Android 动作执行路径

入口为 [AppStore.invoke / Release.spec](../app/src/main/java/io/github/localsensorbridge/AppStore.java)、[PluginRunner](../app/src/main/java/io/github/localsensorbridge/PluginRunner.java) 和 [DexRunner](../app/src/main/java/io/github/localsensorbridge/DexRunner.java)。

基线的 `invoke()` 在选定动作和检查授权前调用页面级 `r.spec()`，会处理无关的 DEX、SO 和页面资源。Native 还会在启动时再次验摘要。前次评审用混合应用模拟了缺少无关 DEX 导致 Native 动作无法调用的情况。先用仓库测试固化目标行为。

- [x] 保留清单完整性、结构、版本和授权检查。按动作找到目标模块，按需准备目标产物。避免将完整页面初始化引入无界面调用。保持发布和页面试启动的全量检查。
- [x] 保留目标模块执行前的摘要、只读和格式检查。避免同一次动作重复校验 SO。维护 `json-v1` 的宿主分派、旧输入格式、审计、诊断和异常时释放引用的行为。
- [x] 保留现有红外效果路径。页面和 Agent 共用发射串行化，发射前复查版本与授权，预写回执，冲突拒绝，结果未知不重发。不要将同一保证扩展到宿主无法观察内部副作用的任意 DEX 或 SO。
- [x] 顺手清理经调用点和测试证实的冗余，例如未使用的单参构造器、纯转发函数和重复点按判断。若碰到并行修改则单独留待后续。避免为缩短文件行数重写整个 AppStore。

**验收**　混合应用中无关模块缺失不阻断健康目标的独立动作，目标模块损坏仍拒绝。未授权、版本冲突或伪造动作均不得执行目标。发布坏候选保留旧版。已有阅读进度、导入快照、逐项授权及红外回执回归通过。

## 4. 验证和交付

按改动范围执行。先记录基线及已有失败，新增测试应能区分改前与改后。未跑、跳过和通过分别报告。

| 层级 | 入口与检查 |
|---|---|
| 快速 Node 回归 | 仓库根目录运行 `node --test dsh-go/test/release.test.mjs dsh-go/test/agent.test.mjs dsh-go/test/hub.test.mjs dsh-go/test/dex-bundle.test.mjs dsh-go/test/build-cache.test.mjs`。另补覆盖 shell 实际分支的测试 |
| JVM、C 与完整 Node | 按 [离线回归说明](../tests/jvm/README.md) 配置 JDK、org.json、GCC 和环境变量。重点检查 [MultiActionTest](../tests/jvm/MultiActionTest.java)、[AppStoreTest](../tests/jvm/AppStoreTest.java)、[红外计数器集成测试](test/ir-action.test.mjs)。缺少 `DSH_KIT_DIR` 或 `DSH_BRIDGE_DIR` 时注明相关跳过 |
| 代码质量与构建 | 对修改的脚本执行语法检查和适用的静态检查。改动 Android 时执行对应 Gradle 构建与 lint。检查 `git diff --check` 和最终文件清单，区分并行开发引入的失败 |
| 真机 | 在可用的测试包上使用独立临时 ID，参考 [Runtime 5](RUNTIME5.md)、[双动作](test/multi-action.sh)、[健康检查](test/health-smoke.mjs) 和 [阅读器](test/library-smoke.mjs)。验证发布、离页调用、失败回退和数据保留。模拟发射测试不代表真实设备响应 |

Windows 可优先用 `$HOME\miniforge3\envs\slidelingua` 下的 Node 和 Python。手机 Ubuntu 脚本需在合适的 Linux 环境验证。每个改动保持可独立审查和撤回，若提交则遵循仓库 Lore 约定。交付时列出改动文件、减少了哪些依赖或步骤、测试证据和剩余风险。

## 5. 第二轮 · 冻结 APK，观察 AI 自己能做到什么

记录实际安装包和 Skill 版本、设备、已有依赖。仅给 DSH Go 描述任务和验收结果，允许它自己查能力、写代码、引入依赖、运行和修复。记录人提供的是授权或现场反馈，还是开发者代写代码。一次失败先定位原因，再判断是否需要宿主改动。

| 选取的真实任务 | 想验证的边界 |
|---|---|
| 给已有工具补一个动作，再组合两个工具完成一次任务 | AI 能否发现、维护、复用已有能力，避免重新做一套 |
| 离线 PDF 处理或照片相似度分析 | Ubuntu 生态、自定义构建及 Android 产物复用；区分开发时依赖与运行时依赖 |
| 自定义蓝牙设备面板 | 前台 DEX 会话能否独立完成连接、回调和退出清理 |
| 相机检测换成另一种视觉算法 | 保持 APK 不变时能否替换算法，记录预览与分析帧率、端到端延迟、持续温升和资源释放 |

检测实验可留作性能参照。若新算法仍需修改宿主，逐项区分取帧、缓冲归还、坐标变换、模型运行和业务解码。避免把某一模型的解码器固定成平台接口。

每个实验保留一行记录。

| 任务及验收条件 | APK / Skill 版本 | 复用了什么 | AI 自行完成的步骤 | 人工介入 | 首个无法跨越的限制 | 结果与证据 |
|---|---|---|---|---|---|---|
| 待填 | | | | | | |

按任务统计无需修改 APK 的完成数、AI 独立完成数、成功修改既有工具数、直接复用既有能力数。标出各自适用的任务总数，保留失败样本，优先看具体阻塞原因。

## 6. 第三、四轮 · 仅在实验有证据后推进

**第三轮只补真实的平台缺口。** 以下是候选方向，按实验结果取舍。

- 需要长期回调时，先验证一段可启动、收事件、停止、超时回收的 DEX 会话。已有 Native 会话能解决的先复用。
- 需要高频数据时，优先统一获取、归还和生命周期。相机可取最新帧，音频保序，传感器按时间批量交付，大文件传引用。按设备支持的输出组合验证裁剪、旋转、镜像和叠加坐标。
- WebView 或现有原生预览确实不足时，再试独立 Activity 承载动态 View。当前 `PluginPage.pending` 与 `AppStore.Gate` 都是进程内状态，跨进程方案要先验证版本归属、通信和崩溃清理。
- 确需 Ubuntu 运行时服务时，先验证已有服务能否通过现有 DEX 等入口调用，单独验证冷启动、退出和子进程回收。需要常驻服务的证据出现后再决定是否增加宿主管理。

**第四轮逐步迁出业务特例。** 有等价替代和回归证据后，再移动宿主中的特定编码约定、硬件处理和业务状态逻辑。通用回执抽象等第二种受宿主协调的副作用出现再评估。应用数据迁移、失败恢复和旧版可用性始终保留。

**暂缓事项。** 全套工具链 Profile、共享模块仓库、统一后台服务管理器、通用事务总线、WASM 或重型沙箱、声明式原生 UI、彻底冻结 APK、全量 DSH 自修改框架。若日后验证自修改，先复用上游安全模式与配置恢复，再验证插件源码和 Skill 的版本回退。上游配置恢复不能代替源代码回退。

**最后的判断标准**　下一次出现一个从未设计过的需求时，先看 AI 能否在手机上用现有能力把它做出来、用起来、改得动。若必须改宿主，留下可复现的限制和最小改动依据。
