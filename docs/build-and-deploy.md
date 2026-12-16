# 构建、集成与部署指南

本文档面向希望从源码构建 **DSH Pod**、打包集成测试版 APK、初始化手机端 Ubuntu 工具链以及运行回归测试的开发者。

---

> **要完整 APK？** 直接看[第 3 节](#3-从独立源码构建)。第 2 节是单独开发桥接层的 Windows 路径，完整构建不依赖该步骤。已有集成包时从[第 4 节](#4-手机侧-ubuntu-环境初始化)开始。

## 1. 环境前置条件

| 组件 | 推荐版本 / 说明 |
| --- | --- |
| **JDK** | JDK 17 及以上（设置 `JAVA_HOME`） |
| **Android SDK / Build Tools** | Android SDK 36，Build Tools `36.0.0`，`cmdline-tools/latest`（设置 `ANDROID_HOME`） |
| **Android NDK** | PhoneHW 使用 `27.2.12479018`，Flutter 3.47.7 主应用还需 `28.2.13676358` |
| **Python / Node** | Python 3.11+，Node.js 20+（用于打包脚本与回归测试） |
| **设备目标** | Android 12+（API 31+）`arm64-v8a` |

> **说明**：签名密钥库、上游原包 APK、会话令牌、手机备份及构建产物均不纳入 Git 仓库。

---

## 2. 构建 Bridge AAR 与 Ubuntu SDK

在仓库根目录（PowerShell 7.4+，需先准备好离线 Gradle 缓存）：

```powershell
# 完整构建（Android AAR + Debug 宿主 + Ubuntu 0.3 SDK 归档）
# 注：完整打包 Ubuntu 原生库需要 ../dsh-gpu-experiment/compute/build/sysroot 中的 ARM64 文件
./build.ps1

# 仅构建 Android 模块与 bridge-release.aar
./build.ps1 -AndroidOnly
```

主要构建产物：
- `build/phonehw-release.aar`（或 `bridge/build/outputs/aar/bridge-release.aar`）：同 UID 集成用 Android Library（默认不含可选 QNN 模块）。
- `build/phonehw-ubuntu-0.3.tar.gz`：Ubuntu 侧 Python SDK、`phonehw` CLI、C 源码与 ARM64 `libphonehw.so.3`。
- `build/phonehw-debug.apk`：独立调试宿主（UID 与 DSH Pod 不同，仅用于独立调试，无法直接服务于已有 DSH Pod 安装包）。

---

## 3. 从独立源码构建

按[本地候选构建与发行检查](RELEASE.md)导出完整源码，从导出目录构建 Android arm64。应用 ID 为 `io.github.dshpod.app`，调试版额外带 `.debug` 后缀。上游的 `--run` 和 `--side` 均不用于本项目。

从本仓库根目录准备源码。以下示例使用 Linux x86_64，先确认 [Flutter、JDK、Android SDK 及交叉编译器](RELEASE.md#构建-android-arm64) 已就绪。

```bash
git clone https://github.com/ccch1mneyyy/dsh-Go.git ../dsh-upstream
python3 -B dsh-go/prepare_source.py ../dsh-upstream
cd build/dsh-pod
sha256sum -c SHA256SUMS
cd phonehw
bash dsh-go/build-local.sh debug
```

脚本读取上游固定提交，并在新目录中应用 PhoneHW、独立应用标识、服务配置与应用资源。APK 输出在 `build/dsh-pod/upstream/app/build/app/outputs/flutter-apk/`，手机端技能归档在 `build/dsh-pod/phonehw/build/phonehw-native.tar.gz`（均相对原仓库根目录）。完整依赖及签名步骤见[发行指南](RELEASE.md)。

历史 [Windows 重打包](../dsh-go/packaging/README.md)只用于核对旧版问题。原 APK 中的图片和预编译 Flutter 代码不会被这种方式替换，禁止将输出当作独立版发布。

## 4. 手机侧 Ubuntu 环境初始化

普通用户安装、初始化 Ubuntu 并配置模型后，直接提需求。下面的命令仅供开发者验证和诊断。

### 4.1 自动安装与恢复

- 构建时通过 `probe/page.c` 生成 ARM64 页面客户端，和共享库、头文件、Python SDK、CLI、`phonehw-native` 技能一起写入 APK。原 SDK 归档仍可用于排查旧版兼容问题。
- 正常启动在进入 DSH 对话服务前校验安装包，补齐缺失文件，仅更新仍与先前安装记录匹配的文件。安装器不清空工程、用户数据或手动改过的同名文件。检测到冲突就停止自动覆盖。
- 自动注册会核对内置 Hub 的摘要、web profile 和链接，不依赖稍后才同步的插件开发 Kit。已有正确注册会复用，冲突或半完成的注册需先诊断。注册完成不代表客户端已刷新，需要实际打开面板确认。
- 安全模式跳过安装。PRoot 和 tawcroot 在启动前给准备流程最多 12 秒，失败后继续启动引擎，后续正常启动可重试。Direct 模式在需要准备时会尝试兼容启动，保留原启动偏好。

### 查看开发环境与按需依赖

在手机 Ubuntu 的目标工程中，用 \`sh "$S" capabilities --dev\` 查看本地环境，\`--system\` 查询脚本可用的系统工具。完整硬件桥接已启用时再加 \`--bridge\`。输出中缺失的能力或运行时版本不代表该硬件不存在。

项目所需的 Python wheel、npm 包、WASM 和模型可在开发阶段按[依赖指南](../dsh-go/skills/phonehw-native/references/dependencies.md)获取。Python 需要可用的 venv 与 pip，npm 需要与锁文件兼容的版本。单独导入模型时请核对[存储与内存边界](../dsh-go/skills/phonehw-native/references/models.md)。下载资源和将其打进公开 APK 是两件独立的事，分发前需另行核对许可证和署名要求。

### 4.2 选择开发能力

本地 Debug 默认 `full`，普通 Release 固定使用 `base`。在导出的源码快照的 `phonehw/` 中构建：

```bash
DSH_POD_TOOLS=base   bash dsh-go/build-local.sh debug  # 不内置编译器
DSH_POD_TOOLS=native bash dsh-go/build-local.sh debug  # 仅 ARM64 Clang/LLD + Android API 31 sysroot
DSH_POD_TOOLS=full   bash dsh-go/build-local.sh debug  # native + Java/D8/Android API
```

原生工具由构建机从固定版本和 SHA-256 校验的 Ubuntu 24.04 ARM64 软件包及 NDK 27 sysroot 生成。单独重建归档可在构建机执行：

```bash
NDK_SYSROOT="$ANDROID_HOME/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/sysroot" \
  bash plugins/toolchain/build.sh
```

`NDK_SYSROOT` 指向 sysroot 目录而不是 `usr/`。手机不会运行桌面 NDK 的编译器；它使用离线包内的 ARM64 Clang/LLD。手机端 `sh "$S" doctor native` 会启用随包工具并实编 ARM64 `.so`，不联网。通过后可用 C 模板构建；还要实际启动插件才能确认宿主加载和运行正常。现有工具链不包含通用 C++ 运行库支持。

准备 Android 本机环境时，「同时下载 DEX 编译工具链」默认关闭。勾选并接受 Android SDK 许可后，Pod 会在基础环境准备后尝试后台下载 JDK 17（ARM64）、D8 和 android.jar，约 321 MB；预留至少 900 MiB 空间。组件使用固定版本和 SHA-256 验证，实编探针过后才安装至 `/opt/phonehw/java`；失败不影响基础环境，不覆盖已有工具链。

已安装环境可按需补装。先读 [Android SDK 许可](https://developer.android.com/studio/terms)，确认接受后运行：

```sh
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"
sh "$S" setup dex --accept-android-sdk-license
sh "$S" doctor dex
```

后台下载的结果可从 `/var/lib/dsh-app/phonehw-dex-setup.log` 查看。预编译 DEX 的运行、纯网页工具和 C/C++ 工具链不受这个选项影响。

内置工具链配置仅用于本地调试，不用于公开发行。构建需要 Linux 的 `dpkg-deb`、Android SDK 36、Build Tools 36.0.0、NDK 27.2 和可访问的 Ubuntu ARM64 软件镜像。使用 [Clang 打包脚本](../plugins/toolchain/build.sh) 和 [Java 打包脚本](../plugins/java/package.sh)，在**构建机**下载并校验依赖。工具随引擎层安装，首次检查或构建对应任务时启用，已有本地安装优先。该模式会增加包体和磁盘占用，不应用于公开发行。

### 4.3 全新安装检查

使用独立、无历史 PhoneHW 环境的测试安装。不要清除用户数据。先在对话「＋」打开「我的应用」，点「离线计数器」，核对草稿、发送、构建、发布、桌面重开及计数保存。再检查重复启动不会多出第二个入口。出现异常时在手机 Ubuntu 检查以下状态。

```sh
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"
sh "$S" doctor dev
sh "$S" doctor web
sh "$S" list
sh "$S" hub-status
# 仅在完整开发包检查
sh "$S" doctor native
sh "$S" doctor dex
sh "$S" doctor session
```

`doctor web` 检查文件与令牌是否存在，`list` 验证与页面宿主的实际通信。页面令牌与底层桥接令牌不同，禁止记录或发送令牌。仅在确认没有冲突、Kit 可用且尚未注册时，用 `sh "$S" hub-install` 补注册。旧独立插件的迁移与清理见[应用包与回滚](../dsh-go/PACKAGES.md)。

---

## 5. 测试与回归验证矩阵

项目测试按层级拆分，修改前建议先跑快速离线回归，涉及 Android 宿主或硬件边界时再跑真机检查：

| 测试层级 | 执行命令 / 入口 | 覆盖范围 |
| --- | --- | --- |
| **Node 快速回归** | `node --test dsh-go/test/release.test.mjs dsh-go/test/agent.test.mjs dsh-go/test/hub.test.mjs dsh-go/test/dex-bundle.test.mjs dsh-go/test/build-cache.test.mjs` | 发布打包、Agent 协议、Hub 面板、DEX 打包、构建缓存 |
| **Node 完整回归** | `node --test "dsh-go/test/*.test.mjs" dsh-go/ac-remote/midea-native.test.cjs` | 包含 Shell 分支、页面引导、授权页、相机布局与红外动作集成测试 |
| **JVM 离线回归** | 见 [tests/jvm/README.md](../tests/jvm/README.md) | `AppStore` 状态机、多动作分派、红外去重回执、书库迁移、相机锁恢复 |
| **Android 构建与 Lint** | `./gradlew.bat :app:assembleDebug :bridge:assembleRelease :app:lintDebug :bridge:lintRelease` | Java/C 编译与 Android Lint 静态检查 |
| **Ubuntu SDK 单测** | `sh tests/sdk.sh`（Linux 环境） | `phonehw` CLI、Python SDK、C 库与 MCP |
| **真机硬件与预览检查** | `./tests/hardware/run.ps1`（需连接解锁的测试机） | 滤镜灰阶精度、相机锁回收、传感器/音频/相机/Vulkan 通道（详见 [HARDWARE-CHECK.md](../dsh-go/HARDWARE-CHECK.md)） |
| **真机运行时冒烟** | `dsh-go/test/runtime5.mjs` · `multi-action.sh` · `dex-session-smoke.sh` · `health-smoke.mjs` · `library-smoke.mjs` | 独立冷启、逐项授权、前台 DEX 会话、坏版本回滚与数据保留 |
