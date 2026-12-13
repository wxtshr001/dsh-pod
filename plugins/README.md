# 在 DSH Go 的 Ubuntu 中开发 Android 原生插件

[荣耀 WKL-AN80 实测记录](honor.log) 使用 targetSdk 28 测试 APK 和 tawcroot Ubuntu，复用正式桥接 AAR 源码。没有替换 DSH Go 正式包。测试程序通过 C 客户端发送请求，Python 与 CLI 另有本机单测。

## 接入

按 [同 UID 构建步骤](../dsh-go/README.md) 将新版 AAR 与 Ubuntu SDK 一起集成到 DSH Go side 包。宿主需启用原生库解压，以便从 nativeLibraryDir 启动 libphonehw_runner.so。启动桥接前勾选「本次允许可信原生插件运行」，默认关闭。运行 phonehw configure 配置本次令牌。

把 build/arm.tar.gz 和 plugins/examples 复制到 Ubuntu 工作目录。工具包需要 Ubuntu 24.04 arm64 基础库。它包含手机端 Clang 18、LLD 和 NDK 27 的 API 31 头文件及部分链接库。只在本机开发使用。重建可在本工作区的 WSL 中执行 bash plugins/toolchain/build.sh，包版本和摘要见 toolchain/packages.txt。

~~~sh
mkdir -p /tmp/phonehw-toolchain
tar xzf arm.tar.gz -C /tmp/phonehw-toolchain
compile() {
    sh /tmp/phonehw-toolchain/cc -O2 -shared -fPIC -I"$HOME/.local/include" "$@"
}
compile examples/hello/main.c -o hello.so
phonehw plugin run hello.so --input Honor
compile -DVERSION=2 examples/hello/main.c -o hello.so
phonehw plugin run hello.so --input reload
compile examples/gpu/plugin.c -lvulkan -o gpu.so
phonehw plugin run gpu.so
~~~

Python 调用方式为 Phone().plugin_run("hello.so", input="Honor")。每次提交完整的 ELF，返回 pid 和 output。热更新通过重新编译后再次调用完成，无需保留旧进程或重装 APK。示例入口见 [ABI](../ubuntu/native/phonehw_plugin.h)。宿主提供日志和单调时钟。插件可以直接链接 Android 公共原生库。当前编译脚本针对 C，不含 C++ 标准库。

## 边界

- 仅用于可信代码。沿用 PHW3 的 UID 和会话令牌校验，SHA-256 检查传输一致性，无法证明作者身份。同 UID 子进程提供崩溃隔离，拥有应用权限和数据访问能力。
- POST /v1/plugin/run 使用 sha256 和 input 查询字段，正文上限 1 MiB，编码后的完整路径上限 8192 字节。输入会出现在子进程命令行，勿传密钥。插件用 host->log 记录日志，保留 stdout 给宿主协议。输出最多 4095 字节 UTF-8。
- 同一服务串行执行，每次运行限时 10 秒。只支持单次调用，插件不要派生后台进程。尚未实现常驻插件、签名分发、相机或音频帧句柄 API。测试 hello 的 crash 和 timeout 输入专用于故障注入。

## 真机复测

在项目根目录执行以下 PowerShell。脚本使用独立临时测试包，运行结束后卸载。插件测试会主动触发一次子进程崩溃和一次超时。

~~~powershell
./build.ps1 -Probe
$serial = adb get-serialno
& "$HOME/miniforge3/python.exe" probe/run.py --serial $serial --plugins build/arm.tar.gz
& "$HOME/miniforge3/python.exe" probe/run.py --serial $serial
~~~
