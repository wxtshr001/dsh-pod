# 按需获取依赖

先使用 APK 随附的基础工具链，确认任务确实需要额外依赖后再获取。先确认来源可信、固定版本和完整 SHA-256；摘要必须由可信发布渠道独立提供，不能把刚下载文件计算出的摘要当作来源校验。禁止执行来源提供的 `curl | sh`、安装器或 npm 生命周期脚本。网络获取由助手按任务需要发起，不会在首次使用时自动下载。

下面的 `S` 是本技能 `scripts/plugin.sh`；也可用 `python3 -I "$HOME/.dsh/skills/phonehw-native/scripts/deps.py"` 代替 `sh "$S" deps`。执行前进入目标工程。

## 模型、WASM 与其他文件

~~~sh
sh "$S" deps fetch 'https://example.org/releases/model.bin' \
  --name example-model --version 1.2.3 --sha256 '<64位小写SHA-256>' \
  --max-bytes 536870912 --project-name example-model
sh "$S" import-model imports/example-model example-model
~~~

`fetch` 限 HTTPS（重定向也限 HTTPS），流式校验摘要，单项上限 512 MiB，共享缓存上限 2 GiB。`--max-bytes` 必须明确给出且不能超过 536870912；下载前检查磁盘剩余空间，缓存和工程在同一磁盘时计入两份。`--project-name` 可选；指定时复制到新建的 `imports/<名称>/model.bin`，绝不覆盖既有目录。该目录可交给 `import-model`；其它文件可省略该选项，仅使用输出的共享缓存路径。缓存以内容摘要去重，并保留名称、版本和原始来源记录。名称以小写字母开头，只用小写字母、数字和短横线，最多 32 位。来源记录移除 URL 查询参数。不要把令牌或秘密放入命令行。

`sh "$S" deps list` 列出对象和来源记录。仅在用户明确要求清理时，对选定摘要运行 `sh "$S" deps gc <sha256>` 预览，再用返回的 `preview` 运行 `sh "$S" deps gc <sha256> --apply <preview>`。缓存不追踪其他工程是否仍引用该路径；清理前应核对。已复制到工程的文件不受影响；来源记录保留。忙碌或异常退出留下 `.operation-lock` 时先检查是否仍有操作，再由用户明确处理残留锁；不要删除其他文件。缓存容量只统计受管理的完整对象，不包括包管理器自己的缓存或异常中断的临时文件。

## Python

将完整依赖闭包写入工程内锁文件，每行一个精确版本及一个或多个可信 SHA-256，示例格式：

~~~text
example-package==1.2.3 --hash=sha256:<64位小写SHA-256>
~~~

`sh "$S" deps python requirements.lock` 在 `.phonehw/dependency-envs/python/<随机ID>/venv` 新建独立环境，从官方 PyPI 获取匹配的二进制 wheel，验证所有 hash，禁止源码构建，使用 `--no-deps`；因此必须自行列出所有传递依赖。命令输出环境路径；调用时使用该环境的 `bin/python`。若没有对应架构的 wheel 则会失败，应选择可用版本或实现方式，不能静默改为执行源码安装。锁文件、来源和完成标记保存在该环境的父目录；失败环境不会被自动删除或覆盖。依赖本身在将来被导入或运行时仍可执行代码，应审查来源及权限。

## npm

在工程中准备 `package.json` 和 npm lockfile v2/v3（`package-lock.json`），直接依赖必须写精确的 `major.minor.patch` 版本。锁文件每个包必须有官方 npm registry 的 HTTPS 下载地址及 SHA-256 或 SHA-512 integrity；不接受本地链接、Git、其他注册表或无摘要的包。然后执行：

~~~sh
sh "$S" deps npm package.json package-lock.json
~~~

命令在 `.phonehw/dependency-envs/npm/<随机ID>` 新建环境执行 `npm ci --ignore-scripts`，保存清单、锁文件及来源；不修改工程原有 `node_modules`、全局安装或既有环境。禁用安装脚本可能使某些包不可用，应明确说明，不自动放宽。命令只禁用安装阶段的脚本，不对以后运行的代码提供沙箱。锁文件必须在工程内且路径无符号链接。Python 和 npm 的包管理器各自可能保留其标准下载缓存；上述资源缓存与其清理命令不管理这些缓存。
