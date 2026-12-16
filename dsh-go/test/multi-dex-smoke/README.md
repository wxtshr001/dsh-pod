# Runtime 6 双 DEX 真机验证

这是无硬件权限的合成用例。拷贝目录到手机 Ubuntu 的独立工具工程。用当前 PhoneHW Skill 的
`plugin.sh build`、`check`、`publish` 打包并打开；需要带离线 JDK/D8 的宿主调试包。

1. 点「启动会话」，等 observe 的 tick 连续增加。保存 observe PID。
2. 会话运行中点「运行单次模块」。应返回 query JSON，query PID 必须不同于 observe PID；
   返回后 observe 的 PID 不变，至少再增加 4 个 tick。
3. 点「授权 Agent 查询」并在宿主确认。会话仍运行时，以 CLI 执行
   `plugin.sh agent run phonehw-multi-dex-smoke query`，确认回执来自 query 且 observe 未停止。
4. 点击「停止会话」，确认 ticks 不再增加，query 仍可执行。重新启动会话并离开页面，
   验证 `phonehw_dex` 会话进程被回收，再次进入页面可正常启动。
5. 只改 query 模块源码，再运行 build，observe 应命中缓存。提高工具版本后发布完整快照，
   再回滚以验证模块不会混用不同版本。

本用例不证明相机或蓝牙资源隔离。三方真机执行前不要把「编译通过」记作上述步骤通过。
