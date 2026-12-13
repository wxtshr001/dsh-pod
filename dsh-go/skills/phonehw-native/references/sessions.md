# 前台常驻会话

用户只描述用途。需要持续计算、处理麦克风或在同一个 C 进程里调参时选择此模式。只做一次计算仍用 native。会话和单次调用都与宿主同 UID，只运行可信代码。

## 创建

~~~sh
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"
sh "$S" doctor session
dir=$(sh "$S" new spectrum "频谱仪" session microphone)
cd "$dir"
sh "$S" status
~~~

项目名按实际用途替换。无麦克风需求时省略最后的 microphone。确认宿主 runtime 至少为 3。生成的是可直接运行的计数器，按需替换页面和 backend.c。单后端会话用 schema 2、minRuntime 3、mode session、backend 为 native / phonehw_session / ABI 1。权限仅允许 [] 或 ["microphone"]。需要同时调用 Java 时使用[组合模块](runtime4.md)。按主技能的 build、check、publish 流程交付。已有项目升级时提升版本再 publish。

## 页面

先注册 window.onPhoneHWSession = msg => { ... }，页面就绪再调用 PhoneHW.ready()。用户点按时调用 JSON.parse(PhoneHW.session(action, payload))，两个参数都是字符串。同步返回 accepted 和 id，或 error。按 id 过滤旧消息。每页限一个会话。

- start 的 payload 为 none（每 100 毫秒 tick）、tone（内部 1 kHz 测试信号，不播放声音）或 mic（真实麦克风）。start、resume 都要前台点按。首次系统授权后需再点开始。被拒绝时提示用户并允许改选测试信号，不自动重试。
- event 发送最多 4096 字节 UTF-8 参数，不含 NUL。限制发送频率，队列满时 session_busy。pause、resume、stop 的 payload 使用空串。暂停释放麦克风并保留进程，停止、退出或页面离开前台结束会话。换音源先停，收到 stopped 再让用户点按开始。
- 回调对象含 id、state（running / paused / stopped / error）、pid、frames、dropped、latencyMs，可能含 output 字符串或 error。按最新快照渲染，慢页面会合并中间结果。出错时恢复开始按钮。不要每帧再申请授权。

## C 后端与验收

实现 phonehw_plugin.h 的 phonehw_session。create、start 收到音源名。event 接收参数。pcm 仅在回调期间借用 1024 个单声道 16 kHz 有符号 16 位采样，不能保存指针。还要处理 tick、pause、resume、stop、destroy。成功返回 0，输出为 NUL 结尾的 UTF-8，最多 4095 字节，无数据时置空。只回传摘要。每音频块约 64 毫秒，计算过慢会跳块，通信超时会结束会话。

先用 tone 验算频率，再经用户授权测试 mic。检查暂停、恢复和调参时 PID 不变，停止后能重新开始，切后台不再采集。确认无权限时有清楚的提示。不要保存原始音频或在日志里打印它。
