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

脚本读取上游固定提交，并在新目录中应用 PhoneHW、独立应用标识、服务配置与黑虎鲸素材。APK 输出在 `build/dsh-pod/upstream/app/build/app/outputs/flutter-apk/`，手机端技能归档在 `build/dsh-pod/phonehw/build/phonehw-native.tar.gz`（均相对原仓库根目录）。完整依赖及签名步骤见[发行指南](RELEASE.md)。

历史 [Windows 重打包](../dsh-go/packaging/README.md)只用于核对旧版问题。原 APK 中的图片和预编译 Flutter 代码不会被这种方式替换，禁止将输出当作独立版发布。

## 4. 手机侧 Ubuntu 环境初始化

安装测试版 APK 并首次启动内置 Ubuntu 运行环境后：

### 4.1 安装 `phonehw` Ubuntu 客户端（如需使用底层桥接 CLI / SDK）

独立版通过源码补丁写入 SDK。引擎正常启动时会自动将 `/phonehw-ubuntu-0.3.tar.gz` 原子写入 Ubuntu 根目录（安全模式跳过）：

```sh
work=$(mktemp -d)
tar -xzf /phonehw-ubuntu-0.3.tar.gz -C "$work"
sh "$work/install.sh" --user
export PATH="$HOME/.local/bin:$PATH"
```

### 4.2 部署 `phonehw-native` Skill、手机端编译工具链与统一 Hub

手机端编译工具链和技能需要单独部署。先核实测试包内的 Ubuntu 已有 `/opt/phonehw/page`、`/opt/phonehw/libphonehw.so.3` 和本机页面会话令牌。完整桥接服务的 CLI 令牌与页面会话令牌用途不同。只有 APK 和技能压缩包时，不能假定手机已具备编译环境。

1. 将仓库中的 `dsh-go/skills/phonehw-native/` 部署到手机 Ubuntu 的 `~/.dsh/skills/phonehw-native/`。
2. 若需在手机端现场编译 C/NDK 原生插件或 Java DEX，请准备手机端工具链：
   - **C/NDK 工具链**：放至 `/opt/phonehw/toolchain/`（由 `plugins/toolchain/build.sh` 在 WSL 中构建，含 Clang 18、LLD 与 NDK 27 API 31 头文件/库，详见 [plugins/README.md](../plugins/README.md)）。
   - **Java DEX 工具链**：放至 `/opt/phonehw/java/`（含 ARM64 JDK、`d8.jar`、`android.jar` 与 `build/phonehw-api.jar`，详见 [dsh-go/DEX.md](../dsh-go/DEX.md)）。
3. 在手机 Ubuntu 中验证环境并一次性注册统一入口 **「我的应用」**：

```sh
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"

# 检查各项环境
sh "$S" list
sh "$S" doctor dev
sh "$S" doctor web
sh "$S" doctor native
sh "$S" doctor dex
sh "$S" doctor session

# 检查并按需注册「我的应用」
sh "$S" hub-install
sh "$S" hub-status
```

`registered` 表示磁盘上的注册和链接目标已核对。请从 DSH Pod 的对话「＋」实际打开「我的应用」，检查新旧会话和桌面列表是否一致。入口未更新时，重新加载插件或重启引擎，再核对。具体的技能包解压、旧独立插件迁移和资源盘点步骤见[应用包与回滚](../dsh-go/PACKAGES.md)。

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
