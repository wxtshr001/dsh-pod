> **仅供旧版兼容调试**。此路径沿用上游测试包身份或原始资源，禁止作为 DSH Pod 发行包。独立版请按[源码构建说明](../docs/RELEASE.md)操作。

# DSH Go 同 UID 集成

只在 arm64 的 `--side` 测试包中加入 PhoneHW。这个变体的包名是
`io.github.ccch1mneyyy.dsh_app.test`，最低 Android 12，保留 DSH Go 的 targetSdk 28。
DSH Go 与「手机传感器桥接」各有一个桌面入口，两者属于同一个 APK。桥接服务校验对端
UID 和本次令牌。单独安装桥接 APK 无法让已发布的 DSH Go 获得该 UID。

个人应用开发可查看[自动选择实现的 Skill](skills/phonehw-native/SKILL.md)、[动态 Java](DEX.md)、[应用包与回滚](PACKAGES.md)、[前台会话和频谱仪](SESSIONS.md)及[Runtime 4 组合模块与诊断](RUNTIME4.md)。

## 构建

先按桥接项目根目录的说明生成 `build/phonehw-release.aar` 和
`build/phonehw-ubuntu-0.3.tar.gz`。下面从桥接项目根目录执行，使用上游支持的
Linux x86_64 环境和完整的 [DSH Go 源码](https://github.com/ccch1mneyyy/dsh-Go/tree/5f8d072ea3cc605270a377f5a484d5458d995bd1)。
上游固定了 Flutter 3.47.7、JDK 17 和 Android SDK/NDK，首次构建还需下载 Ubuntu 运行时依赖。

```bash
git clone https://github.com/ccch1mneyyy/dsh-Go.git ../dsh-go-phonehw
git -C ../dsh-go-phonehw checkout --detach 5f8d072ea3cc605270a377f5a484d5458d995bd1
python3 dsh-go/apply.py ../dsh-go-phonehw --check
python3 dsh-go/apply.py ../dsh-go-phonehw
cd ../dsh-go-phonehw
# 缺少上游工具链时，可按上游 README 使用 bash tooling/setup-toolchain.sh
source tooling/env.sh
bash runtime/build-runtime.sh arm64-v8a
bash tooling/build-apk.sh --side --debug -f arm64
```

`--check` 只检查提交和补丁。再次执行安装脚本会更新
`app/android/app/phonehw/` 中的两个本地产物。输出 APK 在
`app/build/app/outputs/flutter-apk/app-arm64-debug.apk`。
保留正式包和现有数据，测试包使用自己的 Ubuntu 环境。可选的
`dsh-gpu-experiment/dsh-go/tawcroot-kgsl-side-build.patch` 可另行叠加，
只在需要让 tawcroot 看到 KGSL 的测试构建中设置 `DSH_EXPERIMENTAL_KGSL=1`。

## 使用

正常启动测试版引擎后，`RuntimeController` 将 SDK 原子写入 Ubuntu 根目录，
每次正常启动都会刷新这个文件。安全模式跳过写入。桥接权限与服务开关由用户控制。
在该测试包的 Ubuntu 终端运行以下命令安装客户端。

```bash
work=$(mktemp -d)
tar -xzf /phonehw-ubuntu-0.3.tar.gz -C "$work"
sh "$work/install.sh" --user
export PATH="$HOME/.local/bin:$PATH"
```

在同一测试包的「手机传感器桥接」入口授予需要的权限并启动服务。
回到 Ubuntu 运行 `phonehw configure`，按提示粘贴本次令牌，再运行
`phonehw capabilities`。服务重启后需重新配置令牌。关闭通知栏中的服务可停止访问。
