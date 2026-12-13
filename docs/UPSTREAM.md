# 上游来源与衍生说明

## 上游项目

- 项目：[DSH Go](https://github.com/ccch1mneyyy/dsh-Go)
- 作者与贡献者：以仓库中的版权声明和贡献记录为准
- 本次准备所依据的上游提交：`c38c48e12ca8f44ff39259394892c1704d144048`
- 上游代码许可证：GNU Affero General Public License v3.0（AGPL-3.0）

本项目在上游基础上集成和开发 PhoneHW、Android 托管应用管理与相关工具。上游名称仅用于来源和兼容性说明。本项目与 DSH Go 原作者、DeepSeek 及其他上游服务提供方无官方隶属关系。

## 产品名称与应用标识

本项目的独立产品名称为 **DSH Pod**，Android 发行配置使用 `io.github.dshpod.app`，调试配置使用 `io.github.dshpod.app.debug`。本项目与 DSH Go 原作者、DeepSeek 及其他上游服务提供方无官方隶属关系。

DSH Pod 的品牌权属和商标可用性尚待核实，不能据此声称拥有品牌权利。公开发行前应完成名称和商标核查，并统一检查 Android 应用标签、启动器名称、关于页面、文档、包名、应用签名、文件名、网站或下载页及截图。源码中的协议、SDK 和上游出处可以根据兼容性需要继续引用 DSH Go。

## 许可证和素材范围

衍生代码应遵守 AGPL-3.0 的对应源码、版权声明、修改说明和再发布要求。构建或再发布 APK 时，应同时提供与该 APK 相对应的可构建源码和构建脚本，不能只提供本地改动补丁或不匹配的主分支源码。上游 `sdk/`、`examples/` 与第三方组件保留各自许可证和通知。

DSH Go 名称、标识、Deepy、鲸娘以及上游清单列出的其他美术素材不随 AGPL 授权。衍生版需替换源码、生成文件、APK 资源、桌宠包、网站图片和文档截图中的受限素材。项目自有素材和允许再分发的其他素材应在[品牌与素材清单](../ASSETS.md)中逐项说明权利和使用条件，并在[第三方声明](../THIRD_PARTY_NOTICES.md)中列出依赖许可证。

上游仓库要求衍生项目换用自己的名称与素材，并请求在再发布前与作者沟通、保留来源与署名。本说明保留上游链接和提交引用。提前沟通及具体署名位置是作者的协作请求。代码许可、品牌和素材的使用条件分别见下方原文。

## 可复现源码

当前准备脚本以可信的上游 Git checkout 为输入：

```sh
python3 dsh-go/prepare_source.py <上游 git 目录>
```

该脚本在 `build/dsh-pod/` 下整理上游源码副本与 PhoneHW 集成副本，生成源码归档及校验值。这里列出的只是工作区准备步骤。每个正式 APK 发布前仍须核对准备脚本实际输出、目标上游提交、纳入的自有修改、素材替换结果和归档 SHA-256，并确认该源码能构建对应 APK。[开发仓库](https://github.com/wxtshr001/dsh-pod)已公开，目前没有正式 APK。

## 参考

- [上游 README](https://github.com/ccch1mneyyy/dsh-Go/blob/main/README.md)
- [上游品牌和素材清单](https://github.com/ccch1mneyyy/dsh-Go/blob/main/ASSETS.md)
- [上游许可证](https://github.com/ccch1mneyyy/dsh-Go/blob/main/LICENSE)
