#!/usr/bin/env python3
"""Preview or apply the Black Orca assets to a trusted dsh-Go Flutter checkout."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from xml.etree import ElementTree

HERE = Path(__file__).resolve().parent
OLD = ("deepy-whale", "whale-girl", "pink-fish")
RETIRE = [f"{base}/{name}" for base in ("assets/pets", "tool/pet_src") for name in OLD] + ["tool/whale_src"]
TOOL = "tool/make_brand_mark.py"
GLYPH = "lib/ui/shell/brand_glyph.g.dart"


def checked(root: Path, rel: str) -> Path:
    path = root / rel
    if not path.is_relative_to(root) or path.resolve() != path or path.is_symlink():
        raise ValueError(f"Unexpected link or path outside checkout: {path}")
    return path


def source_files():
    # Explicit file names prevent copying unrelated local artwork or executable files.
    base = "assets/pets/orca-pet"
    pack = f"{base}/pack.json"
    data = json.loads(checked(HERE, pack).read_text(encoding="utf-8"))
    states = data["animations"]
    if data["id"] != "orca-pet" or len(states) != 20:
        raise ValueError("Expected a complete 20-state orca-pet")
    yield pack, pack
    for name, state in states.items():
        if not re.fullmatch("[a-z-]+", name) or state["sheet"] != name + ".png":
            raise ValueError(f"Unexpected pet sheet: {name}")
        yield f"{base}/{name}.png", f"{base}/{name}.png"
    for name in ("brand/tile.svg", "brand/glyph-light.svg", "brand/glyph-dark.svg", "brand/glyph-mono.svg",
                 "star/star_whale.webp", "star/star_month1.webp", "whale/whale.json",
                 *(f"whale/whale_{i}.png" for i in range(1, 5))):
        yield f"assets/{name}", f"assets/{name}"
    icons = ["drawable/ic_launcher_monochrome.xml", "drawable/ic_stat_dsh.xml",
             *(f"drawable-nodpi/companion_widget_{state}.png" for state in ("idle", "happy", "sleeping"))]
    for theme in ("", "_night", "_frost", "_ink"):
        icons.append(f"drawable/ic_launcher{theme}_background.xml")
        for density in ("mdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi"):
            for suffix in ("", "_round", "_foreground"):
                icons.append(f"mipmap-{density}/ic_launcher{theme}{suffix}.png")
    for icon in icons:
        yield f"android_res/{icon}", f"android/app/src/main/res/{icon}"


def edit_config(app: Path) -> dict[str, bytes]:
    changes = {}
    for name, pattern, replacement in [
        ("pubspec.yaml", r"(?m)^([ \t]*)- assets/pets/(deepy-whale|pink-fish|whale-girl)/[ \t]*\r?\n",
         r"\1- assets/pets/orca-pet/\n"),
        ("lib/ui/pets/pet_picker.dart", r"(?m)^([ \t]*)'(deepy-whale|pink-fish|whale-girl)': appL10n\.\w+,[ \t]*\r?\n",
         r"\1'orca-pet': '黑虎鲸',\n"),
    ]:
        text = checked(app, name).read_text(encoding="utf-8")
        found = [item[1] for item in re.findall(pattern, text)]
        if sorted(found) == sorted(OLD) and "orca-pet" not in text:
            text = re.sub(pattern, lambda m: m.expand(replacement) if m[2] == OLD[0] else "", text)
        expected = replacement.removeprefix(r"\1").removesuffix(r"\n")
        if sum(line.strip() == expected for line in text.replace(
                "appL10n.botsPetOrca", "'黑虎鲸'").splitlines()) != 1 or any(pet in text for pet in OLD):
            raise ValueError(f"Unsupported pet registry in {name}")
        changes[name] = text.encode()
    name = "lib/pets/pet_prefs.dart"
    text = checked(app, name).read_text(encoding="utf-8")
    registry = re.search(r"const builtInPets = \[([^\]]+)\];", text)
    if not registry:
        raise ValueError("Missing builtInPets")
    pets = [s.strip() for s in registry[1].split(",") if s.strip()]
    retired = [repr(pet) for pet in OLD]
    if all(p in pets for p in retired) and "'orca-pet'" not in pets:
        pets = ["'orca-pet'"] + [p for p in pets if p not in retired]
        text = text[:registry.start(1)] + ", ".join(pets) + text[registry.end(1):]
    text = text.replace("const defaultPetId = 'deepy-whale';", "const defaultPetId = 'orca-pet';")
    if "'orca-pet'" not in pets or any(p in pets for p in retired) or "const defaultPetId = 'orca-pet';" not in text:
        raise ValueError("Unsupported built-in pet preferences")
    changes[name] = text.encode()
    return changes


def _outline(name):
    svg = ElementTree.parse(checked(HERE, "assets/brand/glyph-light.svg"))
    path = svg.find(f".//*[@id='{name}']").attrib["d"]
    # One absolute M followed by cubics. Keep each complete cubic together.
    start, *curves = path.removesuffix("Z").split("C")
    return start, curves


def _launch_motion(text):
    # The custom launch morph also embeds the old silhouette independently of
    # brand_glyph.g.dart. Keep its six timed stretches and paired belly arcs.
    for name, field, cuts in (("body", "glyphLoop", (0, 1, 3, 5, 8, 10, 11)),
                               ("belly-layer", "glyphBelly", (2, 4, 6))):
        start, curves = _outline(name)
        if len(curves) != cuts[-1] - cuts[0]:
            raise ValueError(f"Recheck launch morph landmarks for {name}")
        spans = []
        for a, b in zip(cuts, cuts[1:]):
            origin = start if not a else "M" + " ".join(curves[a - 1].split()[-2:])
            spans.append(origin + "".join("C" + curves[i % len(curves)] for i in range(a, b)))
        begin = text.index("in const [\n", text.index(f"static final {field} = [")) + len("in const [\n")
        end = text.index("    ]", begin)
        text = text[:begin] + "".join(f"      '{s}',\n" for s in spans) + text[end:]
    return text.replace("grid(53.57, 57.73)", "grid(54.149, 56.379)").replace("grid(72.14, 50.37)", "grid(66.5, 51.8)").replace(
        "Offset(40.4, 44.0)", "Offset(48.5, 66.0)").replace("grid(53.6, 76.0)", "grid(53.5, 72.5)")


def _voxel(text):
    begin = text.index("    // 2. Front Relief:")
    end = text.index("    for (final entry in whaleRows.entries)", begin)
    rows = [".......B.......", "......BB.......", "....BBBBBBB....",
            "B..BBBBBBBWWB..", ".BBBBBBBBBWWBB.", "...BBBBBBBBBBBB",
            ".BB.BBBWWWWWWW.", ".....BWWWWWW...", "......BB......."]
    text = text[:begin] + "    // 2. Front Relief: Orca\n    const whaleRows = <int, String>{\n" + "".join(
        f"      {i}: '{row}',\n" for i, row in enumerate(rows, 13)) + "    };\n" + text[end:]
    return (text.replace("deepy-whale", "orca-pet").replace("0xFF3B82F6", "0xFF202B42")
            .replace("0xFF60A5FA", "0xFFF1F7FF").replace("y <= 15 &&", "y <= 17 &&")
            .replace("0xFF0F172A", "0xFF020813"))


def _labels(text):
    text = re.sub(r'(?m)^  "botsPet(?:WhaleGirl|PinkFish)": .*\n', '', text)
    text = re.sub(r'(?m)^  @override\n  String get botsPet(?:WhaleGirl|PinkFish) => .*\n\n', '', text)
    text = re.sub(r'(?m)^  /// No description provided for @botsPet(?:WhaleGirl|PinkFish)\.\n'
                  r'(?:  ///.*\n){3}  String get botsPet(?:WhaleGirl|PinkFish);\n\n', '', text)
    return (text.replace("botsPetDeepy", "botsPetOrca").replace("Deepy 小鲸鱼", "黑虎鲸")
            .replace("'Deepy'", "'Orca'").replace('"Deepy"', '"Orca"')
            .replace("来自 DSH-TUI", "内置桌宠").replace("From DSH-TUI", "Built-in pet"))


def _island(text, bundle=False):
    """Update authored JS and its pinned offline bundle without fetching npm/KayKit."""
    # deepy_royal is an existing public scene ID. Preserve it for saved rooms.
    for old, new in (("deepy_whale_plush", "orca_plush"), ("DEEPY ARCADE", "ORCA ARCADE"),
                     ("Deepy", "Orca"), ("deepy-whale", "orca"), ("深海皇家蓝", "深海虎鲸"),
                     (r"\u6DF1\u6D77\u7687\u5BB6\u84DD", "深海虎鲸"),
                     ("#3a63e8", "#141c2b"), ("#4a72f2", "#202b42"),
                     ("#5a82fa", "#344460"), ("#466ef0", "#172235")):
        text = text.replace(old, new)
    if "orca_plush" in text and "orcaDorsal" not in text and (bundle or "function buildWhalePlush" in text):
        # Pass the build's own Three.js types and surface basis into the same
        # authored geometry in both outputs. No extra script or network load.
        anchor = "r.add(b);let y=new un;" if bundle else "root.add(bodyMesh);"
        args = ("r,a,D,E,un,Ln,Pt,oe" if bundle else
                "root,finMat,surfaceNormal,THREE.Mesh,THREE.Shape,THREE.ExtrudeGeometry,"
                "THREE.SphereGeometry,THREE.MeshStandardMaterial")
        if text.count(anchor) != 1:
            raise ValueError("Review the pinned island renderer before inserting Orca geometry")
        snippet = checked(HERE, "orca_plush.js").read_text(encoding="utf8").strip()
        text = text.replace(anchor, anchor + "\n(" + snippet + ")(" + args + ");\n")
    # Use the Orca master for the metallic crest rather than the old mascot.
    begin = "s.moveTo(-.072,-.022)" if bundle else "// Cute round chubby whale body"
    if begin in text:
        start = text.index(begin)
        end = text.index("s.closePath()", start)
        origin, curves = _outline("body")

        def coords(values):
            return ",".join(f"{(float(v)-54)*(-.0028 if i % 2 else .0028):.6f}"
                            for i, v in enumerate(values.split()))

        crest = [f"s.moveTo({coords(origin[1:])})"] + [f"s.bezierCurveTo({coords(c)})" for c in curves]
        text = text[:start] + ";\n  ".join(crest) + ";\n  " + text[end:]
    return text


def export_config(app, inputs):
    changes = {}

    def edit(name, fn):
        path = checked(app, name)
        if path.is_file():
            before = inputs[name].decode() if name in inputs else path.read_text(encoding="utf8")
            after = fn(before)
            if before != after:
                changes[name] = after.encode()

    def swap(name, *pairs):
        def replace(text):
            for old, new in pairs:
                text = text.replace(old, new)
            return text
        edit(name, replace)

    edit("assets/whale_island/index.html", lambda text: _island(text, bundle=True))
    edit("lib/launch/whale_motion.dart", _launch_motion)
    edit("lib/ui/settings/voxel_badge.dart", _voxel)
    edit("pubspec.yaml", lambda text: re.sub(r"(?m)^ +\- assets/whale_island/(covers|cutouts)/\s*?\n", "", text)
         .replace("The star prompt's whale girl", "The star prompt's Orca"))
    for pattern in ("lib/l10n/parts/bots_*.arb", "lib/l10n/app_*.arb", "lib/l10n/gen/app_localizations*.dart"):
        for path in app.glob(pattern):
            edit(path.relative_to(app).as_posix(), _labels)
    swap("lib/ui/pets/pet_picker.dart", ("Deepy 小鲸鱼, 鲸娘", "黑虎鲸"), ("Deepy 小鲸鱼   鲸娘", "黑虎鲸"),
         ("'orca-pet': '黑虎鲸'", "'orca-pet': appL10n.botsPetOrca"))
    for name in ("lib/ui/companion/companion_chrome.dart", "lib/dev/pet_actions_probe_main.dart",
                 "assets/skills/dsh-go-ui/example-full.json"):
        swap(name, *((pet, "orca-pet") for pet in OLD))
    # Never ship the optional proprietary Live2D pack. The character identity key
    # remains unchanged to preserve local user data and imported character memory.
    swap("lib/companion/companion_pack.dart", ("assets/companion/whale-girl.zip", "assets/companion/optional.zip"))
    for path in app.glob("android/app/src/main/kotlin/**/pet/PetOverlayProbe.kt"):
        swap(path.relative_to(app).as_posix(), ("whale-girl", "orca-pet"))
    for path in app.glob("assets/skills/dsh-go-guide/*06-pets.md"):
        swap(path.relative_to(app).as_posix(),
             ("**Deepy**, **Whale girl**, **Pink fish**", "**Orca**"),
             ("**Deepy 小鲸鱼**、**鲸娘**、**小粉鱼**", "**黑虎鲸**"))
    swap("lib/ui/settings/stargazer_plaque.dart",
         ("assets/whale_island/covers/${theme.wireId}.webp", "assets/star/star_month1.webp"),
         ("whaleIslandCoverAsset(theme),\n        fit: BoxFit.cover", "whaleIslandCoverAsset(theme),\n        fit: BoxFit.contain"))
    swap("lib/ui/whale_island/whale_island_poster.dart",
         ("assets/whale_island/cutouts/${theme.wireId}.webp", "assets/star/star_whale.webp"))
    swap("lib/whale_island/whale_island_dna.dart",
         ("'深海皇家蓝鲸', 'Deepy Royal', 0xFF3E6AE1", "'深海虎鲸', 'Orca', 0xFF202B42"))
    return changes


def stage_pod_assets(root: Path):
    """Install Orca in a disposable, trusted Android source export. Never alter a Git checkout."""
    root = Path(root).resolve(strict=True)
    if (root / ".git").exists() or (root / "app/.git").exists():
        raise ValueError("Export a clean source tree before staging release assets")
    if (root / "app/ohos").exists():
        raise ValueError("Omit the unrelated HarmonyOS port from the Android source export")
    apply(root, True, export=True)
    for name in ("dna", "materials", "main", "whale_and_props", "plaque_relief"):
        path = checked(root, f"tooling/whale-island/src/{name}.js")
        if path.is_file():
            text = path.read_text(encoding="utf8")
            after = _island(text)
            if after != text:
                path.write_text(after, encoding="utf8", newline="\n")


def apply(target: Path, write: bool, *, export: bool = False):
    app = checked(target, "app")
    tool = checked(app, TOOL)
    if not tool.is_file():
        raise FileNotFoundError(tool)
    changes = edit_config(app)
    if export:
        changes.update(export_config(app, changes))
    for src, dst in source_files():
        changes[dst] = checked(HERE, src).read_bytes()
        if not changes[dst]:
            raise ValueError(f"Empty input: {src}")
    for rel in [*changes, GLYPH]:
        path = checked(app, rel)
        if path.exists() and not path.is_file():
            raise ValueError(f"Not a file: {path}")
    retire = []
    for rel in RETIRE:
        path = checked(app, rel)
        if path.exists():
            if not path.is_dir():
                raise ValueError(f"Not a directory: {path}")
            retire.append(rel)
    if export:
        # Retire stale files even if a future upstream version adds new artwork.
        for folder in ("assets/brand", "assets/whale", "assets/star", "assets/pets/orca-pet"):
            for path in checked(app, folder).glob("*"):
                rel = path.relative_to(app).as_posix()
                if rel not in changes:
                    checked(app, rel)
                    retire.append(rel)
        for pattern in ("assets/companion/*.zip", "assets/whale_island/covers/*.webp",
                        "assets/whale_island/cutouts/*.webp"):
            for path in app.glob(pattern):
                rel = path.relative_to(app).as_posix()
                checked(app, rel)
                retire.append(rel)
    print(f"{len(changes)} generated or patched files plus {GLYPH}. Retire: {retire}")
    if not write:
        print("Preview only. Use --apply to run the trusted checkout's glyph generator and install.")
        return

    # Generate in isolation before touching the target. Preserve original files and
    # complete retired folders, including any local additions, outside the checkout.
    with tempfile.TemporaryDirectory(dir=target.parent, prefix="orca-stage-") as temp:
        stage = Path(temp).resolve() / "app"
        for rel, data in changes.items():
            path = stage / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        (stage / TOOL).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(tool, stage / TOOL)
        (stage / GLYPH).parent.mkdir(parents=True, exist_ok=True)
        subprocess.run([sys.executable, "-B", TOOL], cwd=stage, check=True)
        if not checked(stage, GLYPH).read_bytes():
            raise ValueError("Empty generated glyph")
        backup = Path(temp) / "originals" if export else Path(tempfile.mkdtemp(
            dir=target.parent, prefix="orca-backup-")) / "app"
        if not export:
            print(f"Backup: {backup}")
        moved, installed = [], []
        try:
            for rel in [*changes, GLYPH, *retire]:
                dest = checked(app, rel)
                if dest.exists():
                    original = backup / rel
                    original.parent.mkdir(parents=True, exist_ok=True)
                    dest.rename(original)
                    moved.append((original, dest))
                if rel not in retire:
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    checked(stage, rel).rename(dest)
                    installed.append(dest)
        except BaseException:
            for path in reversed(installed):
                path.unlink()
            for original, dest in reversed(moved):
                original.rename(dest)
            raise


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dsh_go_dir", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="Preview only (default)")
    mode.add_argument("--apply", action="store_true", help="Run the checkout's glyph tool and install with backup")
    args = parser.parse_args()
    apply(args.dsh_go_dir.resolve(strict=True), args.apply)
