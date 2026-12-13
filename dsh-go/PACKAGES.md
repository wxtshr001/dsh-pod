# 本机应用包与回滚 · P0-2

手机里可以直接说“帮我做个能记住进度的阅读器”或“把上次做的应用恢复到昨天的版本，保留我的数据”。[手机应用助手](skills/phonehw-native/SKILL.md) 沿用内部名 phonehw-native。它会根据需求选择既有工具、离线页面或原生后端，日期不明确时先核对版本记录。技能由模型按描述选择，自动命中不作保证。

## 桌面快捷方式与工具内 AI 菜单

在「我的应用」点「钉到桌面」，或在非相机托管应用右侧的 ✦ 菜单选「添加到桌面」。需要桌面支持并由用户决定是否添加。图标按应用 ID 生成，打开时重新解析已发布版本。重复添加会尝试更新已有图标。卸载时请求系统禁用已有图标，同 ID 重装后请求重新启用。桌面如何显示由启动器决定。没有 Ubuntu 时可运行完全依赖 Android 本地资源的工具。

- ✦ 可上下拖动。选择「问 AI」或「让 AI 修改」后先预览草稿，确认后转到同一 APK 内 DSH Go 的新对话框。独立桥接 APK 没有 DSH 分享接收器，可手动复制草稿。该流程不自动发送消息，不保证返回原会话或恢复未保存的页面。
- 草稿使用页面打开时的版本、修订号和应用提供的可选现场数据。不会自动抓取页面全文、日志或源码。页面未提供现场时仍可请求修改。应用更新后，原独立任务再次进入前台时会重新载入已激活版本。用户数据须由工具自己保存。
- 工具无法运行时，从「我的应用」的「管理」进入原生恢复页，可撤销全部 AI 动作授权或选择留存版本试启动。即使当前清单损坏也能读取版本记录。恢复需要完整的 state.json 和可用的历史版本。撤销不取消已经开始的操作，也不会更改 Android 系统权限。
- 此功能需要更新 Android 宿主。对话草稿使用上游的文本分享接收器。测试时分别检查桌面冷启动、分享草稿、系统返回、更新重开和白屏回滚。历史 Runtime 5 耗时数据不能当作本次快捷方式的实测值。

## 统一工具入口

[我的应用](skills/phonehw-native/hub/) 是 DSH Go 和荣耀桌面共用的应用目录，旧版面板叫「手机工具」。安装测试 APK 后，还需在同一测试包的 Ubuntu 中部署完整的 `phonehw-native` 技能包。已有工具链的设备可在技能包所在目录执行以下步骤。

~~~sh
tar -xzf phonehw-native.tar.gz -C "$HOME/.dsh/skills"
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"
sh "$S" hub-install
sh "$S" hub-status
~~~

`hub-install` 先用 Kit 检查面板，再按需注册。重复运行不会重复添加入口。`hub-status` 同时核对 web profile 和链接目标，`registered` 只表示磁盘注册正确。若显示 `conflict`，先核对同名插件来源，禁止覆盖。部署后在对话「＋」、聊天插件面板、全部功能和状态条实际打开「我的应用」。若仍显示旧内容，重新加载 DSH Go 插件或重启引擎，再分别核对已有对话与新对话。

托管应用直接运行 `sh "$S" publish`。检测到 web 配置、Kit 和 dsh 命令时，发布成功后会检查并尝试补注册统一入口。注册失败不回滚已发布版本，先用桌面「我的应用」核对，修复入口即可，无须再次发布。仅在明确需要独立插件时使用 `--plugin`。已有独立入口保留。

- 面板每页 10 项。问 AI 和让 AI 修改只写入草稿。状态条订阅期间每 30 秒刷新，归档保留数据和原入口，恢复后才能再钉到桌面。
- 卸载移除 Android 托管版本、授权和诊断，请求桌面禁用图标。默认保留本机数据、导入文件及文档，同 ID 兼容版本可复用。永久清除可在保留数据页单独确认，也可在支持组合清除的新宿主上勾选。用户数据被清除后仍保留修订号，以拒绝旧请求。回滚和卸载确认一分钟后失效。超时先刷新，禁止盲重试。
- 在「存储管理」查看 Android 占用和历史版本、导入快照的预计回收量。占用按文件逻辑长度估算，统计不完整时只给下界。Ubuntu 源码盘点完成后面板自动更新，断线时可手动刷新。更完整的逐工程清单可用 `sh "$S" inventory`，包含应用目录、默认或自定义应用根目录及历史 `/opt/phonehw` 下的 PhoneHW 工程。扫描有时间和文件数限制，`incomplete` 为真时不能据此断定资源不存在。
- 「孤立工程」仅表示没有匹配的 Android 安装、保留数据和独立注册，也可能是未发布的草稿。不会自动删除源码、依赖或 Git 历史。仅在获得明确授权后，在目标工程内运行 `sh "$S" clean-build` 预览，再用 `sh "$S" clean-build --confirm <id> --preview <digest>` 清理仍与默认构建记录相符的产物。

### 旧插件在对话「＋」中仍可见

1. 先用 `inventory` 对照同一 ID 的 Android 安装、保留数据、源码和独立插件注册。先从「我的应用」核实托管版本可用。仅在用户要求时，从 DSH Go 插件管理移除旧独立入口。移除入口不卸载 Android 应用，卸载 Android 应用也不会移除独立插件。
2. 再次盘点。仅当独立插件已注销、`staleLink` 为真且用户明确授权时，运行 `sh "$S" clean-link --id <id> --confirm <id>`。它只解除 web profile 下指向同名 PhoneHW 工程的旧链接。注册状态未知、目标不匹配或仍在使用的链接会被拒绝。
3. 重新加载 DSH Go，验证新旧对话「＋」以及桌面应用。此工程使用预编译的 Flutter 前端，解除文件链接不能直接刷新其内存菜单。若仍有失效项，保留现状并记录客户端版本与复现步骤，不要重复卸载或删除源码。

本地验证可将 `DSH_KIT_DIR` 指向上游 dsh-go-plugin 的 kit 目录，运行 `node --test dsh-go/test/hub.test.mjs`，覆盖插件加载、面板渲染与效果解析。该测试使用模拟目录，不访问手机。

打开、回滚、卸载和清除数据使用 DSH 的延后反馈，页面请求超时 5.5 秒，反馈预算 7 秒。卸载、清数据、清理历史文件和回滚完成后，Hub 通过实时订阅通知当前面板重新读取应用列表。延后结果只返回提示，避免使用协议禁止的延后刷新效果。若连接中断，请手动刷新核对结果，勿重复提交。候选页须在 2.1 秒内报告 ready，之后有 1.5 秒完成健康检查。启动阶段资源错误也会阻止激活。候选截图完成或放弃后才显示菜单，相机页面不挂菜单。

桌面打开与 DSH 定位交接使用同一应用的页面所有权。新页面通过就绪和路由检查后旧页面失去写入权限并关闭。交接失败不替换旧页。后台查询和已授权动作不抢占页面。

## 发布和恢复

[测试 APK](../build/DSH-Go-PhoneHW.apk) 已装到荣耀 WKL-AN80 的 DSH Go 测试版。正式版保持不变。仍沿用 1.8.2 预编译的 DSH 和 Flutter 组件、本地调试签名以及独立部署的 [Ubuntu 技能包](../build/phonehw-native.tar.gz)。在已有 PhoneHW 工具链的设备上，将技能包解压到 /root/.dsh/skills/。APK 本身不含完整开发环境。

保留 DSH 的 package.json、index.mjs 和加号入口。没有 phonehw 或使用 schema 1 的已有应用继续走原协议。新项目运行 [plugin.sh](skills/phonehw-native/scripts/plugin.sh)，支持 web、native、dex。首次 install 执行校验、发布、试启动及 DSH 注册，更新只需提升版本号并 publish。试启动需要 DSH Go 在前台。已有注册入口通过应用 ID 查找当前版本，回滚不改工作目录。status 可查已发布版本，构建记录写入工程 .phonehw/history/。

~~~sh
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"
cd /opt/phonehw/tide-reader
sh "$S" status
sh "$S" open
# 以下各命令都会打开所选版本，分开执行
sh "$S" rollback 1.0.0
sh "$S" rollback 2.0.0
~~~

[读书应用源码](../build/reader-project.tar.gz) 含示例的 v2 工程和历史清单。[两个已发布版本](../build/reader-versions.tar.gz) 保留各版本的页面及校验清单，均不含用户进度。示例支持单本无加密 EPUB 的章节文字、PNG/JPEG 插图和章节书签。导入由 Ubuntu 侧执行，未实现完整 EPUB 排版、书架或手机文件选择器。

在空白环境恢复示例时，先将工程解到 /opt/phonehw/tide-reader，将 [示例书](../build/tide.epub) 放到 /tmp/tide.epub。已有工程请勿覆盖。

~~~sh
cd /opt/phonehw/tide-reader
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"
python3 import_epub.py /tmp/tide.epub imports
sh "$S" import imports
sh "$S" install
~~~

要试用对话搜索，需要将仓库 reader 下的新版 ui.js、style.css、assets/agent.json 和 import_epub.py 一起纳入阅读器工程，提升版本并发布。旧示例压缩包不含这些改动。默认导入不会建立索引。需要搜索时用 `python3 import_epub.py --agent-index /tmp/tide.epub imports-indexed` 生成新的导入目录，再用 `sh "$S" import imports-indexed` 切换。通过 `agent find search` 找到实际 ID，按[对话调用说明](skills/phonehw-native/references/agent.md)查询进度、执行 search 并打开选中段落。搜索和定位本身不改写阅读进度。换书或切换版本后应重新搜索。

首次仅安装 v2 不会自动产生 v1 的发布记录。要复现升级可在首次安装前使用 1.0.0 目录的三个页面文件及对应版本号，再换成 2.0.0 的页面、更新版本号并 publish。导入时使用新的空子目录，先检查内容。import 选择整个目录作为新的资源快照，跟应用版本切换独立。

**换书和迁移。** 先升级宿主，保留原书并发布包含新版 `assets/agent.json` 的阅读器，再换书。首次激活时，宿主将旧的 `reading` 进度与当时的书绑定。旧记录没有书籍标识，若此前已换书，请先恢复与进度对应的原书。旧宿主或尚未升级的阅读器仍共用一份记录。

阅读器通过 `context.libraryFile` 声明默认导入目录中的 `book.json`。宿主按这个文件的 SHA-256 隔离 `context.key` 对应的数据，页面和 Agent 使用同一份记录。更换书籍后各自保留进度和书签，重新建索引、回滚应用或保留数据重装都不会丢失。重新生成的正文文件字节不同时视为新书。未声明的其他键仍由整个应用共享。每个应用只支持一组绑定，保留数据时不允许改绑。

## 实现约定

- [发布工具](skills/phonehw-native/scripts/release.mjs) 从工程中选择三个页面文件、assets/ 及所需后端，按 64 KiB 分块写入本机共享目录的随机票据，记录每个文件的长度和 SHA-256。PHW3 页面会话仅发送票据、应用 ID 和清单摘要。成功或失败都会尝试删除本次票据。导入和发布不经网络。
- [AppStore](../app/src/main/java/io/github/localsensorbridge/AppStore.java) 在 Android 私有目录复核路径、格式、摘要和大小。文件只读，已发布版本号不能复用。版本目录、导入快照、键值数据分离。单次最多 256 文件、单文件 32 MiB、合计 64 MiB，DEX 96 KiB、SO 8 MiB。上限是校验门槛，真机未做满额压测。
- [PluginPage](../app/src/main/java/io/github/localsensorbridge/PluginPage.java) 绑定固定版本和导入快照。初始化后由页面显式调用 PhoneHW.ready()，2.1 秒内成功才切换 state.json。超时关闭试启动页。候选页激活前不能写数据。页面自检不保证所有后续功能无误，仍需点按测试。
- readAsset 仅提供本应用可见的文本资源，图片走受限的离线资源路径。readData/writeData 按应用分区，每个值最多 1 MiB，原子替换。暂时只接受兼容数据格式，拒绝自动跨格式迁移。应用快照保留在宿主私有目录，在 Hub 中清除保留数据或清空整个宿主的应用数据会删除它们。暂未实现自动清理历史版本。
- 继续只运行可信代码。同 UID 的 Ubuntu、SO 和 DEX 能访问应用数据。上述目录限制针对页面接口，不能作为第三方沙箱。

## 荣耀真机验收 · 2026-12-12

| 验证 | 观察 |
|---|---|
| 手机端解析 EPUB | 原书 410592 字节，三个章节共用 405340 字节的 PNG。页面加载真实插图，超过原 120 KiB 限制。 |
| 升级 | [v1](../build/reader-v1-s.png) 读到第二章，[v2](../build/reader-v2-bookmark-s.png) 调整排版并新增第二章书签。 |
| 失败保留旧版 | [负向用例](test/package-faults.mjs) 测试资源截断、文件及清单摘要错误、越界路径、数据格式冲突、覆盖已有版本、启动异常。七项均被拒绝，[仍能打开 v2](../build/reader-damaged-v3-s.png)，无 v3 记录。 |
| 回滚与重启 | [回滚到 v1](../build/reader-rollback-s.png) 和 [重启测试版后](../build/reader-restart-s.png) 都保留第二章及其书签。宿主 PID 从 8581 变为 8589。最终切回 v2，实测从[加号菜单](../build/reader-launcher-s.png)打开[纸间阅读](../build/reader-final-s.png)。 |
| 其他后端 | [DEX v1](../build/p02-display-v1-s.png) 和 [v2](../build/p02-display-v2-s.png) 分别发布；[新 SO](../build/p02-so-s.png) 和 [旧 SO](../build/p02-legacy-s.png) 都返回 144。另一个应用读取不到阅读器书籍和进度，试启动写入被拒绝。 |

测试 APK SHA-256 为 f46024f84b2974307df2665e1b4ff6bc94c1093ddb7dcbca2f1870cd6a9f31c3。
