> **仅供旧版兼容调试**。此路径沿用上游测试包身份或原始资源，禁止作为 DSH Pod 发行包。独立版请按[源码构建说明](../../docs/RELEASE.md)操作。

# DSH Go 1.8.2 · Windows 本地测试包

保全原有单 DEX、arm64 侧载流程。原版 APK 放在 `build/dsh-original.apk`，本机输入 SHA-256 为 `62042f12feafbc76cb59826fa0fa6926236a08861f68e6e463211c61bb3e28f9`。只适用于该版本的资源表与清单。原包、密钥、令牌和生成物均不入库。

需 PowerShell 7.4+、Python 3.11、JDK 17+、Android SDK 36、Build Tools 36.0.0、cmdline-tools/latest 和 NDK 27.2.12479018。设好 JAVA_HOME、ANDROID_HOME，仓库根目录运行以下命令。签名时按提示输入本机调试密钥库密码。

~~~powershell
./gradlew.bat --offline :bridge:assembleRelease
& "$HOME/miniforge3/envs/slidelingua/python.exe" plugins/java/api.py bridge/build/outputs/aar/bridge-release.aar build/phonehw-api.jar
./dsh-go/packaging/pack.ps1
~~~

可用 `-Aar` 指定已构建的自包含 Bridge AAR，`-Python`、`-Keystore` 指定解释器和本地调试密钥库。脚本从原包和 SDK 导出 stock.xml、appres.txt、sysres.txt。link.py 保留 targetSdk 28，最低 API 31，增加测试包组件、红外和蓝牙权限，保留上游已有权限。只从 bridge 清单提取 PhoneApps。pack.py 将 AAR 的 classes.jar 经 D8 转出的单 DEX 作为 classes2.dex，与 host、runner 两个 SO 一起加入原包。输出 `build/dsh-side/DSH-Go-PhoneHW.apk`，不覆盖旧基线。

此流程未合并外部 AAR 的依赖、资源或模型。并行相机检测和 QNN 修改需另行处理，勿把依赖 ORT 的普通 AAR 当成自包含版本。Skill 和手机 Ubuntu 的 `/opt/phonehw/java/phonehw-api.jar` 仍单独部署。已有 JDK 时只需替换 API JAR，保留单次和会话两个接口。side.py 只保留原测试包的 tools、push 和 guest 部署辅助命令，依赖已有 Ubuntu、adb 及本地工具归档，打包不会调用它。
