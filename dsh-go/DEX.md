# DSH Go 动态 Java 插件 · ABI 1

2026-12-12 在荣耀 WKL-AN80、Android 17、Ubuntu 24.04 ARM64 上验证。测试版为 `io.github.ccch1mneyyy.dsh_app.test`。本次继续使用本地调试签名、DSH Go 1.8.2 预编译组件和新构建的 PhoneHW。原正式版保持不变。

## 使用

在测试版聊天页面选择 **＋ → 屏幕模式 → 读取屏幕模式**。新需求可以直接说“帮我做个查看手机屏幕分辨率和支持的刷新率的小工具”。AI 选择实现方式。通用模板与 [屏幕示例](display-modes/java/local/plugin/Main.java) 分开维护。

手机端项目创建命令如下。新项目 ID 必须尚未使用。

~~~sh
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"
sh "$S" doctor dex
dir=$(sh "$S" new my-display 显示信息 dex)
cd "$dir"
# 修改 java/local/plugin/Main.java 和界面，或覆盖 display-modes 的三个页面文件及 java/ 目录
sh "$S" build
sh "$S" check
sh "$S" install
# 如需在 DSH Go 前台直接预览
sh "$S" open
~~~

插件入口为实现 [DexPlugin](../app/src/main/java/io/github/localsensorbridge/DexPlugin.java) 的公开类，需有公开无参构造器。宿主传入应用 Context，在工作线程调用。模板使用 Java 8 语法、API 36 编译桩、最低 API 31，按设备版本检查 API 可用性。用户点按后，页面通过 `requestAsync` 提交，按请求 ID 收到 `onPhoneHWResult`。详见 [Skill](skills/phonehw-native/SKILL.md)。

`package.json` 新增可选扩展字段。尚不支持的数据和权限声明在检查时拒绝。旧项目无此字段时按原有 SO 处理。

~~~json
{
  "phonehw": {
    "schema": 1,
    "ui": {"entry": "index.html"},
    "backend": {"type": "dex", "entry": "local.plugin.Main", "abi": 1},
    "mode": "oneshot",
    "permissions": []
  }
}
~~~

## 构建与恢复

- [测试 APK](../build/DSH-Go-PhoneHW.apk) 内含 DEX 服务和页面入口。源码构建时使用 [side 集成步骤](README.md)，专用页面会话由 side 清单中不导出的 PageHost 启动。完整硬件服务仍单独管理。此次验证了固定上游版本的补丁可应用，未从头重编整个 Flutter 项目。
- 从 PhoneHW 根目录执行 `./build.ps1 -AndroidOnly`，再用 WSL 执行 `bash plugins/java/package.sh`。脚本从 AAR 提取接口类，组合 Ubuntu OpenJDK 17 ARM64、SDK 36 的 android.jar 和 D8，供本机离线编译使用。可用 PHONEHW_SDK 指定 WSL 内的 SDK 目录。
- 在已有 PhoneHW 页面客户端、库及 DSH 检查器的 Ubuntu 里，将 [工具链](../build/phonehw-java-arm64.tar.gz) 解到 `/opt/phonehw/`，将 [技能包](../build/phonehw-native.tar.gz) 解到 `/root/.dsh/skills/`。这两个包本次已单独部署到手机，重置 Ubuntu 后需要恢复。旧版项目源码和用户数据不包含在工具链里。
- [示例完整包](../build/phonehw-display-modes-v2.tar.gz) 包含项目和手机编译的 v2 DEX。恢复时先备份同名工程，在空目录解压后从项目目录执行 `sh "$S" install`。

## 真机记录

| 检查 | 结果 |
|---|---|
| 手机编译 | javac 17.0.21.1、D8 8.10.9-dev，v2 再次全量构建 2.23 秒。Python RUSAGE_CHILDREN 报告的最大子进程 RSS 为 112952 KiB，非所有进程之和。 |
| v1 | [当前模式](../build/screen-v1-s.png)，插件 PID 1922，1320 × 2868，模式 2，120 Hz。 |
| v2 | [加号入口](../build/dsh-dex-menu-s.png) 和 [完整结果](../build/screen-v2-final-s.png)。模式 ID 1–7 依次为 60、120、120、120、90、60、30 Hz，与 dumpsys display 逐项一致。模式刷新率不代表实际渲染帧率。 |
| 热更新 | 两次运行的 DSH Go PID 均为 24444，安装 APK 摘要相同。切换 v2 只更改插件 Java 并编译，关闭重开页面。随后优化了页面排版。 |
| 冷进程 | 确认 DEX 进程不存在后，设备端发起点按前至宿主记录成功约 209 ms，单次采样含输入开销，不含页面绘制。连续点按分别产生 PID 3305 和 3485。 |
| 通用技能 | DSH 检出 phonehw-native，模型和用户均可调用。实测 [Java 模板回显](../build/dex-template-result-s.png)、[新 C 模板](../build/dex-native-template-result-s.png)、[原有 SO 返回 144](../build/dex-so-result-s.png)。 |
| 失败与恢复 | 无点按返回 tap_required。错误摘要返回 400 plugin_digest_mismatch。缺失入口、抛异常、主动结束进程和挂起分别返回 dex_missing_entry、dex_exception、dex_disconnected、dex_timeout。随后成功调用 PID 420。关闭挂起页后进程 5138 消失，宿主 PID 不变。 |

~~~text
APK  ca18a44121d74bc2a810e53a963e7b245f408f4b292b6ca9901a2f5d61e89eb1
v1   45de49af6e054d5fa46b18746b907f10d32f537dfa77d23e2ce50e22c071cbcd
v2   d182baef314f4fc93176b6e5f64d5b832514ee752dbe34678800e7c9706c7bf0
~~~

复测故障时，将 [测试入口](test/dex-faults/Main.java) 放入临时项目的 java/ 目录，运行 `sh /opt/phonehw/java/build-dex.sh java backend.dex`，将 [open.mjs](test/dex-faults/open.mjs) 放在 DEX 同级。前台运行 `node open.mjs normal` 并点 Run。参数可换成 digest、missing、throw、crash、hang。仅在调试包使用。

## 边界

只支持可信本地代码。宿主和 DEX 执行进程同 UID。进程分离用于故障恢复，摘要校验用于发现传输错误，均不能限制恶意插件访问宿主数据。本阶段单次调用限时 10 秒，页面和 Base64 后端总计 120 KiB。未实现常驻运行、第三方沙箱、应用版本回滚或多 DEX。
