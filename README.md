# DSH Pod

在对话里描述想做的工具，让 AI 在手机上构建它。做好后，从「我的应用」打开，或把常用工具钉到 Android 桌面。

DSH Pod 是基于 [ccch1mneyyy 的 DSH Go](https://github.com/ccch1mneyyy/dsh-Go) 和 PhoneHW 开发的独立社区衍生版，与上游作者及 DeepSeek 官方无隶属关系。

> **开发预览 · Android 12 及以上 · arm64**
> 暂无正式 APK，荣耀真机验收尚未完成。当前调试版应用 ID 为 `io.github.dshpod.app.debug`，发行配置为 `io.github.dshpod.app`。品牌及包名权属仍待核验。

## 从这里开始

| 你的情况 | 下一步 |
| --- | --- |
| 已经装好并配置了 DSH Pod | 打开对话，试试下面的示例。更多用法见[用户指南](docs/user-guide.md) |
| 桌面有「我的应用」，对话「＋」里没有 | 先核对技能和面板注册，见[部署指南第 4 节](docs/build-and-deploy.md#4-手机侧-ubuntu-环境初始化) |
| 想从源码构建 | 从[候选源码构建指南](docs/RELEASE.md)开始。根目录的独立桥接调试包只用于开发 |
| 想了解实现方式 | 阅读[架构说明](docs/architecture.md)和 [PhoneHW 接口说明](docs/phonehw-bridge.md) |

**安装 APK 后还要配置模型和手机端开发环境。** 对话面板需要注册，现场编译 Java 或原生模块还需要相应工具链。

## 试做一个离线工具

> 做一个离线计数器，提供加一、撤销和清零。清零前让我确认，关掉再打开时保留上次的数字。不要申请联网、相机或麦克风权限。

完成后，从对话「＋」→「我的应用」打开计数器，加几次，再从桌面「我的应用」重新打开，检查数字是否保留。想继续修改时，告诉 AI 工具名和改动要求。

## 能做什么

- 在手机端创建并运行离线页面、Java DEX 和本机原生模块。
- 从对话中的「我的应用」面板和 Android 桌面统一访问托管工具。
- 根据授权访问摄像头、麦克风、传感器、蓝牙、定位和其他设备功能。
- 对工具做版本管理、试启动、回滚、归档和卸载。
- 让 AI 使用应用公开的上下文或动作。是否发送上下文由用户在对话和模型配置中决定。

具体能力受 Android 版本、硬件、系统权限、已部署的运行时组件及 PhoneHW 工具链影响。请先阅读[隐私说明](PRIVACY.md)、[安全说明](SECURITY.md)和[用户指南](docs/user-guide.md)。

## 源码与许可

项目主体按 GNU AGPL v3 提供。上游 DSH Go 的代码、SDK、示例及第三方组件各自遵循其许可，项目品牌和素材另行声明。发行时应同时提供与 APK 对应的可构建源码。

- [许可证](LICENSE) · [版权与署名](NOTICE.md)
- [素材与品牌清单](ASSETS.md)
- [第三方声明](THIRD_PARTY_NOTICES.md)
- [上游来源与衍生说明](docs/UPSTREAM.md)
- [部署与回归检查](docs/build-and-deploy.md)
- [变更记录](CHANGELOG.md)

请仅运行自己信任并审查过的代码。PhoneHW 进程和来宾程序可能共享 Android 应用身份，独立进程只能降低崩溃影响，不能隔离恶意代码。漏洞报告方式及其当前状态见 [SECURITY.md](SECURITY.md)。
