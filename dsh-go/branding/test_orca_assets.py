"""Check the shipped assets without importing build tools or needing a Flutter checkout."""
import json
from pathlib import Path
import struct
import unittest
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parent
ASSETS = ROOT / "assets"


def png_size(path):
    with path.open("rb") as f:
        header = f.read(24)
    if not header.startswith(b"\x89PNG\r\n\x1a\n"):
        raise ValueError(path)
    return struct.unpack(">II", header[16:24])


class OrcaAssets(unittest.TestCase):
    def test_pet(self):
        root = ASSETS / "pets/orca-pet"
        pack = json.loads((root / "pack.json").read_text("utf8"))
        self.assertEqual(pack["id"], root.name)
        self.assertEqual(pack["author"], "DSH Pod")
        animations = pack["animations"]
        self.assertEqual(len(animations), 20)
        self.assertEqual(len(pack["states"]), 12)
        self.assertEqual(len(pack["reactions"]), 4)
        for group in (pack["states"], pack["reactions"]):
            for refs in group.values():
                self.assertTrue(refs and set(refs) <= animations.keys())
        for item in pack["idlePool"]["anims"]:
            self.assertIn(item["anim"], animations)
        for name, anim in animations.items():
            with self.subTest(name=name):
                self.assertEqual(anim["sheet"], name + ".png")
                frames = anim["frames"]
                self.assertEqual(sum(f["ms"] for f in frames), anim["ms"])
                self.assertTrue(all(f["ms"] > 0 for f in frames))
                self.assertEqual([f["i"] for f in frames], list(range(len(frames))))
                self.assertEqual(len(frames), anim["cols"])
                self.assertEqual(png_size(root / anim["sheet"]),
                                 (anim["frameW"] * anim["cols"], anim["frameH"]))
                for pos, size in (("x", "w"), ("y", "h")):
                    self.assertLessEqual(anim["box"][pos] + anim["box"][size], pack["canvas"][size])

    def test_brand(self):
        svg = list((ASSETS / "brand").glob("*.svg"))
        self.assertEqual(len(svg), 4)
        res = ROOT / "android_res"
        for path in [*svg, *res.rglob("*.xml")]:
            ElementTree.parse(path)
        for density in ("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi"):
            icons = list((res / ("mipmap-" + density)).glob("*.png"))
            self.assertEqual(len(icons), 12)
            for path in icons:
                w, h = png_size(path)
                self.assertEqual(w, h)
        for state in ("idle", "happy", "sleeping"):
            self.assertEqual(png_size(res / "drawable-nodpi" / f"companion_widget_{state}.png"), (128, 128))
        status = (res / "drawable/ic_stat_dsh.xml").read_text(encoding="utf8")
        self.assertIn('android:width="24dp"', status)
        self.assertIn(ElementTree.parse(ASSETS / "brand/glyph-mono.svg").getroot()[-1].attrib["d"], status)
        for name in ("star_whale", "star_month1"):
            self.assertEqual((ASSETS / "star" / (name + ".webp")).read_bytes()[8:12], b"WEBP")
        wave = json.loads((ASSETS / "whale/whale.json").read_text("utf8"))
        self.assertEqual(len(wave["levels"]), 4)
        for level in wave["levels"]:
            w, h = png_size(ASSETS / "whale" / level["image"])
            self.assertEqual(w, wave["columns"] * wave["frameWidth"])
            self.assertGreaterEqual(h * wave["columns"], level["frames"] * wave["frameHeight"])


if __name__ == "__main__":
    unittest.main()
