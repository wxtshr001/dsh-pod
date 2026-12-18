"""Apply the Android fork identity to a freshly exported, patched source tree."""
from pathlib import Path
import re

NAME = "DSH Pod"
APP_ID = "io.github.dshpod.app"
VERSION = "1.0.0+1"
UPSTREAM = "1.9.0+1"
NS = "io.github.ccch1mneyyy.dsh_app"

# The upstream uses a debug signing fallback and a preview track called DSH Run.
# Neither the track nor the signing identity belongs to this fork.
KEYS = '''check(listOf("DSH_SIDE_BUILD", "DSH_RUN_BUILD").none {
    providers.environmentVariable(it).orNull == "1"
}) { "Build this fork directly with flutter build apk --flavor arm64" }

val keyProps = Properties()
val keyPath = providers.environmentVariable("DSH_POD_KEY_PROPERTIES").orNull
keyPath?.takeIf { it.isNotBlank() }?.let { propertiesPath ->
    val sourceRoot = rootProject.file("../..").canonicalFile.toPath()
    fun outsideSource(path: String): File {
        val input = File(path)
        require(input.isAbsolute && input.isFile && !input.canonicalFile.toPath().startsWith(sourceRoot)) {
            "Signing files must be absolute paths outside the source tree"
        }
        return input.canonicalFile
    }
    outsideSource(propertiesPath).inputStream().use { keyProps.load(it) }
    require(listOf("storeFile", "keyAlias").all { !keyProps.getProperty(it).isNullOrBlank() } &&
        listOf("storePassword", "keyPassword").all { !keyProps.getProperty(it).isNullOrEmpty() }) {
        "Incomplete signing properties"
    }
    val store = outsideSource(keyProps.getProperty("storeFile"))
    require(!store.name.equals("debug.keystore", true) &&
        !keyProps.getProperty("keyAlias").equals("androiddebugkey", true)) { "Debug signing is forbidden" }
    keyProps.setProperty("storeFile", store.path)
}

// Missing credentials cannot fall back to the Flutter debug signing configuration.
tasks.matching { it.name == "preArm64ReleaseBuild" }.configureEach {
    doFirst { check(!keyPath.isNullOrBlank()) { "Set DSH_POD_KEY_PROPERTIES to sign a release" } }
}

'''

SIGNING = '''    signingConfigs {
        create("release") {
            storeFile = keyProps.getProperty("storeFile")?.let { file(it) }
            storePassword = keyProps.getProperty("storePassword")
            keyAlias = keyProps.getProperty("keyAlias")
            keyPassword = keyProps.getProperty("keyPassword")
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            manifestPlaceholders["appLabel"] = "@NAME@ Debug"
        }
        release {
            isDebuggable = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles("proguard-rules.pro")
        }
    }
}

// This Android distribution includes PhoneHW only on arm64.
androidComponents.beforeVariants { variant ->
    if (variant.buildType == "profile" || variant.productFlavors.any { it.second == "x64" }) {
        variant.enable = false
    }
}

'''


def once(text, old, new):
    if text.count(old) != 1:
        raise ValueError(f"unexpected pinned source near {old[:65]!r}")
    return text.replace(old, new)


def section(text, start, end, value):
    left = text.index(start)
    right = text.index(end, left)
    return text[:left] + value + text[right:]


def gradle(text):
    text = section(text, "import java.time.", "import java.util.Properties", "")
    text = section(text, "val keyProps =", "// Per-ABI runtime", KEYS)
    text = section(text, "// versionCode is", "android {", "")
    text = section(text, f'        applicationId = "{NS}"', "        // java.nio.file",
                   f'        applicationId = "{APP_ID}"\n        manifestPlaceholders["appLabel"] = "{NAME}"\n')
    text = once(text, "versionCode = flutter.versionCode.takeIf { it > 1 } ?: buildMinuteVersionCode()",
                "versionCode = flutter.versionCode")
    text = once(text, 'buildConfigField("boolean", "PHONEHW", sideBuild.toString())',
                'buildConfigField("boolean", "PHONEHW", "true")')
    for part in ('minSdk = 31', 'assets.srcDir("phonehw/assets")', 'manifest.srcFile("phonehw/AndroidManifest.xml")',
                 'add("arm64Implementation", files("phonehw/phonehw-release.aar"))'):
        text = once(text, "if (sideBuild) " + part, part)
    text = section(text, "    signingConfigs {", "kotlin {", SIGNING.replace("@NAME@", NAME))
    return section(text, "if (variantSuffix.isNotEmpty())", "// Test classes", "")


def user_copy(text):
    # Keep upstream authorship, historical credits, and the name of the plugin protocol.
    keep = ("原作者", "原创作者", "original author", "copyright", "ccch1mneyyy", "DSH Go 市场",
            "DSH Go Market", "DSH Go 原生协议", "DSH Go native protocol", "DSH Go {version}",
            "适配 DSH Go", "made for DSH Go", "需要 DSH Go\"", "需要 DSH Go'", "Requires DSH Go",
            "DSH Go $version", "DSH Go 满月", "DSH Go is one month", "DSH Go shipped", "DSH Go 发了",
            "DSH Go 官方服务", "official DSH Go service", "基于 DSH Go", "based on DSH Go",
            "DSH Go 上游", "upstream DSH Go", "DSH Go 的衍生", "fork of DSH Go")
    def rewrite(line):
        if "DSH Go" not in line or line.lstrip().startswith(("//", "* ", "<!--")):
            return line
        lower = line.lower()
        return line if any(k.lower() in lower for k in keep) else line.replace("DSH Go", NAME)

    return "".join(map(rewrite, text.splitlines(keepends=True)))


def guide_copy(filename, text):
    # The fork has no upstream update, star, or island entry on its About page.
    if filename.endswith("zh-10-settings.md"):
        text = text.replace("## 顶部卡片与鲸屿入口", "## 顶部卡片")
        text = section(text, "卡片下方的**鲸屿", "## AI", "")
        return section(text, "- **关于 DSH Go**", "## 权限",
                       f"- [关于 {NAME}](dshgo://open/about) 可查看版本、源码说明和开源许可。本构建不接收上游应用更新。\n\n")
    if filename.endswith("en-10-settings.md"):
        text = text.replace("## Top card and Whale Island", "## Top card")
        text = section(text, "Below the top card, **Whale Island", "## AI", "")
        return section(text, "- **About DSH Go**", "## Permissions",
                       f"- [About {NAME}](dshgo://open/about) shows version, source and licenses. "
                       "This build does not receive upstream app updates.\n\n")
    if filename.endswith("19-companion.md"):
        return text.split("## 鲸屿 · 3D 盒庭")[0].split("## Whale Island · 3D Cabin")[0].rstrip() + "\n"
    return text


def stage_identity(root):
    root = Path(root)
    if (root / ".git").exists():
        raise ValueError("refusing to modify a live checkout")
    app = root / "app"
    android = app / "android/app"
    lib = app / "lib"
    build = android / "build.gradle.kts"
    transformed = gradle(build.read_text("utf-8"))
    main = android / "src/main"
    manifest = (main / "AndroidManifest.xml").read_text("utf-8")
    if ('android:label="${appLabel}"' not in manifest or
            re.search(r'android:authorities="(?!\$\{applicationId\}\.)', manifest)):
        raise ValueError("check application label and provider authorities")
    # Pod's WebView microphone needs audio routing, and targetSdk-28 BLE needs
    # legacy Bluetooth permissions. The upstream app removes both for its
    # data-only Remote, so restore them only in the exported Pod manifest and
    # fail if those upstream declarations change.
    manifest = once(manifest,
                    '<uses-permission android:name="android.permission.BLUETOOTH" tools:node="remove" />',
                    '<uses-permission android:name="android.permission.BLUETOOTH" />\n'
                    '    <uses-permission android:name="android.permission.BLUETOOTH_ADMIN" />')
    manifest = once(manifest,
                    '<uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS" tools:node="remove" />',
                    '<uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS" />')
    manifest = once(manifest,
                    "<!-- flutter_webrtc's AudioSwitch asks for these; DSH Remote is data only and must not\n"
                    "         manage system audio routing. Its native audio module uses media attributes (webrtc_peer.dart). -->",
                    "<!-- DSH Remote is data only; Pod WebView mic and targetSdk-28 BLE need these. -->")
    (main / "AndroidManifest.xml").write_text(manifest, "utf-8", newline="\n")
    shortcut = Path("res/xml/shortcuts.xml")
    xml = (main / shortcut).read_text("utf-8")
    target = f'android:targetPackage="{NS}"'
    if xml.count(target) != 2:
        raise ValueError("review the upstream static shortcut targets")
    # Kotlin namespace, entry classes, IPC actions and Flutter channels remain unchanged.
    for variant, suffix in (("main", ""), ("debug", ".debug")):
        path = android / "src" / variant / shortcut
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(xml.replace(target, f'android:targetPackage="{APP_ID}{suffix}"'), "utf-8", newline="\n")
    build.write_text(transformed, "utf-8", newline="\n")
    pub = app / "pubspec.yaml"
    spec = section(pub.read_text("utf-8"), "# dsh-go: only the version name", f"version: {UPSTREAM}",
                   "# Keep this release version in sync with AppInfo.version.\n")
    pub.write_text(once(spec, f"version: {UPSTREAM}", f"version: {VERSION}"), "utf-8", newline="\n")
    info = lib / "state/app_info.dart"
    meta = once(info.read_text("utf-8"), f"defaultValue: '{UPSTREAM}');",
                f"defaultValue: '{VERSION}');\n  static const protocolVersion = '{UPSTREAM}';")
    meta = once(meta, "static const name = 'DSH Go';", f"static const name = '{NAME}';")
    meta = once(meta, "static const wordmark = 'DSH';", "static const wordmark = name;")
    info.write_text(meta, "utf-8", newline="\n")

    # minApp compares upstream DSH protocol versions. Keep compatibility tied to the underlying DSH Go version.
    for rel in ("plugins/native/native_state.dart", "state/plugins/plugin_market.dart",
                "state/workshop_dependencies.dart", "state/hosts_state.dart", "state/bots_state.dart",
                "ui/share/share_panel.dart"):
        path = lib / rel
        path.write_text(once(path.read_text("utf-8"), "AppInfo.version", "AppInfo.protocolVersion"),
                        "utf-8", newline="\n")

    excluded = {info, lib / "state/pod_info.dart", lib / "ui/settings/about_page.dart",
                lib / "ui/onboarding/official_channels_page.dart", lib / "tavern/tavern_preview.dart"}
    source = root.resolve()
    for folder in (lib, main, app / "assets/skills"):
        for path in folder.rglob("*"):
            if path in excluded or path.suffix not in {".kt", ".xml", ".dart", ".arb", ".md"}:
                continue
            if path.is_symlink():
                raise ValueError(f"unexpected link in source: {path}")
            original = path.read_text("utf-8")
            updated = guide_copy(path.name, original) if path.parent.name == "dsh-go-guide" else original
            if "DSH Go" in updated:
                updated = user_copy(updated)
            if path == lib / "dev/runtime_probe_main.dart":
                updated = updated.replace(f"/data/user/0/{NS}/", f"/data/user/0/{APP_ID}.debug/")
            if updated != original:
                if not path.resolve().is_relative_to(source):
                    raise ValueError(f"unexpected directory link: {path}")
                path.write_text(updated, "utf-8", newline="\n")
