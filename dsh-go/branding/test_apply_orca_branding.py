"""Run in an isolated checkout fixture, without the Flutter SDK."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("apply_orca_branding.py").resolve()


class ApplyTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name) / "checkout"
        self.app = self.root / "app"
        self.prefs = self.app / "lib/pets/pet_prefs.dart"
        self.picker = self.app / "lib/ui/pets/pet_picker.dart"
        self.tool = self.app / "tool/make_brand_mark.py"
        self.old = self.app / "assets/pets/deepy-whale"
        self.extra = self.app / "assets/pets/local/custom.png"
        self.glyph = self.app / "lib/ui/shell/brand_glyph.g.dart"
        files = {
            self.app / "pubspec.yaml": "flutter:\n  assets:\n" + "".join(
                f"    - assets/pets/{name}/\n" for name in ("deepy-whale", "whale-girl", "pink-fish", "local")),
            self.prefs: "const builtInPets = ['deepy-whale', 'whale-girl', 'pink-fish', 'local'];\n"
                        "const defaultPetId = 'deepy-whale';",
            self.picker: "Map<String, String> get petNames => {\n  'deepy-whale': appL10n.botsPetDeepy,\n"
                         "  'whale-girl': appL10n.botsPetWhaleGirl,\n  'pink-fish': appL10n.botsPetPinkFish,\n"
                         "  'local': 'Private',\n  noPetId: appL10n.botsPetNone,\n};",
            self.tool: "from pathlib import Path\nPath('lib/ui/shell/brand_glyph.g.dart').write_text('new')",
            self.old / "note.txt": "user notes",
            self.extra: "untouched",
            self.glyph: "previous",
        }
        for path, data in files.items():
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(data, encoding="utf-8")

    def invoke(self, *args, success=True):
        p = subprocess.run([sys.executable, "-B", str(SCRIPT), str(self.root), *args],
                           capture_output=True, encoding="utf-8", errors="replace")
        self.assertEqual(p.returncode == 0, success, p.stdout + p.stderr)

    def test_preview_then_apply_twice(self):
        self.invoke()
        self.invoke("--check")
        self.assertTrue(self.old.exists())
        self.assertFalse((self.app / "assets/brand").exists())
        self.invoke("--apply")
        self.assertFalse(self.old.exists())
        self.assertEqual(self.glyph.read_text(), "new")
        self.assertEqual(self.extra.read_text(), "untouched")
        self.assertTrue((self.app / "assets/pets/orca-pet/pack.json").exists())
        self.assertEqual(next(self.root.parent.glob("*/app/assets/pets/deepy-whale/note.txt")).read_text(), "user notes")
        for file in [self.picker, self.prefs, self.app / "pubspec.yaml"]:
            value = file.read_text(encoding="utf-8")
            self.assertIn("orca-pet", value)
            self.assertIn("local", value)
            self.assertNotIn("deepy-whale", value)
        self.invoke("--apply")

    def test_bad_target_and_failed_generator_keep_original(self):
        original = self.picker.read_bytes()
        self.picker.write_text("// orca-pet is not registered here")
        self.invoke("--apply", success=False)
        self.assertTrue(self.old.exists())
        self.picker.write_bytes(original)
        self.tool.write_text("raise SystemExit(2)")
        self.invoke("--apply", success=False)
        self.assertTrue(self.old.exists())
        self.assertEqual(self.glyph.read_text(), "previous")

    def test_export_is_clean_and_repeatable(self):
        from apply_orca_branding import stage_pod_assets
        room = self.app / "lib/ui/companion/companion_chrome.dart"
        probe = self.app / "android/app/src/main/kotlin/example/pet/PetOverlayProbe.kt"
        for path in (room, probe):
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text("petPackProvider('whale-girl')")
        for rel in ("assets/brand/leftover.svg", "assets/whale/old.png", "tool/whale_src/old.png",
                    "assets/companion/whale-girl.zip", "assets/star/previous.webp"):
            path = self.app / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"restricted")
        stage_pod_assets(self.root)
        stage_pod_assets(self.root)
        self.assertFalse(self.old.exists())
        self.assertEqual(self.extra.read_text(), "untouched")
        self.assertFalse(any(p.read_bytes() == b"restricted" for p in self.app.rglob("*") if p.is_file()))
        self.assertEqual(self.glyph.read_text(), "new")
        self.assertIn("orca-pet", room.read_text())
        self.assertIn("orca-pet", probe.read_text())
        self.assertEqual(list(self.root.parent.iterdir()), [self.root])
        res = self.app / "android/app/src/main/res"
        self.assertTrue((res / "drawable/ic_stat_dsh.xml").is_file())
        self.assertEqual(len(list((res / "drawable-nodpi").glob("companion_widget_*.png"))), 3)

    def test_launch_morph_uses_the_orca_master(self):
        from apply_orca_branding import _launch_motion
        motion = ("static final glyphLoop = [\n    for (final (i, d) in const [\n      'old',\n    ].indexed)\n];\n"
                  "static final glyphBelly = [\n    for (final d in const [\n      'old',\n    ])\n];\n")
        updated = _launch_motion(motion)
        self.assertEqual(updated, _launch_motion(updated))
        self.assertNotIn("'old'", updated)
        body, belly = updated.split("static final glyphBelly")
        self.assertEqual(body.count("'M"), 6)
        self.assertEqual(belly.count("'M"), 2)
        self.assertIn("M27.5 64.5C", body)
        self.assertIn("M77.5 65.5C", belly)

    def test_island_requires_a_matching_renderer(self):
        from apply_orca_branding import _island
        with self.assertRaises(ValueError):
            _island("deepy_whale_plush; changed geometry", bundle=True)
        src = 'r.name="deepy_whale_plush";r.add(b);let y=new un;'
        patched = _island(src, bundle=True)
        self.assertEqual(patched, _island(patched, bundle=True))
        self.assertIn("orcaDorsal", patched)
        self.assertNotIn("deepy_whale_plush", patched)

    def test_export_does_not_delete_from_a_checkout(self):
        from apply_orca_branding import stage_pod_assets
        (self.root / ".git").write_text("gitdir: dummy")
        with self.assertRaises(ValueError):
            stage_pod_assets(self.root)
        self.assertTrue(self.old.exists())

    def test_linked_destination_rejected(self):
        outside = self.root.parent / "outside"
        outside.mkdir()
        try:
            (self.app / "assets/brand").symlink_to(outside, target_is_directory=True)
        except OSError as err:
            self.skipTest(str(err))
        self.invoke("--apply", success=False)
        self.assertTrue(self.old.exists())
        self.assertFalse(list(outside.iterdir()))


if __name__ == "__main__":
    unittest.main()
