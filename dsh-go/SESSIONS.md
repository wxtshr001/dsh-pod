# 前台常驻会话与实时频谱仪 · P0-3

在荣耀测试版 DSH Go 中点 **＋ → 频谱仪 → 开始**。默认用 1 kHz 内部信号，不外放。停止后可切换麦克风。显示增益只改变频谱柱高度，电平始终表示原始信号相对于满量程的幅度，不能用作环境声压计。

用户可以直接说“帮我做个吉他调音器，边弹边看音高”。[手机应用助手](skills/phonehw-native/SKILL.md) 按需求选择页面、单次计算或前台会话。示例的 FFT 和界面独立放在 [spectrum](spectrum/)，通用模板是可以改变步长的计数器。

## 运行约定

- 继续使用 [schema 2 的应用包](PACKAGES.md)。会话包声明 minRuntime 3 和 mode session。只接受 native、phonehw_session 和 ABI 1，按需声明 microphone。旧版单次入口和 DEX 保留。具体参数参考 [Skill 会话说明](skills/phonehw-native/references/sessions.md)。
- [PluginPage](../app/src/main/java/io/github/localsensorbridge/PluginPage.java) 为已激活的前台页面接受用户点按。启动和恢复需要新的手势。每页一个会话。暂停释放麦克风，退出、切后台或切版本结束会话。更新前台同一应用时从当前页面启动试用页，就绪后关闭旧页。新版本不会自动开始录音。
- [NativeSession](../app/src/main/java/io/github/localsensorbridge/NativeSession.java) 和 [执行器](../app/src/main/cpp/session.c) 通过本地套接字传递控制消息与共享内存描述符。控制队列上限 8，停止优先。连接等待约 2 秒，套接字读写超时 1.5 秒。异常时关闭映射、释放录音设备并回收子进程。进程异常退出时无法保证执行插件的 destroy 回调。
- 每次借出一块 2048 字节缓冲区，16 kHz、单声道、1024 个有符号 16 位样本。回包后才能复用。音频块时长 64 ms。无音频时每 100 ms 触发 tick。慢处理时跳过过期信号或丢弃积压的完整录音块。页面同时只投递一次回调，忙时合并为最新快照。dropped 为宿主跳过的块数，未覆盖硬件内部丢采样或页面合并次数。latencyMs 统计本轮取块和处理往返，不含等待填满音频块及界面绘制。
- 仍为同 UID 的个人可信开发模式。声明、手势和页面隔离约束宿主接口，无法限制任意原生代码。没有后台录音服务。

## 荣耀 WKL-AN80 实测 · Android 17 · 2026-12-12

| 场景 | 观察 |
|---|---|
| 加号入口与编译 | 手机 Ubuntu 编译 ARM64 SO，安装 0.1.0，发布 0.2.0。从加号打开新版。DSH 已发现技能，模型和用户均可调用。 |
| [1 kHz 测试音](../build/p03-tone-s.png) | 显示 1,000 Hz 和 −8.7 dBFS。最终构建 PID 23627，调显示增益、暂停、继续后共处理 309 块，丢块 0。每 30 块抽样的往返约 0–1 ms。两次进程内存采样的 RSS 均为 56,588 KiB、PSS 均为 20,428 KiB。仅作短时观察。 |
| 麦克风 | PID 23903，第 30 块暂停并释放，继续后 PID 不变，第 53 块返回并释放，丢块 0。退出后未见执行器进程或会话临时 SO。未保存音频。 |
| [故障测试](test/session-smoke.sh) | 未声明麦克风被拒。每块故意耗时 170 ms，完成 12 块，跳过 18 块。阻塞 5 秒时约 1.5 秒报告 session_timeout。子进程提前退出报告 session_failed。原页面可再开正常会话。 |
| 版本切换 | 自检页前台发布 0.2.0，PID 21423 退出，重新开始为 21614。最终构建从 0.2.0 回滚到 0.1.0，PID 23390 退出，重新开始为 23443。已恢复 0.2.0。 |
| 兼容性 | [旧版](../build/so-legacy-test-s.png)和[新建的单次应用](../build/session-single-result-s.png)都返回 12² = 144。早期 p02-native 专门测试试启动期间禁止写入，直接打开已激活版本时其自检会主动报错，未用它作为常规回归样本。 |
| 待验证 | 当前设备已经授予录音权限，保留该设置。未实测首次系统弹窗拒绝及重新授权。Android 12 仅做了 API 静态检查。 |

## 复现与交付物

[测试 APK](../build/DSH-Go-PhoneHW.apk) 使用本地调试签名，复用 1.8.2 的 DSH 与 Flutter 组件。安装包和设备端 base.apk 的 SHA-256 均为 5019a3c8db6afca855799f9f090a9a807d4373fe2395047aa202ee3687384a0d。只更新测试版。手机的 Ubuntu 开发环境、[技能包](../build/phonehw-native.tar.gz)和[频谱仪工程与头文件](../build/spectrum-project.tar.gz)单独部署。

在已有 PhoneHW 工具链的空白测试环境，可将技能包解到 /root/.dsh/skills/，将频谱仪工程包解到 /opt/phonehw/，避免覆盖已有修改。手机已安装时用 status 和 open 即可。工程包含开发历史清单，历史版本的完整内容保存在原设备应用私有目录中。

~~~sh
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"
sh "$S" doctor session
cd /opt/phonehw/spectrum
sh "$S" status
# 新环境首次发布和注册时运行
sh "$S" build
sh "$S" install
~~~

在项目根目录可以复查算法和包格式。

~~~sh
cc -std=c11 -O2 -Wall -Wextra -Werror -Iubuntu/native dsh-go/spectrum/backend.c dsh-go/spectrum/test_fft.c -lm -o /tmp/phonehw-fft-test
/tmp/phonehw-fft-test
node --test dsh-go/test/release.test.mjs dsh-go/test/dex-bundle.test.mjs
~~~

故障脚本只在测试机 Ubuntu 手动运行。首次创建 session-check 项目并发布，不注册加号入口。在前台分别点 mic、slow、stop、exit、stall、normal、stop，等上一项完成再操作。再次验证从项目目录执行 open。
