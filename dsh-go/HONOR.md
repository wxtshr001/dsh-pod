# DSH Go 华凌遥控器真机记录

2026-12-12，荣耀 WKL-AN80，Android 17。使用 io.github.ccch1mneyyy.dsh_app.test。测试 APK 复用了手机正式版 1.8.2 的预编译 Flutter 和 DSH 组件，本地编译 PhoneHW、链接清单并以调试签名并排安装。正式版未卸载。调试包仅供可信本地开发，允许同 UID Ubuntu 中的插件运行原生代码。

## 本机入口

在本机聊天页点「＋」再点「空调遥控」。从 [Runtime 4](RUNTIME4.md) 开始，Ubuntu 的 /opt/phonehw/ac-remote 保留开发工程。index.mjs 按 ID 打开已激活的只读版本。页面沿用手机上已有的 COOLIX 实现，点按需要发送的控制键后，Android 的独立进程加载 backend.so，编码结果交给 ConsumerIrManager。界面显示的是指令设定值，不读取空调状态。

## 手机上重新编译

~~~sh
cd /opt/phonehw/ac-remote
S="$HOME/.dsh/skills/phonehw-native/scripts/plugin.sh"
sh "$S" status
sh build.sh
sh "$S" check
# 修改工程并提升 package.json 的版本后发布
sh "$S" publish
~~~

发布成功后从加号菜单打开，新页面会加载新版本。编译依赖同一 Ubuntu 中已放好的 /opt/phonehw/toolchain 和上一级的 phonehw_plugin.h。原生协议与页面可独立更新。修改 DSH 注册入口 index.mjs 后可能需要重启引擎。

## 早期内联版真机证据

三次均从加号菜单打开并点升温，26 → 27 °C，制冷，自动风速。三个版本共用 DSH Go PID 6265 和 DSH 引擎 PID 6552。每次硬件接口都返回 38000 Hz、291520 微秒。未测量红外波形，未确认具体华凌空调响应。

|版本|插件进程 PID|手机端编译的 SHA-256|
|---|---:|---|
|1|7868|1e9c1c0c49ed93ac8b8bb588f3b230dd80dd68d65c7ff61b6e645e3610550043|
|2|8671|450226eabc8b52cc3b9adbc70d2d81b5291ce48178acd61af541fe72f730daee|
|3|11638|30ee969cea04c25a979334b2391c5932e76a885cf73c0a9778c379d63f3b30e7|

v3 保留了温度字节的 bit 6。参考 [Midea 源码](https://github.com/crankyoldgit/IRremoteESP8266/blob/master/src/ir_Midea.cpp) 与 [字段定义](https://github.com/crankyoldgit/IRremoteESP8266/blob/master/src/ir_Midea.h)。本地原生测试 6 项通过。DSH Go 上游路由测试在手机 Ubuntu 中通过，另用实际聊天页做了上述验证。

[入口截图](../build/plus-final.png) · [v3 发射截图](../build/ac-sent-v3.png)
