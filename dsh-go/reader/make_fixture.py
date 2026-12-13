#!/usr/bin/env python3
"""Build a small, original EPUB 2 fixture with a hand-drawn PNG illustration."""

from __future__ import annotations

import math
import random
import struct
import sys
import zlib
import zipfile
from pathlib import Path
from xml.etree import ElementTree as ET


WIDTH = 720
HEIGHT = 280
MIN_PNG_BYTES = 160 * 1024
MAX_PNG_BYTES = 550 * 1024
IMAGE_HREF = "../Images/tidal-sunset.png"

CHAPTERS = (
    (
        "暮色起信",
        "傍晚，青屿镇的潮水缓缓退去，露出一条湿亮的石路。林澄沿着岸边走，听见远处的汽笛把天色吹得更深。",
        "她在旧灯塔下拾到一只玻璃瓶，瓶口缠着褪色的红线。里面的信纸只写着一句话：今夜，月亮会替我回信。",
    ),
    (
        "海上的回声",
        "夜雾从湾口漫来，小船摇过一层层银灰色的浪。林澄循着纸上的记号，找到海图上早已消失的灯标。",
        "灯标底座嵌着一枚贝壳，耳边传来熟悉的声音，像母亲年轻时唱过的摇篮曲。她终于明白，等待也能穿过漫长的海。",
    ),
    (
        "天亮以前",
        "天边泛起淡金色时，潮水把另一只瓶子送回岸边。信里没有地址，只有两行匆忙的字：我平安，别再为我担心。",
        "林澄把旧信仔细折好，系上新的红线，放进瓶中。第一缕阳光落在海面，像一封正在启程的信。",
    ),
)


def _clamp(value: float) -> int:
    return max(0, min(255, int(value + 0.5)))


def _blend(a: tuple[int, int, int], b: tuple[int, int, int], amount: float) -> tuple[int, int, int]:
    amount = max(0.0, min(1.0, amount))
    return tuple(_clamp(left + (right - left) * amount) for left, right in zip(a, b))


def _gradient(stops: tuple[tuple[float, tuple[int, int, int]], ...], position: float) -> tuple[int, int, int]:
    for (start, first), (end, second) in zip(stops, stops[1:]):
        if position <= end:
            return _blend(first, second, (position - start) / (end - start))
    return stops[-1][1]


def _mountain_line(x: int, layer: int) -> float | None:
    def taper(left: int, right: int, ridge: float, feather: float = 30) -> float:
        edge = max(0.0, min(1.0, (x - left) / feather, (right - x) / feather))
        return 160 + (ridge - 160) * edge

    if layer == 0 and 35 < x < 330:
        ridge = 145 + 10 * math.sin(x * 0.025) + 4 * math.sin(x * 0.071)
        return taper(35, 330, ridge)
    if layer == 0 and 400 < x < 720:
        ridge = 143 + 11 * math.sin(x * 0.021 + 1.7) + 5 * math.sin(x * 0.063)
        return taper(400, 720, ridge)
    if layer == 1 and 68 < x < 304:
        ridge = 153 + 7 * math.sin(x * 0.031 + 2.4) + 3 * math.sin(x * 0.093)
        return taper(68, 304, ridge, 22)
    if layer == 1 and 454 < x < 685:
        ridge = 151 + 8 * math.sin(x * 0.027 + 4.0) + 3 * math.sin(x * 0.082)
        return taper(454, 685, ridge, 22)
    return None


def _boat_color(x: int, y: int) -> tuple[int, int, int] | None:
    ink = (31, 43, 68)
    cream = (246, 218, 175)
    # A narrow mast and two simple, wind-filled sails.
    if 350 <= y <= 179 and abs(x - 352) <= 1:
        return ink
    if 151 <= y <= 178:
        left_edge = 350 - (y - 151) * 0.70
        if left_edge <= x <= 350:
            return cream
    if 157 <= y <= 178:
        right_edge = 354 + (y - 157) * 0.72
        if 354 <= x <= right_edge:
            return (238, 198, 150)
    if 178 <= y <= 184:
        distance = abs(x - 354)
        hull_half_width = 17 - (y - 178) * 1.35
        if distance <= hull_half_width:
            return ink
    if 185 <= y <= 187 and 342 <= x <= 365:
        return (61, 66, 83)
    return None


def make_png() -> bytes:
    """Draw a sunset inlet with layered islands, glimmering water, and a skiff."""
    sky_stops = (
        (0.0, (40, 49, 83)),
        (0.38, (113, 75, 103)),
        (0.72, (204, 111, 111)),
        (1.0, (239, 164, 121)),
    )
    sea_stops = (
        (0.0, (167, 102, 103)),
        (0.24, (91, 77, 103)),
        (0.66, (46, 60, 89)),
        (1.0, (31, 43, 69)),
    )
    far_ink = (68, 73, 100)
    near_ink = (49, 59, 85)
    sun_x, sun_y, sea_line = 516, 105, 160
    rng = random.Random(20261212)
    scanlines: list[bytes] = []

    for y in range(HEIGHT):
        row = bytearray(WIDTH * 3)
        for x in range(WIDTH):
            if y < sea_line:
                color = _gradient(sky_stops, y / (sea_line - 1))
                # An oblong halo, softly warming the clouds and surrounding sky.
                glow_distance = math.hypot((x - sun_x) * 0.84, y - sun_y)
                glow = max(0.0, 1.0 - glow_distance / 91.0) ** 2 * 0.48
                color = _blend(color, (247, 177, 126), glow)

                # Wispy cloud bands sit low in the sky, with their own warm edge.
                cloud = 0.0
                for cx, cy, spread, thickness in ((135, 68, 95, 7), (283, 88, 117, 6), (616, 66, 102, 8)):
                    centerline = cy + 4.0 * math.sin((x - cx) * 0.026)
                    along = abs(x - cx) / spread
                    across = abs(y - centerline) / thickness
                    cloud = max(cloud, math.exp(-2.1 * along * along - 1.3 * across * across))
                if cloud > 0.06:
                    color = _blend(color, (224, 149, 139), min(0.33, cloud * 0.30))

                sun_distance = math.hypot((x - sun_x) * 0.94, y - sun_y)
                if sun_distance <= 35:
                    # A few faint horizontal washes keep the sun painted, not flat.
                    disk = (249, 210, 157) if int((y - sun_y) / 6) % 3 else (255, 221, 169)
                    color = _blend(color, disk, min(1.0, (35 - sun_distance) / 2.2 + 0.16))
            else:
                depth = (y - sea_line) / (HEIGHT - sea_line - 1)
                color = _gradient(sea_stops, depth)
                ripples = math.sin(y * 0.37 + math.sin(x * 0.024) * 2.5 + math.sin(x * 0.007) * 3.0)
                shimmer = max(0.0, ripples - 0.22) * 0.08
                color = _blend(color, (204, 153, 137), shimmer)

                # Broken, widening streaks carry the last sunlight toward shore.
                reflection_center = sun_x + math.sin(y * 0.08) * 4
                reflection_width = 3.0 + max(0, y - sea_line) * 0.23
                across = abs(x - reflection_center) / reflection_width
                streak = max(0.0, math.sin(y * 0.39 + x * 0.021 + math.sin(x * 0.08))) ** 5
                reflection = math.exp(-2.8 * across * across) * streak * 0.72
                color = _blend(color, (245, 184, 137), reflection)

            # Island ridges overlap the horizon and softly frame the inlet.
            for layer in (0, 1):
                ridge = _mountain_line(x, layer)
                if ridge is not None and ridge <= y < sea_line + 1:
                    color = near_ink if layer else far_ink

            boat = _boat_color(x, y)
            if boat is not None:
                color = boat

            # Fine, low-contrast pigment grain gives the illustration a paper feel.
            color = tuple(_clamp(channel + rng.randint(-5, 5)) for channel in color)
            offset = x * 3
            row[offset : offset + 3] = bytes(color)
        scanlines.append(b"\x00" + row)

    def chunk(kind: bytes, payload: bytes) -> bytes:
        return struct.pack(">I", len(payload)) + kind + payload + struct.pack(">I", zlib.crc32(kind + payload) & 0xFFFFFFFF)

    ihdr = struct.pack(">2I5B", WIDTH, HEIGHT, 8, 2, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(b"".join(scanlines), 8)) + chunk(b"IEND", b"")


def _xhtml(title: str, paragraphs: tuple[str, str]) -> bytes:
    return f'''<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.1//EN" "http://www.w3.org/TR/xhtml11/DTD/xhtml11.dtd">
<html xmlns="http://www.w3.org/1999/xhtml" xml:lang="zh-CN">
  <head><title>{title}</title></head>
  <body>
    <h1>{title}</h1>
    <p>{paragraphs[0]}</p>
    <p>{paragraphs[1]}</p>
    <img src="{IMAGE_HREF}" alt="夕阳映照着海面、远山与一叶小舟" />
  </body>
</html>
'''.encode("utf-8")


def _opf() -> bytes:
    items = "\n".join(
        f'    <item id="chapter{number}" href="Text/chapter{number}.xhtml" media-type="application/xhtml+xml" />'
        for number in range(1, len(CHAPTERS) + 1)
    )
    spine = "\n".join(f'    <itemref idref="chapter{number}" />' for number in range(1, len(CHAPTERS) + 1))
    return f'''<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="BookId" xml:lang="zh-CN">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:identifier id="BookId">urn:uuid:2e78f10e-43bc-4fb1-9b1a-8c6215c7d064</dc:identifier>
    <dc:title>潮汐来信</dc:title>
    <dc:language>zh-CN</dc:language>
    <dc:creator>原创测试文本</dc:creator>
  </metadata>
  <manifest>
    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml" />
    <item id="cover-art" href="Images/tidal-sunset.png" media-type="image/png" />
{items}
  </manifest>
  <spine toc="ncx">
{spine}
  </spine>
</package>
'''.encode("utf-8")


def _ncx() -> bytes:
    points = "\n".join(
        f'''    <navPoint id="navPoint-{number}" playOrder="{number}">
      <navLabel><text>{title}</text></navLabel>
      <content src="Text/chapter{number}.xhtml" />
    </navPoint>'''
        for number, (title, _, _) in enumerate(CHAPTERS, start=1)
    )
    return f'''<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE ncx PUBLIC "-//NISO//DTD ncx 2005-1//EN" "http://www.daisy.org/z3986/2005/ncx-2005-1.dtd">
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1" xml:lang="zh-CN">
  <head><meta name="dtb:uid" content="urn:uuid:2e78f10e-43bc-4fb1-9b1a-8c6215c7d064" /></head>
  <docTitle><text>潮汐来信</text></docTitle>
  <navMap>
{points}
  </navMap>
</ncx>
'''.encode("utf-8")


def _container() -> bytes:
    return b'''<?xml version="1.0" encoding="UTF-8"?>
<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml" /></rootfiles>
</container>
'''


def validate_epub(path: Path) -> tuple[int, int]:
    with zipfile.ZipFile(path) as epub:
        names = epub.namelist()
        expected = {
            "mimetype",
            "META-INF/container.xml",
            "OEBPS/content.opf",
            "OEBPS/toc.ncx",
            "OEBPS/Images/tidal-sunset.png",
            *(f"OEBPS/Text/chapter{number}.xhtml" for number in range(1, 4)),
        }
        if set(names) != expected or names[0] != "mimetype":
            raise ValueError(f"unexpected EPUB structure: {names}")
        if epub.getinfo("mimetype").compress_type != zipfile.ZIP_STORED:
            raise ValueError("EPUB mimetype must be the first uncompressed entry")
        if any(info.flag_bits & 1 for info in epub.infolist()):
            raise ValueError("encrypted ZIP members are not allowed")
        if epub.testzip() is not None:
            raise ValueError("ZIP integrity check failed")
        if epub.read("mimetype") != b"application/epub+zip":
            raise ValueError("incorrect EPUB mimetype")

        ns = {"x": "http://www.w3.org/1999/xhtml"}
        for number, (title, _, _) in enumerate(CHAPTERS, start=1):
            root = ET.fromstring(epub.read(f"OEBPS/Text/chapter{number}.xhtml"))
            if root.find("x:body/x:h1", ns).text != title:
                raise ValueError(f"chapter {number} is missing its title")
            paragraphs = root.findall("x:body/x:p", ns)
            if len(paragraphs) != 2 or any(not (35 <= len(p.text or "") <= 65) for p in paragraphs):
                raise ValueError(f"chapter {number} must contain two short paragraphs")
            image = root.find("x:body/x:img", ns)
            if image is None or image.attrib.get("src") != IMAGE_HREF:
                raise ValueError(f"chapter {number} must reference the shared illustration relatively")
        ET.fromstring(epub.read("OEBPS/content.opf"))
        ET.fromstring(epub.read("OEBPS/toc.ncx"))
        ET.fromstring(epub.read("META-INF/container.xml"))

        png = epub.read("OEBPS/Images/tidal-sunset.png")
        if png[:8] != b"\x89PNG\r\n\x1a\n":
            raise ValueError("illustration is not a PNG")
        width, height = struct.unpack(">2I", png[16:24])
        if (width, height) != (WIDTH, HEIGHT):
            raise ValueError(f"unexpected PNG dimensions: {width}x{height}")
        if not MIN_PNG_BYTES < len(png) < MAX_PNG_BYTES:
            raise ValueError(f"PNG size must be between 160 and 550 KiB; got {len(png)} bytes")
        return width, height


def build(output: Path) -> None:
    png = make_png()
    output.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(output, "w", allowZip64=False) as epub:
        mimetype = zipfile.ZipInfo("mimetype")
        mimetype.compress_type = zipfile.ZIP_STORED
        epub.writestr(mimetype, b"application/epub+zip")
        epub.writestr("META-INF/container.xml", _container())
        epub.writestr("OEBPS/content.opf", _opf())
        epub.writestr("OEBPS/toc.ncx", _ncx())
        for number, (title, first, second) in enumerate(CHAPTERS, start=1):
            epub.writestr(f"OEBPS/Text/chapter{number}.xhtml", _xhtml(title, (first, second)))
        epub.writestr("OEBPS/Images/tidal-sunset.png", png)
    width, height = validate_epub(output)
    print(f"Created {output} ({output.stat().st_size:,} bytes); illustration {width}x{height}, {len(png):,} bytes")


def main(argv: list[str]) -> int:
    if len(argv) != 2:
        print("Usage: python3 make_fixture.py output.epub", file=sys.stderr)
        return 2
    build(Path(argv[1]))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
