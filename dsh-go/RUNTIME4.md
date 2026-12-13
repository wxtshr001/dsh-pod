# PhoneHW Runtime 4 · P0-4 至 P0-6

2026-12-12 在荣耀 WKL-AN80、Android 17、DSH Go 测试版 io.github.ccch1mneyyy.dsh_app.test 上验证。保留 1.8.2 的 Flutter、DSH 组件和原入口。正式版未改动。测试版使用本地调试签名，APK 和设备 base.apk 的 SHA-256 均为 23dba036dd7428f60539b4592447037b94538d57f313b3a2f8b3235f0f2a7629。

[测试 APK](../build/DSH-Go-PhoneHW.apk) · [手机 Skill 包](../build/phonehw-native.tar.gz) · [遥控器工程](../build/ac-remote-runtime4.tar.gz) · [模型使用说明](skills/phonehw-native/references/runtime4.md)

APK、Ubuntu 工具链和 Skill 分开部署。手机上的 Skill 与工作区已逐文件比对。测试应用未注册加号入口，已移入测试版私有目录 files/runtime4-test-archive。本轮验证保留此前的应用与用户数据。

## P0-4 · 状态、启动和资源

- [AppStore](../app/src/main/java/io/github/localsensorbridge/AppStore.java) 以应用 ID 划分锁。每次导入与发布使用独立暂存目录。一个应用同时只能有一个发布或回滚操作，导入可以与试启动重叠。页面加载、等待 ready 和校验大文件都不占用状态锁。提交时重新比对 revision。已有状态从 0 开始，发布、回滚或导入成功加一。普通打开和偏好写入不增加 revision。调用方可传 expectedRevision。版本激活后，旧页面不能继续写数据或发起后端动作。
- 以 state.json 的原子替换为提交点。首次访问会清理前一进程遗留的 .staging-* 与 .candidate 标记指向的未提交版本。标记损坏时不猜测要删除的目录。同一应用的近同时写入不同键按顺序保留，同一偏好键仍为最后一次成功写入生效。未加入历史版本自动 GC。
- [PluginPage](../app/src/main/java/io/github/localsensorbridge/PluginPage.java) 和 [PageHost](../app/src/main/java/io/github/localsensorbridge/PageHost.java) 优先从前台 Activity 启动。按应用生成独立 origin，旧内联应用另用独立域名。[启动脚本](../app/src/main/java/io/github/localsensorbridge/PageBootstrap.java) 在页面代码前加载，按窗口暂停和恢复标准函数式计时器，不调用全局 pauseTimers。支持 visibilitychange，不能冻结任意 JS 计算或第三方线程。
- [NativeSession](../app/src/main/java/io/github/localsensorbridge/NativeSession.java) 区分按钮停止与离页取消。后者中断套接字、终止子进程，由工作线程释放麦克风锁。快速重开在工作线程最多等待 200 ms 交接。托管库按只读路径和摘要加载，旧内联 SO 保留临时文件。托管 DEX 直接传字节数组。

## P0-5 · 应用包

- [发布校验](skills/phonehw-native/scripts/release.mjs)保留 schema 2。单次调用最低 runtime 2，常驻会话最低 3。schema 3 最低 4，modules 中允许一个 native 和一个 dex，或按需求省略。native 选择单次或会话，dex 为单次。支持可选标题、简介与 runtime 标识。权限仅接受 ir.transmit，以及有原生会话时的 microphone。候选页不允许动作和数据写入，每次敏感操作仍需独立真实点按。
- [空调遥控器](ac-remote/)沿用手机原有的 COOLIX 代码、界面和发送反馈，保留工具 ID remote。通过应用 ID 打开 0.1.0，重新编译后清单摘要与设备激活版本一致。设备端 [DSH 路由回归](test/ac-managed-route.test.mjs)通过。
- 这是同 UID 的可信本地开发环境。清单、手势和来源用于约束宿主接口，不能将任意原生代码视为已沙箱隔离。

## P0-6 · 诊断与构建

- [PageDiagnostics](../app/src/main/java/io/github/localsensorbridge/PageDiagnostics.java) 保存每个应用最近的检查与错误，JSON 合计最多 4096 字节。错误包含试运行标记、版本与时间。脚本异常、Promise 拒绝、console.error、缺失资源、DEX 和原生错误进入日志。先截断并按常见格式遮盖敏感字段，仍应避免打印用户信息。原生输出由 [PluginRunner](../app/src/main/java/io/github/localsensorbridge/PluginRunner.java) 并发限量读取。DEX 异常只把类名和首行写入诊断。
- 候选页 ready 后等待 WebView 视觉状态与窗口绘制，再由 PixelCopy 抓取自己的 Window。PNG 宽度 540 px，在应用私有目录保留最近一份候选截图，普通打开不重拍。导出使用临时票据。页面检查和截图异步完成，检查结果供调试使用。DOM 体检统计空白、横向溢出、裂图、零尺寸、屏外元素和加载时间。荣耀上的 innerWidth 会随宽内容扩展，故采用 documentElement.clientWidth 判断横向溢出。
- [脚本](skills/phonehw-native/scripts/plugin.sh) 提供 list、status、inspect、logs、diagnose、screenshot 和 hybrid 模板。[缓存](skills/phonehw-native/scripts/cache.mjs)分模块校验输入和输出摘要，覆盖工程源码、本地头文件、ABI、构建脚本与工具链标识。修改界面时仍执行校验，跳过后端编译。自定义项目外部依赖仍要加入缓存输入。

## 真机验收

| 项目 | 结果 |
|---|---|
| [并发与启动](test/runtime4.mjs) | 旧版在 ready 前写入触发 504。最终构建同一用例 208 ms 打开。并发 4 次导入 revision 增加 4，过期请求被拒。慢候选等待期间可读取状态，新的导入令旧候选提交返回 revision_conflict。模拟中断留下的有效候选标记和暂存目录已回收。 |
| [组合应用](test/hybrid-smoke.sh) | [试启动截图](../build/hybrid-pixelcopy.png)显示无点按调用被拒、写入返回 false。[点按实测](../build/mixed-final-s.png)同页 C 返回 144，Java 返回 dex，异常正常回传。 |
| [故障注入报告](../build/hybrid-report4.json) | 视口 377、文档 460，横向溢出为 true，裂图 1 张。记录到 404、JS 抛错、Promise 拒绝、脱敏的 console、SO stderr 及 Java IllegalArgumentException。报告 3387 字节，未保留测试密钥或异常第二行。 |
| [后台计时器](../build/hybrid-ticks4-s.png) | 100 ms 间隔的页面被另一页面覆盖 2.5 秒，后台计数增量 0，回到前台后恢复。 |
| [阻塞取消](test/session-smoke.sh) | cancel 模式的测试插件在收音后故意阻塞 5 秒。两次退出释放耗时 34、33 ms，重开正常。未保存音频。 |
| [频谱仪](../build/spectrum4final-s.png) | 1,000 Hz，PID 495，暂停恢复后共处理 166 块、丢块 0。进程命令行指向 versions/0.2.0/backend.so，code_cache 无临时插件 SO。 |
| [旧 DEX](../build/dex4legacy-s.png) 与[托管 DEX](../build/dex4managed-s.png) | 均读出 1320 × 2868，系统报告 7 个可用模式。 |
| [阅读器](../build/tide4result-s.png) | [七项故障用例](test/package-faults.mjs)均通过。仍为 2.0.0，第二章、插图和书签保留。 |
| [遥控器](../build/ac4setting-s.png) | 从原加号入口打开，关机状态下设定温度从 26 改至 27。没有发送真实红外指令，未验证空调响应。 |
| 缓存 | 只改 CSS，两个模块均命中。破坏测试 SO 后只重编译 native，恢复原摘要，DEX 继续命中。 |

本机 40 项 Node 测试、6 项阅读器测试和 9 项 SDK 测试通过。Android 构建、签名校验和 lint 通过，保留旧 targetSdk、备份配置、图标和硬编码文本警告。Skill 格式校验通过，手机 DSH 的模型与用户调用标志均为 true。以上为单台设备测试。后台服务、无界面执行、独立离线冷启动与应用分发留待后续阶段。
