# PhoneHW 离线回归

从仓库根目录运行。需要 JDK 17 以上、Node.js、GCC 和本地 org.json JAR。下面的 PowerShell 命令假定 JAVA_HOME、JSON_JAR 已设置。DSH_KIT_DIR 可选，指向上游 dsh-go-plugin 的 kit 目录。

相机会话锁的纯 JVM 状态回归可单独运行（不覆盖 Android 相机服务时序或真机）：

~~~powershell
New-Item -ItemType Directory -Force build/hub-tests | Out-Null
& "$env:JAVA_HOME/bin/javac.exe" -encoding UTF-8 -d build/hub-tests tests/jvm/CameraSessionGateTest.java app/src/main/java/io/github/localsensorbridge/CameraSessionGate.java
& "$env:JAVA_HOME/bin/java.exe" -cp build/hub-tests io.github.localsensorbridge.CameraSessionGateTest
& "$env:JAVA_HOME/bin/javac.exe" -encoding UTF-8 -d build/hub-tests tests/jvm/WebMediaPolicyTest.java app/src/main/java/io/github/localsensorbridge/WebMediaPolicy.java
& "$env:JAVA_HOME/bin/java.exe" -ea -cp build/hub-tests io.github.localsensorbridge.WebMediaPolicyTest
& "$env:JAVA_HOME/bin/javac.exe" -encoding UTF-8 -d build/hub-tests tests/jvm/PagePermissionsTest.java app/src/main/java/io/github/localsensorbridge/PagePermissions.java
& "$env:JAVA_HOME/bin/java.exe" -ea -cp build/hub-tests io.github.localsensorbridge.PagePermissionsTest
& "$env:JAVA_HOME/bin/javac.exe" -encoding UTF-8 -d build/hub-tests tests/jvm/PageGestureTest.java app/src/main/java/io/github/localsensorbridge/PageGesture.java
& "$env:JAVA_HOME/bin/java.exe" -ea -cp build/hub-tests io.github.localsensorbridge.PageGestureTest
~~~

以下测试校验相机探测与其他错误码的隔离，以及 Vulkan 特性列表缺失时的返回值。需要 Android SDK 36，运行时把 org.json 放在 Android 桩库前面。

~~~powershell
$platform = "$env:ANDROID_HOME/platforms/android-36/android.jar"
$sources = (Get-ChildItem app/src/main/java/io/github/localsensorbridge/*.java).FullName
& "$env:JAVA_HOME/bin/javac.exe" --release 17 -encoding UTF-8 -cp $platform -d build/hub-tests $sources tests/java/io/github/localsensorbridge/CapabilityFallbackTest.java
& "$env:JAVA_HOME/bin/java.exe" -ea -cp "build/hub-tests;$env:JSON_JAR;$platform" io.github.localsensorbridge.CapabilityFallbackTest
~~~

~~~powershell
$classes = 'build/hub-tests'
New-Item -ItemType Directory -Force $classes | Out-Null
$java = 'app/src/main/java/io/github/localsensorbridge'
& "$env:JAVA_HOME/bin/javac.exe" -encoding UTF-8 -cp $env:JSON_JAR -d $classes tests/jvm/android/Manifest.java tests/jvm/android/content/pm/PackageManager.java tests/jvm/android/content/Context.java tests/jvm/AppStoreTest.java tests/jvm/IrActionTest.java tests/jvm/AppShortcutTest.java tests/jvm/ToolDraftTest.java tests/jvm/LibraryProgressTest.java tests/jvm/MultiActionTest.java tests/jvm/PageFilesTest.java tests/jvm/ResourceRangeTest.java tests/jvm/PageSystemArgsTest.java "$java/ResourceRange.java" "$java/PageSystemArgs.java" "$java/PageFiles.java" "$java/AppStore.java" "$java/AgentContract.java" "$java/AppShortcut.java" "$java/ToolDraft.java"
$env:PHONEHW_TEST_CP = "$classes;$env:JSON_JAR"
foreach ($test in 'AppStoreTest','AppShortcutTest','ToolDraftTest','LibraryProgressTest','MultiActionTest','PageFilesTest','ResourceRangeTest','PageSystemArgsTest') {
    & "$env:JAVA_HOME/bin/java.exe" -ea -cp $env:PHONEHW_TEST_CP "io.github.localsensorbridge.$test"
}
gcc -std=c11 -Wall -Wextra -Werror -DMIDEA_STANDALONE -I ubuntu/native dsh-go/ac-remote/backend.c -o "$classes/encoder.exe"
$env:PHONEHW_ENCODER = (Resolve-Path "$classes/encoder.exe").Path
node --test "dsh-go/test/*.test.mjs" dsh-go/ac-remote/midea-native.test.cjs
~~~

ir-action.test.mjs 通过标准输入输出连接临时 JVM，使用仓库内的真实遥控器清单、Agent、AppStore 和桌面编译的 C 编码器。测试将 Android 发射器替换为计数器。缺少 PHONEHW_TEST_CP 或 PHONEHW_ENCODER 时该用例会跳过。该测试不覆盖 Android 子进程启动、真实发射、桌面或 WebView 生命周期。
