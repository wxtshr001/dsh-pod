# Runtime 6：按模块打包 DEX

只在宿主报告 `namedDexModules` 和 `parallelDexSession` 时选择此格式。旧的 schema 2、schema 3（Runtime 4/5）继续使用项目根目录的 `backend.dex` / `backend.so`，现有调用不变。

```json
{
  "schema": 3,
  "minRuntime": 6,
  "dataVersion": 1,
  "ui": {"entry": "index.html"},
  "permissions": [],
  "modules": [
    {"id": "observe", "type": "dex", "mode": "session", "entry": "local.plugin.Main", "abi": 1},
    {"id": "query", "type": "dex", "mode": "oneshot", "entry": "local.plugin.Main", "abi": 1}
  ],
  "actions": [
    {"id": "query", "module": "query", "description": "读取观测结果"}
  ]
}
```

将上面的对象写入项目 `package.json` 的 `phonehw` 字段。把两个入口分别放在 `modules/observe/java/local/plugin/Main.java` 和 `modules/query/java/local/plugin/Main.java`。前者实现 `DexSession`，后者实现 `DexPlugin`。模块各自编译为 `modules/<id>/backend.dex`（各限 96 KiB），同名入口不会互相覆盖。可以把 `modules/*/backend.dex` 加入项目的 Git ignore。默认 `build` 独立缓存每个模块，`check` 和 `publish` 仍校验并提交一份完整快照。原生 C 模块继续使用 `backend.so`。

- 用户点按后用 `PhoneHW.dexSession("start", input)` 启动唯一的 session 模块。沿用原有的 send、stop 和会话回调。
- 页面点按后用 `PhoneHW.requestDex("query", input, requestId)` 发单次请求，在 `onPhoneHWResult` 收结果。需文件能力时声明 `files.pick`，再用 `requestDexFile(module, path, input, requestId)`。只有一个单次模块时，可继续用旧的 `requestAsync("dex.call", input, requestId)` / `requestFile`；有两个单次模块必须显式指定 ID。
- Agent 仍按已授权的 Action ID 调用单次模块，不接受文件名、模块路径或 session 启动命令。会话和单次请求各占一个执行槽，可以并行；两个单次请求不保证并行，繁忙时应等当前请求结束再由用户或调用方发起。页面离开时，前台会话沿用原有回收流程。
- 两个进程不能共享 Java 对象或静态变量。需要交接结果时，由工具定义版本化的快照并原子更新；不要让一次查询直接取得另一个模块的硬件句柄。两个进程仍是同一应用 UID，不构成权限沙盒。相机等独占硬件也不会因为有两个槽就可以重复打开。
