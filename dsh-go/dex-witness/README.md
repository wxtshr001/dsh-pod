# Pod 双 DEX 并行验收（ARM64、Debug）
安装 CI 产物，在桌面应用列表打开「双 DEX 验收」（不需要先打开 Pod 或启动 Ubuntu）。
点「启动会话」，看到 tick 后点「运行单次模块」。保持前台，等待页面自动判定。
通过 = 不同 PID；同一 observe 会话至少两个 tick 真正位于 query 的 Android 单调时钟
执行区间内；query 返回后 observe 仍有后续 tick。测完点「停止会话」。
这是页面触发的 1 个常驻 DEX + 1 个单次 DEX；不测试两个单次请求、Agent 或硬件。
APK 独立包名 io.github.dshpod.app.dexwitness，不覆盖 Pod 或 Lab 6。
