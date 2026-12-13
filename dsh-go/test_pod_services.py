"""Service isolation checks on a disposable pinned export. No network or Flutter."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
import zipfile

from pod_services import stage_services
from pod_identity import guide_copy


class ServiceTest(unittest.TestCase):
    def test_no_live_checkout(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            (root / ".git").touch()
            with self.assertRaisesRegex(ValueError, "checkout"):
                stage_services(root)

    @unittest.skipUnless(os.getenv("DSH_POD_UPSTREAM"), "set DSH_POD_UPSTREAM to a local upstream clone")
    def test_release_services(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            archive = root / "source.zip"
            subprocess.run(["git", "-C", os.environ["DSH_POD_UPSTREAM"], "archive", "--format=zip",
                            "-o", str(archive), "c38c48e12ca8f44ff39259394892c1704d144048",
                            "LICENSE", "app/pubspec.yaml", "app/lib", "app/assets/community",
                            "app/assets/skills", "app/assets/licenses", "site/share/viewer.js"], check=True)
            with zipfile.ZipFile(archive) as source:
                source.extractall(root)
            app = root / "app"

            def dart(path):
                return (app / "lib" / (path + ".dart")).read_text(encoding="utf-8")

            stage_services(root)
            self.assertIn("useGithubApi: false, mirrors: []", dart("state/update_state"))
            self.assertNotIn("UpdateLaunchCheck", dart("ui/shell/home_shell"))
            self.assertNotIn("checkForUpdates", dart("ui/chat/chat_list"))
            self.assertIn("static bool active = false", dart("usage/usage_net"))
            self.assertNotIn(".postInstall(", dart("state/market_stats"))
            self.assertIn("starPromptEnabled = false", dart("state/star_prompt"))
            self.assertNotIn("openStarProject", dart("ui/shell/visit_calendar"))
            self.assertNotIn("settings-star", dart("ui/settings/about_page"))
            self.assertNotIn("Spots.updateCheck,", dart("ui/settings/index/spots"))
            self.assertNotIn("AppInfo.officialWebsite", dart("ui/onboarding/official_channels_page"))
            self.assertIn("DSH Go", dart("state/pod_info"))
            self.assertIn("ccch1mneyyy", dart("state/pod_info"))
            self.assertIn("DSH_POD_SOURCE_URL", dart("state/pod_info"))
            self.assertIn("runSourceUrl", dart("ui/settings/about_page"))
            self.assertIn("AGPL-3.0.txt", dart("ui/common/third_party_licenses"))
            self.assertEqual((app / "assets/licenses/AGPL-3.0.txt").read_bytes(), (root / "LICENSE").read_bytes())
            self.assertNotIn("/issues", (app / "assets/community/community.json").read_text(encoding="utf-8"))
            self.assertIn("const <CommunitySource>[]", dart("state/community_state"))
            self.assertNotIn("/releases", dart("share_code/replay_viewer.g"))
            self.assertNotIn("/releases", (root / "site/share/viewer.js").read_text(encoding="utf-8"))
            self.assertNotIn("updateRepo", dart("ui/share/share_content"))
            self.assertIn("if (link.isEmpty) return null;", dart("ui/share/share_card"))
            self.assertTrue(json.loads((app / "assets/skills/dsh-go-ui/example-header.json").read_text(encoding="utf-8")))
            for lang in ("zh", "en"):
                guide = app / "assets/skills/dsh-go-guide"
                faq = (guide / f"{lang}-11-faq.md").read_text(encoding="utf-8")
                self.assertIn("Google ML Kit", faq)
                self.assertIn("DSH Pod", faq)
                self.assertNotIn("open/usage-stats", faq)
                settings = f"{lang}-10-settings.md"
                final = guide_copy(settings, (guide / settings).read_text(encoding="utf-8"))
                self.assertIn("dshgo://open/about", final)
                for stale in ("open/usage-stats", "检查更新", "Check for updates", "鲸屿", "Whale Island"):
                    self.assertNotIn(stale, final)
            self.assertNotIn("GitHub issue", (app / "assets/skills/dsh-go-support/SKILL.md").read_text(encoding="utf-8"))
            with self.assertRaises(ValueError):
                stage_services(root)


if __name__ == "__main__":
    unittest.main()
