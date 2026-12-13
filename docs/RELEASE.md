# DSH Pod 本地候选构建与发行检查

**开发源码已公开，尚未发行正式 APK。** DSH Pod 是独立衍生版。发行 APK 前需确认名称权利、应用 ID 所有权和维护渠道。本流程不上传、不推送、不创建 Release，也不联系上游。

## 准备源码

已有解压后的候选源码时，直接从下一节开始。在开发仓库根目录用 Git 和 Python 3.11+ 运行以下命令。导出读取上游的固定 Git 对象，无需切换分支。导出目录必须不存在，后续迭代用 `--out build/dsh-pod-2`。

```bash
git clone https://github.com/ccch1mneyyy/dsh-Go.git ../dsh-upstream
python3 -B dsh-go/prepare_source.py ../dsh-upstream
cd build/dsh-pod
sha256sum -c SHA256SUMS
```

`DSH-Pod-local-source.zip` 包含已应用修改的 Android/Flutter 与运行时源码 `upstream/`、本项目 `phonehw/` 和说明文件。基于 c38c48e12ca8f44ff39259394892c1704d144048，从干净树剔除上游站点、受限素材、截图、其他平台和无关测试资源。独立源码使用当前工作区内容，包括允许目录下未提交但未被 Git 忽略的文件。发行 APK 前从已审核的干净提交重新导出，并逐项复核归档。不要上传工作目录、旧 APK、签名文件或上游原始素材历史。

## 构建 Android arm64

Linux x86_64，建议 Ubuntu 22.04 或 24.04。需要 Git、Bash、Python 3.11+、Node、npm、tar、unzip、curl、GNU make、gcc-aarch64-linux-gnu、libc6-dev-arm64-cross。上游工具链固定 Flutter 3.47.7、JDK 17，主应用需要 NDK 28.2.13676358，PhoneHW 另需 SDK 36 与 NDK 27.2.12479018。构建会联网下载 Flutter、Gradle、Maven、Pub 和运行时依赖。先检查上游脚本和 SDK 许可，按需在独立 Linux 构建环境准备。

```bash
# 在解压根目录执行。已有相同工具链时可跳过 setup，按实际环境设置 PATH、JAVA_HOME 和 ANDROID_HOME。
cd upstream
bash tooling/setup-toolchain.sh
source tooling/env.sh
sdkmanager 'platforms;android-36' 'build-tools;36.0.0' 'ndk;27.2.12479018' 'ndk;28.2.13676358'
cd ../phonehw
bash dsh-go/build-local.sh debug
```

脚本从当前快照编译 Bridge AAR 与 ARM64 Ubuntu SDK，打包 Skill，生成并校验 arm64 运行时，通过 Flutter 的 arm64 flavor 构建。正式配置另构建 tawcroot。调试包为 `io.github.dshpod.app.debug`，正式配置为 `io.github.dshpod.app`。产品版本暂为 1.0.0+1，协议兼容版本单独保留。APK 在 `upstream/app/build/app/outputs/flutter-apk/`。手机端技能、Hub 和现场编译工具链的初始化见[部署说明第 4 节](build-and-deploy.md#4-手机侧-ubuntu-环境初始化)，基础安装与面板注册在正常启动时自动尝试。调试构建默认内置 Java/C 编译工具链，正式构建仍为基础包。依赖及精简选项见[完整调试包](build-and-deploy.md#42-选择开发能力)。

不要用上游 `--run`、`--side` 或默认的上游发行脚本。它们使用其他产品的配置，可能引入私有伴侣包、更新通道或推广。不要用 `dsh-go/packaging/pack.ps1` 生成独立版。

## 签名与核验

- 本机验收使用 debug。签名密钥由维护者在源码目录外保管、加密备份，禁止写进仓库、构建日志、聊天或源码包。
- 仅在准备签名候选时，把环境变量 `DSH_POD_KEY_PROPERTIES` 设为源码树外的 Java properties 绝对路径。四个字段为 `storeFile`（外部绝对路径）、`keyAlias`、`storePassword`、`keyPassword`。禁止使用调试密钥。将 `DSH_POD_SOURCE_URL` 设为对应版本源码的真实 HTTPS 地址。执行 `bash dsh-go/build-local.sh release` 只生成本地文件。
- 在解压根目录执行 `python3 phonehw/dsh-go/audit_candidate.py .` 核查源码。传入 `--apk 文件路径 --cert-sha256 预先记录的证书指纹` 可额外检查签名候选，需将 Android Build Tools 的 apksigner 和 aapt 放入 PATH。加 `--public` 执行公开前检查，会拒绝上游同名版本及缺少签名候选的情况。工具不上传任何文件。
- 记录 APK 的签名证书 SHA-256、版本名、单调递增的版本号、目标架构和文件摘要。每次升级检验同签名覆盖安装和用户数据保留。勿将 APK 文件摘要与证书指纹混用。

## 公开前人工核验

- [ ] 确认发布者身份、包名归属及反馈和安全联系渠道。验证「关于」页的署名、许可页、对应版本源码链接和第三方服务说明。
- [ ] 检查源码包、最终 APK、所有图标变体、开屏、通知、快捷方式、离线场景和宣传截图，不得出现原版受限素材。
- [ ] 复核 [第三方声明](../THIRD_PARTY_NOTICES.md)、运行时实际依赖版本与再分发条件。为随包分发的 GPL 等组件补齐所需源码与构建材料。第三方链接和当前导出包本身不自动满足所有义务。默认不包含可选 QNN。
- [ ] 从候选源码 ZIP 全新构建并运行静态检查、Node/JVM 回归和 Android Lint。实机验证并排安装、权限拒绝、深浅主题、旋转、冷启动、离线与更新流量、无上游升级提示。
- [ ] 在独立测试数据上检查 Hub 注册、普通卸载后退出确认页、双击、过期确认、旧宿主、损坏应用、运行中拒绝、清数据崩溃恢复、保留数据重装、桌面快捷方式与旧插件入口。不得删用户工程或对既有安装执行清数据。
- [ ] 所有验收通过且另获发布指示后，同一版本集中提供签名 APK、同版对应源码、依赖许可材料、SHA256SUMS 和版本说明。保留原作者 ccch1mneyyy 与上游链接、修改日期、已知限制及升级说明。
