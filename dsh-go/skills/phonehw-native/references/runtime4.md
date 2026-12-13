# 组合模块与本页诊断

## 自动选择

先运行 sh "$S" list 获取宿主 runtime 和已发布应用，旧宿主不识别 list 时在现有项目运行 status。runtime 4 支持同一页面调用 C 和 Java。只有确需两类后端时才选择组合模板，例如用系统公开接口读取参数，同时用原生算法处理信号。用户不需要了解后端类型。

~~~sh
sh "$S" doctor hybrid
dir=$(sh "$S" new my-meter 仪表 hybrid)
cd "$dir"
~~~

模板的两个按钮分别演示两条调用路径。保留 package.json 中的注册 ID 和 index.mjs。phonehw 使用 schema 3、minRuntime 4、dataVersion 1、ui.entry 为 index.html。modules 允许 0–2 项，每种类型最多一个，id 为不重复的小写英文短名，允许数字和短横线，字母开头，最长 32 位。可选 title、description 的长度分别不超过 80 和 512，runtime 如填只能是 phonehw。

~~~json
"modules": [
  {"id":"native","type":"native","mode":"oneshot","entry":"phonehw_call","abi":1},
  {"id":"dex","type":"dex","mode":"oneshot","entry":"local.plugin.Main","abi":1}
]
~~~

后端路径和调用方法与单后端相同。需要连续处理时把 native 项改成 mode session 和 entry phonehw_session，按[会话说明](sessions.md)改写 C 和页面。每次调用独立消耗一次有效手势，不能让一次点击连续触发两次敏感操作。不得脚本模拟授权或在 ready 前调用后端。

permissions 仅声明需要的能力，不重复。microphone 需要原生会话。ir.transmit 用于已有红外接口。已有可信遥控器可只保留 native 单次模块并声明 ir.transmit，点按时调用 PhoneHW.request('native.ir', input)，一次完成本机编码和发送。发送成功无法确认设备是否收到指令。不要为自动测试发送真实设备指令。

## 验证与定位

多个入口并发编辑时，先取 status 返回的 revision，在单次发布、导入或回滚命令前指定期望值，例如 PHONEHW_EXPECTED_REVISION=7 sh "$S" publish。遇到 revision_conflict 重新读取状态，检查差异，勿直接覆盖。revision 记录应用激活和资源导入。普通 open、偏好写入和诊断记录不增加它。

~~~sh
sh "$S" status
sh "$S" inspect
sh "$S" logs
sh "$S" diagnose
sh "$S" screenshot /tmp/phonehw-preview.png
~~~

- status 查已提交版本和 revision。inspect 查看最近一次页面检查，确认 version、trial 和时间后再使用。布局检查包括空白、溢出、加载失败的图片、零尺寸和屏外元素。滚动区域或隐藏控件也可能被计入。负耗时表示当时没有数据。
- logs 查看最近的 JS、资源、DEX 和原生错误。诊断容量有限，优先处理最新可复现的问题。diagnose 合并状态与检查。先收集证据定位问题，再修复、提升版本、重新构建发布并验证。勿在错误消息中记录用户资料、原始音频、令牌或密钥。
- screenshot 导出最近一次候选试启动的本页 PNG。只对自己的窗口采集。截图和检查异步完成，缺失时稍后核对状态。截图可能包含个人数据，保留在本机临时目录，不加入 assets 或对外发送。普通 open 不刷新候选截图。页面 ready 只说明页面已启动，不能代替点按回归。
- 页面切后台会停止原生会话。计时任务用页面的 setInterval / setTimeout 和 visibilitychange 管理，恢复时重新核对真实时间。持久数据使用 readData/writeData，不依赖共享网页存储。
