#!/usr/bin/env python3
"""Build the complete Black Orca (黑色虎鲸) replacement asset bundle for DSH Pod.

Produces:
  - dsh-go/branding/assets/pets/orca-pet/  (20 multi-frame indexed PNG sprite sheets + pack.json)
  - build/orca-pet.zip                     (ready-to-import DSH Go pet archive)
  - dsh-go/branding/assets/brand/          (minimalist SVG masters compatible with make_brand_mark.py)
  - dsh-go/branding/android_res/           (mipmap-mdpi..xxxhdpi + drawable/ic_launcher_*.xml)
  - dsh-go/branding/assets/star/           (transparent star_whale.webp & star_month1.webp)
  - dsh-go/branding/assets/whale/          (120x96 alpha-mask orca activity sprites + whale.json)
  - dsh-go/branding/concepts/              (source JPEGs and a contact sheet)
"""
from __future__ import annotations

import json
import math
import zipfile
from collections import deque
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFilter

OUT = Path(__file__).resolve().parent
REPO = OUT.parents[1]
SRC_FILES = {key: OUT / "concepts" / f"{key}.jpg" for key in (
    "icon_minimal", "star_sticker",
    "pet_1", "pet_2", "pet_3", "pet_4", "pet_5",
)}

# 5 sheets x 4 quadrants = 20 complete poses matching Clawd on Desk / DSH Go states
PET_QUADRANTS = [
    ("pet_1", 0, 0, "idle"),
    ("pet_1", 1, 0, "typing"),
    ("pet_1", 0, 1, "happy"),
    ("pet_1", 1, 1, "sleeping"),
    ("pet_2", 0, 0, "thinking"),
    ("pet_2", 1, 0, "notification"),
    ("pet_2", 0, 1, "error"),
    ("pet_2", 1, 1, "waking"),
    ("pet_3", 0, 0, "music"),
    ("pet_3", 1, 0, "building"),
    ("pet_3", 0, 1, "conducting"),
    ("pet_3", 1, 1, "compacting"),
    ("pet_4", 0, 0, "carrying"),
    ("pet_4", 1, 0, "roam-hop"),
    ("pet_4", 0, 1, "idle-look"),
    ("pet_4", 1, 1, "idle-spout"),
    ("pet_5", 0, 0, "react-left"),
    ("pet_5", 1, 0, "react-right"),
    ("pet_5", 0, 1, "react-double"),
    ("pet_5", 1, 1, "react-drag"),
]


def flood_key_background(rgb_img: Image.Image, tol: float = 28.0, soft_edge: bool = False) -> Image.Image:
    """Remove solid exterior background via 4-connected BFS from border pixels.
    Preserves all enclosed white areas (orca eye patch, belly, sticker white border)."""
    arr = np.asarray(rgb_img.convert("RGB"), dtype=np.float32)
    h, w, _ = arr.shape
    border = np.concatenate([arr[0, :], arr[-1, :], arr[:, 0], arr[:, -1]], axis=0)
    bg = np.median(border, axis=0)

    dist = np.sqrt(np.sum((arr - bg) ** 2, axis=-1))
    visited = np.zeros((h, w), dtype=bool)
    q = deque()

    def seed(y: int, x: int):
        if not visited[y, x] and dist[y, x] <= tol:
            visited[y, x] = True
            q.append((y, x))

    for x in range(w):
        seed(0, x)
        seed(h - 1, x)
    for y in range(h):
        seed(y, 0)
        seed(y, w - 1)

    while q:
        y, x = q.popleft()
        for ny, nx in ((y - 1, x), (y + 1, x), (y, x - 1), (y, x + 1)):
            if 0 <= ny < h and 0 <= nx < w and not visited[ny, nx]:
                if dist[ny, nx] <= tol:
                    visited[ny, nx] = True
                    q.append((ny, nx))

    alpha = np.where(visited, 0, 255).astype(np.uint8)
    # Clean 1px semi-fringe pixels directly touching background that are very close to bg
    bg_dilated = np.zeros_like(visited)
    bg_dilated[1:, :] |= visited[:-1, :]
    bg_dilated[:-1, :] |= visited[1:, :]
    bg_dilated[:, 1:] |= visited[:, :-1]
    bg_dilated[:, :-1] |= visited[:, 1:]
    fringe = (~visited) & bg_dilated
    if soft_edge:
        # Smooth anti-aliased fringe for high-res stickers
        t = np.clip((dist - tol * 0.7) / (tol * 1.1), 0.0, 1.0)
        alpha = np.where(fringe & (dist < tol * 1.8), (t * 255).astype(np.uint8), alpha)
    else:
        # Crisp cutout for pixel sprites: drop bright gray halo touching bg
        alpha = np.where(fringe & (dist < tol * 1.75), 0, alpha)

    rgba = np.dstack([arr.astype(np.uint8), alpha])
    rgba[rgba[..., 3] == 0] = 0
    return Image.fromarray(rgba, "RGBA")


def crop_and_place(im: Image.Image, canvas_px: int = 128, target_span: int = 104, bottom_margin: int = 6) -> Image.Image:
    """Trim transparent margin and center sprite on bottom-anchored square canvas."""
    arr = np.asarray(im)
    ys, xs = np.nonzero(arr[..., 3] >= 128)
    if len(xs) == 0:
        return Image.new("RGBA", (canvas_px, canvas_px), (0, 0, 0, 0))
    x0, x1 = int(xs.min()), int(xs.max()) + 1
    y0, y1 = int(ys.min()), int(ys.max()) + 1
    cropped = im.crop((x0, y0, x1, y1))
    cw, ch = cropped.size
    scale = min(target_span / cw, target_span / ch)
    nw = max(1, int(round(cw * scale)))
    nh = max(1, int(round(ch * scale)))
    # Crisp pixel downscale: box/bilinear to 64px-ish then preserve sharp alpha
    resized = cropped.resize((nw, nh), Image.Resampling.LANCZOS)
    rarr = np.asarray(resized).copy()
    rarr[..., 3] = np.where(rarr[..., 3] >= 110, 255, 0)
    rarr[rarr[..., 3] == 0] = 0
    resized = Image.fromarray(rarr, "RGBA")

    out = Image.new("RGBA", (canvas_px, canvas_px), (0, 0, 0, 0))
    px = (canvas_px - nw) // 2
    py = canvas_px - bottom_margin - nh
    out.alpha_composite(resized, (px, max(2, py)))
    return out


def transform_frame(base: Image.Image, dx: float = 0.0, dy: float = 0.0, sx: float = 1.0, sy: float = 1.0, rot: float = 0.0, anchor_bottom: bool = True) -> Image.Image:
    """Apply crisp pixel-friendly squash/stretch/bob/tilt to synthesize smooth animation frames."""
    w, h = base.size
    nw = max(1, int(round(w * sx)))
    nh = max(1, int(round(h * sy)))
    img = base.resize((nw, nh), Image.Resampling.NEAREST)
    if abs(rot) > 0.01:
        img = img.rotate(rot, resample=Image.Resampling.NEAREST, expand=False)
    out = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    ox = int(round((w - nw) / 2 + dx))
    if anchor_bottom:
        oy = int(round((h - nh) + dy))
    else:
        oy = int(round((h - nh) / 2 + dy))
    out.paste(img, (ox, oy), img)
    return out


def synthesize_frames(name: str, base: Image.Image) -> tuple[list[Image.Image], list[int], bool]:
    """Generate state-specific lively pixel animation frames + durations (ms) + loop flag."""
    if name == "idle":
        params = [
            (0, 0, 1.00, 1.00, 0),
            (0, -1, 0.99, 1.01, 0),
            (0, -2, 0.98, 1.02, 0),
            (0, -1, 0.99, 1.01, 0),
            (0, 0, 1.01, 0.99, 0),
            (0, 1, 1.02, 0.98, 0),
            (0, 0, 1.01, 0.99, 0),
            (0, 0, 1.00, 1.00, 0),
        ]
        return [transform_frame(base, *p) for p in params], [240] * 8, True

    if name == "typing":
        params = [
            (0, 0, 1.00, 1.00, 0),
            (-1, -2, 1.02, 0.98, -1.5),
            (0, 0, 1.00, 1.00, 0),
            (1, -2, 1.02, 0.98, 1.5),
            (0, -1, 0.99, 1.02, 0),
            (-1, -3, 1.01, 0.99, -2.0),
            (1, -1, 1.02, 0.98, 1.5),
            (0, 0, 1.00, 1.00, 0),
        ]
        return [transform_frame(base, *p) for p in params], [110] * 8, True

    if name == "happy":
        params = [
            (0, 1, 1.05, 0.95, 0),
            (0, -6, 0.96, 1.05, -4),
            (0, -12, 0.97, 1.04, 0),
            (0, -14, 1.00, 1.00, 5),
            (0, -10, 0.98, 1.03, 3),
            (0, -3, 1.02, 0.98, 0),
            (0, 2, 1.06, 0.94, 0),
            (0, -4, 0.99, 1.02, -2),
            (0, 0, 1.00, 1.00, 0),
        ]
        return [transform_frame(base, *p) for p in params], [95] * 9, True

    if name == "sleeping":
        params = [
            (0, 0, 1.00, 1.00, 0),
            (0, 0, 1.01, 0.99, 0),
            (0, 1, 1.03, 0.97, 0),
            (0, 1, 1.03, 0.97, 0),
            (0, 0, 1.01, 0.99, 0),
            (0, -1, 0.99, 1.01, 0),
        ]
        return [transform_frame(base, *p) for p in params], [360] * 6, True

    if name == "thinking":
        params = [
            (0, 0, 1.00, 1.00, 0),
            (0, -2, 0.99, 1.01, -1.5),
            (0, -3, 0.99, 1.02, -2.0),
            (0, -2, 1.00, 1.01, -1.0),
            (0, 0, 1.00, 1.00, 0),
            (0, -1, 1.00, 1.01, 1.0),
        ]
        return [transform_frame(base, *p) for p in params], [260] * 6, True

    if name == "notification":
        params = [
            (0, 0, 1.00, 1.00, 0),
            (0, -6, 0.97, 1.04, -3),
            (0, -2, 1.02, 0.98, 3),
            (0, -7, 0.97, 1.04, -3),
            (0, 1, 1.04, 0.96, 0),
            (0, 0, 1.00, 1.00, 0),
        ]
        return [transform_frame(base, *p) for p in params], [120] * 6, True

    if name == "error":
        params = [
            (-4, 0, 1.02, 0.98, -4),
            (4, -1, 0.98, 1.02, 4),
            (-3, 0, 1.02, 0.98, -3),
            (3, -1, 0.99, 1.01, 3),
            (-2, 0, 1.01, 0.99, -2),
            (2, 0, 1.00, 1.00, 2),
            (0, 0, 1.00, 1.00, 0),
        ]
        return [transform_frame(base, *p) for p in params], [85] * 7, True

    if name == "waking":
        params = [
            (0, 2, 1.05, 0.94, 0),
            (0, -5, 0.95, 1.06, -3),
            (0, -8, 0.97, 1.04, 2),
            (0, -2, 1.01, 0.99, 0),
            (0, 1, 1.02, 0.98, 0),
            (0, 0, 1.00, 1.00, 0),
        ]
        return [transform_frame(base, *p) for p in params], [130] * 6, False

    if name in ("music", "conducting"):
        params = [
            (-2, 0, 1.00, 1.00, -4),
            (0, -3, 0.99, 1.02, 0),
            (2, 0, 1.00, 1.00, 4),
            (0, -3, 0.99, 1.02, 0),
            (-2, 1, 1.02, 0.98, -3),
            (2, 1, 1.02, 0.98, 3),
        ]
        return [transform_frame(base, *p) for p in params], [160] * 6, True

    if name in ("building", "compacting"):
        params = [
            (0, 0, 1.00, 1.00, 0),
            (0, -4, 0.96, 1.04, -2),
            (0, 2, 1.06, 0.94, 0),
            (0, -3, 0.97, 1.03, 2),
            (0, 1, 1.04, 0.96, 0),
            (0, 0, 1.00, 1.00, 0),
        ]
        return [transform_frame(base, *p) for p in params], [150] * 6, True

    if name in ("carrying", "roam-hop"):
        params = [
            (0, 1, 1.04, 0.96, 0),
            (-1, -5, 0.96, 1.04, -3),
            (0, -8, 0.98, 1.02, -1),
            (1, -3, 1.01, 0.99, 2),
            (0, 1, 1.04, 0.96, 0),
            (0, 0, 1.00, 1.00, 0),
        ]
        return [transform_frame(base, *p) for p in params], [120] * 6, True

    if name in ("idle-look", "idle-spout"):
        params = [
            (0, 0, 1.00, 1.00, 0),
            (1, -2, 0.99, 1.02, 2),
            (2, -3, 0.98, 1.03, 3),
            (1, -2, 0.99, 1.02, 1),
            (0, 0, 1.01, 0.99, 0),
            (-1, -1, 1.00, 1.01, -1),
        ]
        return [transform_frame(base, *p) for p in params], [210] * 6, True

    if name in ("react-left", "react-right"):
        s = -1 if name == "react-left" else 1
        params = [
            (0, 2, 1.07, 0.93, 0),
            (s * 5, -5, 0.95, 1.05, s * 6),
            (s * 3, -7, 0.97, 1.03, s * 4),
            (0, -2, 1.02, 0.98, -s * 2),
            (0, 1, 1.03, 0.97, 0),
            (0, 0, 1.00, 1.00, 0),
        ]
        return [transform_frame(base, *p) for p in params], [115] * 6, False

    if name == "react-double":
        params = [
            (-3, -2, 1.04, 0.96, -5),
            (3, -3, 0.96, 1.04, 5),
            (-3, -1, 1.04, 0.96, -5),
            (3, -3, 0.96, 1.04, 5),
            (-2, 0, 1.02, 0.98, -3),
            (2, -1, 0.99, 1.01, 3),
            (0, 0, 1.00, 1.00, 0),
        ]
        return [transform_frame(base, *p) for p in params], [90] * 7, False

    if name == "react-drag":
        params = [
            (-4, -3, 1.00, 1.00, -8),
            (-2, -4, 1.00, 1.00, -4),
            (0, -5, 1.00, 1.00, 0),
            (2, -4, 1.00, 1.00, 4),
            (4, -3, 1.00, 1.00, 8),
            (2, -4, 1.00, 1.00, 4),
            (0, -5, 1.00, 1.00, 0),
            (-2, -4, 1.00, 1.00, -4),
        ]
        return [transform_frame(base, *p, anchor_bottom=False) for p in params], [110] * 8, True

    return [base], [200], True


def pack_animation_sheet(frames: list[Image.Image], scale: int = 2) -> tuple[Image.Image, dict]:
    """Crop animation union bbox to multiples of `scale` and pack into indexed PNG sheet."""
    arrs = [np.asarray(f) for f in frames]
    union_alpha = np.any([a[..., 3] > 0 for a in arrs], axis=0)
    ys, xs = np.nonzero(union_alpha)
    h, w = arrs[0].shape[:2]
    if len(xs) == 0:
        x0, y0, x1, y1 = 0, 0, scale, scale
    else:
        x0 = (int(xs.min()) // scale) * scale
        y0 = (int(ys.min()) // scale) * scale
        x1 = min(w, ((int(xs.max()) // scale) + 1) * scale)
        y1 = min(h, ((int(ys.max()) // scale) + 1) * scale)

    fw, fh = x1 - x0, y1 - y0
    cropped = [a[y0:y1, x0:x1] for a in arrs]
    cols = len(cropped)
    sheet_arr = np.concatenate(cropped, axis=1)
    # Quantize to 256-color RGBA palette cleanly
    sheet_im = Image.fromarray(sheet_arr, "RGBA")
    q = sheet_im.quantize(colors=255, method=Image.Quantize.FASTOCTREE, dither=Image.Dither.NONE)
    q_rgba = np.asarray(q.convert("RGBA")).copy()
    q_rgba[sheet_arr[..., 3] == 0] = 0
    final_im = Image.fromarray(q_rgba, "RGBA")

    meta = {
        "frameW": int(fw),
        "frameH": int(fh),
        "cols": int(cols),
        "box": {"x": x0 // scale, "y": y0 // scale, "w": fw // scale, "h": fh // scale},
    }
    return final_im, meta


def build_orca_pet() -> list[tuple[str, Image.Image]]:
    pet_dir = OUT / "assets" / "pets" / "orca-pet"
    pet_dir.mkdir(parents=True, exist_ok=True)

    loaded_sheets = {k: Image.open(SRC_FILES[k]).convert("RGB") for k in ("pet_1", "pet_2", "pet_3", "pet_4", "pet_5")}
    scale = 2
    canvas_logical = 64
    canvas_px = canvas_logical * scale  # 128x128

    extracted_bases: list[tuple[str, Image.Image]] = []
    animations: dict[str, dict] = {}
    idle_base_arr = None

    for sheet_key, qx, qy, name in PET_QUADRANTS:
        src = loaded_sheets[sheet_key]
        sw, sh = src.size
        hw, hh = sw // 2, sh // 2
        pad = 10
        quad = src.crop((qx * hw + pad, qy * hh + pad, (qx + 1) * hw - pad, (qy + 1) * hh - pad))
        cutout = flood_key_background(quad, tol=30.0, soft_edge=False)
        placed = crop_and_place(cutout, canvas_px=canvas_px, target_span=104, bottom_margin=6)
        extracted_bases.append((name, placed))
        if name == "idle":
            idle_base_arr = np.asarray(placed)

        frames, durs, loop = synthesize_frames(name, placed)
        sheet_im, meta = pack_animation_sheet(frames, scale=scale)
        sheet_name = f"{name}.png"
        sheet_im.save(pet_dir / sheet_name, optimize=True)
        animations[name] = {
            "sheet": sheet_name,
            "frameW": meta["frameW"],
            "frameH": meta["frameH"],
            "cols": meta["cols"],
            "box": meta["box"],
            "loop": loop,
            "ms": int(sum(durs)),
            "frames": [{"i": idx, "ms": int(ms)} for idx, ms in enumerate(durs)],
        }

    widget = OUT / "android_res/drawable-nodpi"
    widget.mkdir(parents=True, exist_ok=True)
    for state, pose in extracted_bases:
        if state in {"idle", "happy", "sleeping"}:
            pose.save(widget / f"companion_widget_{state}.png", optimize=True)

    # Measure idle anchor & contentBox
    ys, xs = np.nonzero(idle_base_arr[..., 3] >= 128)
    anchor_x = round(float(xs.mean()) / scale * 2) / 2
    baseline = round(float(ys.max() + 1) / scale * 2) / 2
    cx0, cy0 = int(xs.min()) // scale, int(ys.min()) // scale
    cx1, cy1 = (int(xs.max()) // scale) + 1, (int(ys.max()) // scale) + 1
    content_box = {"x": cx0, "y": cy0, "w": cx1 - cx0, "h": cy1 - cy0}
    wide_box = {"x": max(0, cx0 - 4), "y": max(0, cy0 - 8), "w": min(canvas_logical, (cx1 - cx0) + 8), "h": min(canvas_logical, (cy1 - cy0) + 10)}

    pack_json = {
        "schema": 1,
        "id": "orca-pet",
        "name": "黑虎鲸",
        "author": "DSH Pod",
        "license": "AGPL-3.0",
        "source": "Original Black Orca pixel pet generated for DSH Pod",
        "pixelArt": True,
        "scale": scale,
        "canvas": {"w": canvas_logical, "h": canvas_logical},
        "anchor": {"x": anchor_x, "baseline": baseline},
        "contentBox": content_box,
        "hitBoxes": {
            "default": content_box,
            "wide": wide_box,
            "sleeping": content_box,
            "byAnim": {},
            "wideAnims": ["error", "notification", "happy", "conducting", "building", "typing", "thinking"],
            "sleepingAnims": ["sleeping"],
        },
        "animations": animations,
        "states": {
            "idle": ["idle"],
            "thinking": ["thinking"],
            "working": ["typing"],
            "juggling": ["music"],
            "error": ["error"],
            "attention": ["happy"],
            "notification": ["notification"],
            "sweeping": ["compacting"],
            "carrying": ["carrying"],
            "sleeping": ["sleeping"],
            "waking": ["waking"],
            "roam": ["roam-hop"],
        },
        "tiers": {
            "working": [
                {"min": 3, "anim": "building"},
                {"min": 2, "anim": "music"},
                {"min": 1, "anim": "typing"},
            ],
            "juggling": [
                {"min": 2, "anim": "conducting"},
                {"min": 1, "anim": "music"},
            ],
        },
        "reactions": {
            "tapLeft": ["react-left"],
            "tapRight": ["react-right"],
            "tickle": ["react-double"],
            "drag": ["react-drag"],
        },
        "idlePool": {
            "everyMs": {"mean": 120000, "min": 45000, "max": 300000},
            "anims": [
                {"anim": "idle-look", "ms": 3000, "weight": 1},
                {"anim": "idle-spout", "ms": 3000, "weight": 1},
            ],
        },
        "timings": {
            "minDisplay": {
                "attention": 5200,
                "error": 4800,
                "sweeping": 5600,
                "notification": 3200,
                "carrying": 3200,
                "working": 1000,
                "thinking": 1000,
            },
            "autoReturn": {
                "attention": 5200,
                "error": 4800,
                "sweeping": 300000,
                "carrying": 3200,
            },
            "playMs": {
                "react-left": 2000,
                "react-right": 2000,
                "react-double": 2400,
                "waking": 1500,
            },
            "sleepAfterMs": 60000,
        },
        "roamFlip": True,
        "faces": "left",
    }

    (pet_dir / "pack.json").write_text(json.dumps(pack_json, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    # Package as importable DSH Go pet zip
    zip_path = REPO / "build" / "orca-pet.zip"
    zip_path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for filename in sorted(["pack.json", *(v["sheet"] for v in animations.values())]):
            entry = zipfile.ZipInfo(f"orca-pet/{filename}")
            zf.writestr(entry, (pet_dir / filename).read_bytes(), compress_type=zipfile.ZIP_DEFLATED)
    print(f"Built pet pack: {pet_dir} ({len(animations)} animations) + {zip_path} ({zip_path.stat().st_size} B)")
    return extracted_bases


def build_brand_svgs_and_android_icons():
    brand_dir = OUT / "assets" / "brand"
    brand_dir.mkdir(parents=True, exist_ok=True)

    # Minimalist Black Orca SVG paths strictly using M / C / Z on 108x108 launcher grid
    # (100% compatible with dsh-Go's app/tool/make_brand_mark.py!)
    TILE_D = (
        "M34.58 18C31.39 18.13 29.27 18.57 27.14 19.54"
        "C23.87 21.03 21.03 23.87 19.54 27.14"
        "C18.57 29.27 18.13 31.39 18 34.58"
        "C18 34.58 18 73.42 18 73.42"
        "C18.13 76.61 18.57 78.73 19.54 80.86"
        "C21.03 84.13 23.87 86.97 27.14 88.46"
        "C29.27 89.43 31.39 89.87 34.58 90"
        "C34.58 90 73.42 90 73.42 90"
        "C76.61 89.87 78.73 89.43 80.86 88.46"
        "C84.13 86.97 86.97 84.13 88.46 80.86"
        "C89.43 78.73 89.87 76.61 90 73.42"
        "C90 73.42 90 34.58 90 34.58"
        "C89.87 31.39 89.43 29.27 88.46 27.14"
        "C86.97 23.87 84.13 21.03 80.86 19.54"
        "C78.73 18.57 76.61 18.13 73.42 18"
        "C73.42 18 34.58 18 34.58 18Z"
    )
    # Sleek minimalist leaping Black Orca silhouette (tall dorsal fin + arched back + forked tail)
    BODY_D = (
        "M27.5 64.5"
        "C29.0 54.0 37.0 44.0 47.0 40.5"
        "C48.5 34.0 51.5 28.0 55.5 26.5"
        "C57.0 26.0 58.0 27.2 57.6 29.5"
        "C57.0 33.0 56.8 36.8 58.2 39.8"
        "C67.5 41.2 76.5 47.5 80.5 56.5"
        "C82.0 59.8 81.2 63.5 78.0 66.2"
        "C72.5 70.8 63.0 72.8 53.5 72.5"
        "C45.0 72.2 38.0 74.5 33.2 78.5"
        "C31.2 80.2 29.0 79.8 29.4 77.2"
        "C30.0 73.6 31.8 70.5 34.2 68.5"
        "C30.8 68.2 27.0 67.2 27.5 64.5Z"
    )
    # Minimalist pectoral fin accent
    FIN_D = (
        "M48.5 66.0"
        "C52.5 65.5 57.5 67.0 59.5 70.5"
        "C60.5 72.2 59.8 74.2 57.5 74.5"
        "C53.5 75.0 49.0 72.2 47.2 68.8"
        "C46.5 67.5 47.0 66.2 48.5 66.0Z"
    )
    # Bold high-contrast curved white orca belly sweep
    BELLY_D = (
        "M41.5 66.8"
        "C47.5 62.5 57.0 60.5 66.5 61.8"
        "C71.5 62.5 75.5 64.0 77.5 65.5"
        "C72.0 70.2 62.5 72.2 53.2 72.0"
        "C48.5 71.8 44.5 70.5 41.5 66.8Z"
    )
    # Iconic oval white orca eye patch
    EYE_PATCH_D = (
        "M63.5 48.0"
        "C67.2 46.8 71.5 48.0 72.8 50.8"
        "C73.8 53.0 71.8 55.2 68.2 55.8"
        "C64.5 56.4 60.8 54.6 60.4 52.0"
        "C60.0 50.0 61.2 48.8 63.5 48.0Z"
    )

    tile_svg = f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="18 18 72 72">
<!-- DSH Pod original minimalist black orca brand tile (108 launcher grid). -->
<defs><linearGradient id="tile-bg" gradientUnits="userSpaceOnUse" x1="18" y1="18" x2="90" y2="90"><stop offset="0" stop-color="#222B3D"/><stop offset="1" stop-color="#111622"/></linearGradient><linearGradient id="tail" gradientUnits="userSpaceOnUse" x1="28" y1="76" x2="80" y2="30"><stop offset="0" stop-color="#0C1018"/><stop offset="1" stop-color="#263147"/></linearGradient><linearGradient id="fin" gradientUnits="userSpaceOnUse" x1="47" y1="66" x2="60" y2="75"><stop offset="0" stop-color="#38E8FF"/><stop offset="1" stop-color="#1C9CB8"/></linearGradient><radialGradient id="belly" gradientUnits="userSpaceOnUse" cx="0" cy="0" r="1" gradientTransform="matrix(22 0 0 8 60 67)"><stop offset="0" stop-color="#FFFFFF"/><stop offset="1" stop-color="#DCE8F8"/></radialGradient><radialGradient id="bubble" gradientUnits="userSpaceOnUse" cx="66.5" cy="51.8" r="7.5"><stop offset="0" stop-color="#FFFFFF"/><stop offset="1" stop-color="#E4F4FF"/></radialGradient></defs>
<path id="tile" fill="url(#tile-bg)" d="{TILE_D}"/>
<path id="body" fill="url(#tail)" d="{BODY_D}"/>
<path id="fin-layer" fill="url(#fin)" d="{FIN_D}"/>
<path id="belly-layer" fill="url(#belly)" d="{BELLY_D}"/>
<path id="bubble-layer" fill="url(#bubble)" d="{EYE_PATCH_D}"/>
</svg>
"""

    glyph_light_svg = f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108">
<!-- DSH Pod minimalist black orca glyph for light backgrounds. -->
<defs><linearGradient id="tail" gradientUnits="userSpaceOnUse" x1="28" y1="76" x2="80" y2="30"><stop offset="0" stop-color="#111622"/><stop offset="1" stop-color="#2A364E"/></linearGradient><linearGradient id="fin" gradientUnits="userSpaceOnUse" x1="47" y1="66" x2="60" y2="75"><stop offset="0" stop-color="#22C3E6"/><stop offset="1" stop-color="#127F9E"/></linearGradient><radialGradient id="belly" gradientUnits="userSpaceOnUse" cx="0" cy="0" r="1" gradientTransform="matrix(22 0 0 8 60 67)"><stop offset="0" stop-color="#F8FAFC"/><stop offset="1" stop-color="#DCE6F5"/></radialGradient><radialGradient id="bubble" gradientUnits="userSpaceOnUse" cx="66.5" cy="51.8" r="7.5"><stop offset="0" stop-color="#FFFFFF"/><stop offset="1" stop-color="#E2F2FF"/></radialGradient></defs>
<path id="body" fill="url(#tail)" d="{BODY_D}"/>
<path id="fin-layer" fill="url(#fin)" d="{FIN_D}"/>
<path id="belly-layer" fill="url(#belly)" d="{BELLY_D}"/>
<path id="bubble-layer" fill="url(#bubble)" d="{EYE_PATCH_D}"/>
</svg>
"""

    glyph_dark_svg = f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108">
<!-- DSH Pod minimalist black orca glyph for dark backgrounds. -->
<defs><linearGradient id="tail" gradientUnits="userSpaceOnUse" x1="28" y1="76" x2="80" y2="30"><stop offset="0" stop-color="#1D2536"/><stop offset="1" stop-color="#3C4C6B"/></linearGradient><linearGradient id="fin" gradientUnits="userSpaceOnUse" x1="47" y1="66" x2="60" y2="75"><stop offset="0" stop-color="#5CE1FF"/><stop offset="1" stop-color="#24B5D9"/></linearGradient><radialGradient id="belly" gradientUnits="userSpaceOnUse" cx="0" cy="0" r="1" gradientTransform="matrix(22 0 0 8 60 67)"><stop offset="0" stop-color="#FFFFFF"/><stop offset="1" stop-color="#DCE8F8"/></radialGradient><radialGradient id="bubble" gradientUnits="userSpaceOnUse" cx="66.5" cy="51.8" r="7.5"><stop offset="0" stop-color="#FFFFFF"/><stop offset="1" stop-color="#E4F4FF"/></radialGradient></defs>
<path id="body" fill="url(#tail)" d="{BODY_D}"/>
<path id="fin-layer" fill="url(#fin)" d="{FIN_D}"/>
<path id="belly-layer" fill="url(#belly)" d="{BELLY_D}"/>
<path id="bubble-layer" fill="url(#bubble)" d="{EYE_PATCH_D}"/>
</svg>
"""

    glyph_mono_svg = f"""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108">
<!-- DSH Pod minimalist black orca monochrome glyph. -->
<path id="body" fill="#FFFFFF" d="{BODY_D}"/>
</svg>
"""

    (brand_dir / "tile.svg").write_text(tile_svg, encoding="utf-8")
    (brand_dir / "glyph-light.svg").write_text(glyph_light_svg, encoding="utf-8")
    (brand_dir / "glyph-dark.svg").write_text(glyph_dark_svg, encoding="utf-8")
    (brand_dir / "glyph-mono.svg").write_text(glyph_mono_svg, encoding="utf-8")

    # Render Android launcher icons from minimalist Nano Banana icon master
    res_dir = OUT / "android_res"
    drawable_dir = res_dir / "drawable"
    drawable_dir.mkdir(parents=True, exist_ok=True)

    # Monochrome themed icon XML
    mono_xml = f"""<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path
        android:fillColor="#FFFFFFFF"
        android:pathData="{BODY_D}" />
</vector>
"""
    (drawable_dir / "ic_launcher_monochrome.xml").write_text(mono_xml, encoding="utf-8")

    # Fit the Orca silhouette within the live 22dp area of a notification icon.
    status = mono_xml.replace('"108dp"', '"24dp"').replace('="108"', '="60"')
    status = status.replace("<path", '<group android:translateX="-24" android:translateY="-23">\n    <path')
    (drawable_dir / "ic_stat_dsh.xml").write_text(status.replace("</vector>", "</group>\n</vector>"), encoding="utf-8")

    bg_variants = {
        "ic_launcher_background.xml": ("#FF222B3D", "#FF111622"),
        "ic_launcher_night_background.xml": ("#FF1A2233", "#FF090D16"),
        "ic_launcher_frost_background.xml": ("#FFFCFDFF", "#FFE2EAF5"),
        "ic_launcher_ink_background.xml": ("#FF22242A", "#FF0A0B0E"),
    }
    for fname, (c0, c1) in bg_variants.items():
        bg_xml = f"""<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <path android:pathData="M0,0h108v108h-108z">
        <aapt:attr name="android:fillColor">
            <gradient
                android:type="linear"
                android:startX="10"
                android:startY="0"
                android:endX="98"
                android:endY="108">
                <item android:offset="0" android:color="{c0}" />
                <item android:offset="1" android:color="{c1}" />
            </gradient>
        </aapt:attr>
    </path>
</vector>
"""
        (drawable_dir / fname).write_text(bg_xml, encoding="utf-8")

    # Extract clean squircle tile from orca_app_icon_minimal
    raw_icon = Image.open(SRC_FILES["icon_minimal"]).convert("RGB")
    icon_rgba = flood_key_background(raw_icon, tol=22.0, soft_edge=True)
    arr = np.asarray(icon_rgba)
    ys, xs = np.nonzero(arr[..., 3] > 200)
    tile_crop = icon_rgba.crop((int(xs.min()), int(ys.min()), int(xs.max()) + 1, int(ys.max()) + 1)).resize((512, 512), Image.Resampling.LANCZOS)

    # Create full-bleed square & circular variants + adaptive foreground (scaled inside 66% safe zone)
    def make_circle(sq: Image.Image) -> Image.Image:
        s = sq.size[0]
        mask = Image.new("L", (s, s), 0)
        ImageDraw.Draw(mask).ellipse((0, 0, s - 1, s - 1), fill=255)
        out = Image.new("RGBA", (s, s), (0, 0, 0, 0))
        out.paste(sq, (0, 0), mask)
        return out

    # Extract interior emblem (remove dark squircle border for adaptive foreground)
    inner = tile_crop.crop((44, 44, 468, 468)).resize((320, 320), Image.Resampling.LANCZOS)
    fg_master = Image.new("RGBA", (512, 512), (0, 0, 0, 0))
    # Soft circular mask on inner so foreground fits cleanly inside adaptive icon
    imask = Image.new("L", (320, 320), 0)
    ImageDraw.Draw(imask).rounded_rectangle((0, 0, 319, 319), radius=76, fill=255)
    fg_master.paste(inner, (96, 96), imask)

    # Frost variant: crisp dark icon on frost white card
    frost_bg = Image.new("RGBA", (512, 512), (242, 246, 252, 255))
    frost_sq = frost_bg.copy()
    frost_sq.alpha_composite(tile_crop.resize((420, 420), Image.Resampling.LANCZOS), (46, 46))

    # Ink variant: high-contrast monochrome ink tone
    ink_sq = Image.new("RGBA", (512, 512), (16, 18, 22, 255))
    ink_sq.alpha_composite(tile_crop, (0, 0))

    # Night variant: deep slate-midnight
    night_sq = Image.new("RGBA", (512, 512), (11, 16, 28, 255))
    night_sq.alpha_composite(tile_crop, (0, 0))

    themes = {
        "": (tile_crop, make_circle(tile_crop), fg_master),
        "_night": (night_sq, make_circle(night_sq), fg_master),
        "_frost": (frost_sq, make_circle(frost_sq), fg_master),
        "_ink": (ink_sq, make_circle(ink_sq), fg_master),
    }
    densities = [
        ("mipmap-mdpi", 48, 108),
        ("mipmap-hdpi", 72, 162),
        ("mipmap-xhdpi", 96, 216),
        ("mipmap-xxhdpi", 144, 324),
        ("mipmap-xxxhdpi", 192, 432),
    ]
    for folder, legacy_px, fg_px in densities:
        d = res_dir / folder
        d.mkdir(parents=True, exist_ok=True)
        for suffix, (sq, rnd, fg) in themes.items():
            sq.resize((legacy_px, legacy_px), Image.Resampling.LANCZOS).save(d / f"ic_launcher{suffix}.png", optimize=True)
            rnd.resize((legacy_px, legacy_px), Image.Resampling.LANCZOS).save(d / f"ic_launcher{suffix}_round.png", optimize=True)
            fg.resize((fg_px, fg_px), Image.Resampling.LANCZOS).save(d / f"ic_launcher{suffix}_foreground.png", optimize=True)
    print(f"Built brand SVGs + Android launcher icons across 5 densities x 4 themes in {res_dir}")


def build_star_stickers():
    star_dir = OUT / "assets" / "star"
    star_dir.mkdir(parents=True, exist_ok=True)
    raw = Image.open(SRC_FILES["star_sticker"]).convert("RGB")
    sticker = flood_key_background(raw, tol=22.0, soft_edge=True)
    arr = np.asarray(sticker)
    ys, xs = np.nonzero(arr[..., 3] > 20)
    cropped = sticker.crop((int(xs.min()), int(ys.min()), int(xs.max()) + 1, int(ys.max()) + 1))

    # Fit centered into 576x576 and 720x720 transparent WebP
    for fname, size in (("star_whale.webp", 576), ("star_month1.webp", 720)):
        cw, ch = cropped.size
        margin = int(size * 0.04)
        sc = min((size - 2 * margin) / cw, (size - 2 * margin) / ch)
        nw, nh = int(round(cw * sc)), int(round(ch * sc))
        res = cropped.resize((nw, nh), Image.Resampling.LANCZOS)
        canvas = Image.new("RGBA", (size, size), (0, 0, 0, 0))
        canvas.alpha_composite(res, ((size - nw) // 2, (size - nh) // 2))
        canvas.save(star_dir / fname, format="WEBP", quality=92, method=6)
    print(f"Built star stickers in {star_dir}")


def build_whale_activity_sprites():
    """Generate clean 120x96 6-column white-on-transparent alpha masks (whale_1..4.png + whale.json)
    depicting an original minimalist Black Orca dorsal fin & tail slicing through water."""
    wdir = OUT / "assets" / "whale"
    wdir.mkdir(parents=True, exist_ok=True)
    fw, fh, cols = 120, 96, 6

    def draw_orca_wave_frame(phase: float, energy: float) -> Image.Image:
        # Render at 2x for smooth anti-aliasing then downsample
        W, H = fw * 2, fh * 2
        mask = Image.new("L", (W, H), 0)
        d = ImageDraw.Draw(mask)

        bob = math.sin(phase) * (4.0 + 10.0 * energy)
        lean = math.sin(phase - 0.5) * (3.0 + 12.0 * energy)
        cx = W * 0.50 + lean * 0.5
        base_y = H * 0.74 + bob * 0.4

        # Waterline arc
        wave_pts = []
        for i in range(25):
            t = i / 24.0
            x = W * (0.14 + 0.72 * t)
            y = H * 0.77 + math.sin(t * math.pi * 2.0 + phase * 1.5) * (3.5 + 4.5 * energy)
            wave_pts.append((x, y))
        d.line(wave_pts, fill=220, width=7, joint="curve")

        # Tall sleek orca dorsal fin rising out of the wave
        fin_h = 62 + 18 * energy + math.sin(phase) * 5
        fin_poly = [
            (cx - 38, base_y),
            (cx - 22 + lean * 0.4, base_y - fin_h * 0.58),
            (cx + 6 + lean * 0.9, base_y - fin_h),
            (cx + 12 + lean * 0.7, base_y - fin_h * 0.92),
            (cx + 4 + lean * 0.3, base_y - fin_h * 0.42),
            (cx + 28, base_y),
        ]
        d.polygon(fin_poly, fill=255)

        # Signature small orca wake droplet / splash dots at higher energy
        if energy > 0.15:
            for k in range(3):
                ang = phase + k * 2.1
                rx = cx + 28 + k * 14 + math.cos(ang) * 8 * energy
                ry = base_y - 14 - abs(math.sin(ang)) * (26 * energy)
                r = max(3, int(6 - k))
                d.ellipse((rx - r, ry - r, rx + r, ry + r), fill=int(210 - k * 35))

        alpha = mask.resize((fw, fh), Image.Resampling.LANCZOS)
        rgba = Image.new("RGBA", (fw, fh), (255, 255, 255, 0))
        rgba.putalpha(alpha)
        return rgba

    levels = [
        (1, 1, 0, 0.0),
        (2, 12, 55, 0.35),
        (3, 12, 35, 0.65),
        (4, 18, 28, 1.0),
    ]
    meta_levels = []
    for level, nframes, fms, energy in levels:
        rows = math.ceil(nframes / cols)
        sheet = Image.new("RGBA", (cols * fw, rows * fh), (0, 0, 0, 0))
        for i in range(nframes):
            phase = 2.0 * math.pi * (i / max(1, nframes))
            frame = draw_orca_wave_frame(phase, energy)
            r, c = divmod(i, cols)
            sheet.paste(frame, (c * fw, r * fh))
        img_name = f"whale_{level}.png"
        sheet.save(wdir / img_name, optimize=True)
        meta_levels.append({
            "level": level,
            "image": img_name,
            "frames": nframes,
            "frameMs": fms,
            "source": f"orca_wave_level_{level}",
        })

    (wdir / "whale.json").write_text(
        json.dumps({"frameWidth": fw, "frameHeight": fh, "columns": cols, "levels": meta_levels}, indent=2) + "\n",
        encoding="utf-8",
    )
    print(f"Built 4 orca activity sprite sheets in {wdir}")


def build_preview(extracted_bases: list[tuple[str, Image.Image]]):
    cdir = OUT / "concepts"
    cdir.mkdir(parents=True, exist_ok=True)
    # Build a crisp checkerboard contact sheet of all 20 transparent cutouts so we can verify every pose!
    cols, rows = 5, 4
    cell = 148
    pad = 12
    W = cols * cell + pad * 2
    H = rows * cell + pad * 2 + 24
    sheet = Image.new("RGBA", (W, H), (24, 28, 36, 255))
    draw = ImageDraw.Draw(sheet)

    for idx, (name, im) in enumerate(extracted_bases):
        r, c = divmod(idx, cols)
        x0 = pad + c * cell + 10
        y0 = pad + r * cell + 4
        # Draw subtle checkerboard behind transparent sprite
        sq = 8
        for yy in range(0, 128, sq):
            for xx in range(0, 128, sq):
                col = (52, 58, 70, 255) if ((xx // sq + yy // sq) % 2 == 0) else (38, 43, 53, 255)
                draw.rectangle((x0 + xx, y0 + yy, x0 + xx + sq - 1, y0 + yy + sq - 1), fill=col)
        sheet.alpha_composite(im, (x0, y0))
        draw.text((x0 + 4, y0 + 130), name, fill=(220, 232, 248, 255))

    preview_path = cdir / "orca-pet-20poses-preview.png"
    sheet.save(preview_path)
    print(f"Saved 20-pose cutout preview: {preview_path}")


if __name__ == "__main__":
    OUT.mkdir(parents=True, exist_ok=True)
    bases = build_orca_pet()
    build_brand_svgs_and_android_icons()
    build_star_stickers()
    build_whale_activity_sprites()
    build_preview(bases)
    print("ALL ORCA BRANDING ASSETS BUILT SUCCESSFULLY.")
