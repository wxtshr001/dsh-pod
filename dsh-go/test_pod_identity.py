"""Verify the release transform without invoking Gradle or touching a device."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile

from prepare_source import BASE
from pod_identity import APP_ID, NAME, VERSION, guide_copy, stage_identity, user_copy


class IdentityTest(unittest.TestCase):
    def test_copy_preserves_credit_and_protocol(self):
        self.assertEqual(user_copy("关于 DSH Go"), "关于 " + NAME)
        for credit in ("DSH Go 原作者", "Original author of DSH Go", "DSH Go Market",
                       "DSH Go 原生协议", "Needs DSH Go {version} or later"):
            self.assertEqual(user_copy(credit), credit)

    def test_refuse_live_checkout(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / ".git").touch()
            with self.assertRaisesRegex(ValueError, "checkout"):
                stage_identity(root)

    def test_fork_guide_removes_upstream_update_steps(self):
        guide = "## 顶部卡片与鲸屿入口\n\n卡片下方的**鲸屿\n\n## AI\n- **关于 DSH Go**\n  - **自动检查更新**\n## 权限\n"
        revised = guide_copy("zh-10-settings.md", guide)
        self.assertIn("## 权限", revised)
        self.assertIn("dshgo://open/about", revised)
        self.assertNotIn("自动检查更新", revised)
        self.assertNotIn("鲸屿", revised)

    @unittest.skipUnless(os.getenv("DSH_POD_UPSTREAM"), "set DSH_POD_UPSTREAM to a local upstream clone")
    def test_pinned_source(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            bundle = root / "fixture.zip"
            subprocess.run(["git", "-C", os.environ["DSH_POD_UPSTREAM"], "archive",
                            "--format=zip", "-o", str(bundle), BASE,
                            "app/pubspec.yaml", "app/lib/state/app_info.dart", "app/lib/l10n/app_zh.arb",
                            "app/lib/plugins/native/native_state.dart", "app/lib/state/plugins/plugin_market.dart",
                            "app/lib/state/workshop_dependencies.dart", "app/lib/state/hosts_state.dart",
                            "app/lib/state/bots_state.dart", "app/lib/ui/share/share_panel.dart",
                            "app/android/app/build.gradle.kts", "app/android/app/src/main/AndroidManifest.xml",
                            "app/android/app/src/main/res/xml/shortcuts.xml",
                            "app/android/app/src/main/kotlin/io/github/ccch1mneyyy/dsh_app/runtime/RuntimeController.kt",
                            "docs/architecture.md"], check=True)
            with zipfile.ZipFile(bundle) as z:
                z.extractall(root)
            patch = Path(__file__).resolve().with_name("phonehw-side.patch")
            subprocess.run(["git", "apply", str(patch)], cwd=root, check=True)
            upstream_manifest = (root / "app/android/app/src/main/AndroidManifest.xml").read_text("utf-8")
            self.assertIn('android.permission.BLUETOOTH" tools:node="remove"', upstream_manifest)
            self.assertIn('android.permission.MODIFY_AUDIO_SETTINGS" tools:node="remove"', upstream_manifest)
            stage_identity(root)
            android = root / "app/android/app"
            gradle = (android / "build.gradle.kts").read_text("utf-8")
            manifest = (android / "src/main/AndroidManifest.xml").read_text("utf-8")
            self.assertIn('<uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS" />', manifest)
            self.assertNotIn('android.permission.MODIFY_AUDIO_SETTINGS" tools:node="remove"', manifest)
            self.assertIn('<uses-permission android:name="android.permission.RECORD_AUDIO" />', manifest)
            self.assertIn('<uses-permission android:name="android.permission.BLUETOOTH" />', manifest)
            self.assertIn('<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" />', manifest)
            self.assertNotIn('android.permission.BLUETOOTH" tools:node="remove"', manifest)
            self.assertIn(f'applicationId = "{APP_ID}"', gradle)
            self.assertIn('namespace = "io.github.ccch1mneyyy.dsh_app"', gradle)
            self.assertIn('buildConfigField("boolean", "PHONEHW", "true")', gradle)
            self.assertIn('signingConfig = signingConfigs.getByName("release")', gradle)
            self.assertIn('DSH_POD_KEY_PROPERTIES', gradle)
            self.assertIn('isDebuggable = false', gradle)
            for bad in ('sideBuild', 'runBuild', 'file("key.properties")', 'else "release"'):
                self.assertNotIn(bad, gradle)
            for variant, suffix in [('main', ''), ('debug', '.debug')]:
                shortcuts = (android / f"src/{variant}/res/xml/shortcuts.xml").read_text("utf-8")
                self.assertEqual(shortcuts.count(f'android:targetPackage="{APP_ID}{suffix}"'), 2)
                self.assertEqual(shortcuts.count('targetClass="io.github.ccch1mneyyy.dsh_app.shortcuts.EntryActivity"'), 2)
            lib = root / "app/lib"
            app_info = (lib / "state/app_info.dart").read_text("utf-8")
            self.assertIn(f"name = '{NAME}'", app_info)
            self.assertIn(f"defaultValue: '{VERSION}'", app_info)
            self.assertIn("protocolVersion = '1.9.0+1'", app_info)
            self.assertIn("AppInfo.protocolVersion", (lib / "plugins/native/native_state.dart").read_text("utf-8"))
            self.assertIn('DSH Go 原作者', (lib / "l10n/app_zh.arb").read_text("utf-8"))
            self.assertIn(f'回到 {NAME}', (lib / "l10n/app_zh.arb").read_text("utf-8"))


if __name__ == "__main__":
    unittest.main()
