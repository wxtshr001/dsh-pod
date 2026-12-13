import json
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

import import_epub


PNG = b"\x89PNG\r\n\x1a\n" + b"test-png-data"
CONTAINER = b'''<?xml version="1.0"?>
<container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0">
  <rootfiles><rootfile full-path="OPS/package.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>'''
PACKAGE = b'''<?xml version="1.0"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Sample Book</dc:title></metadata>
  <manifest>
    <item id="chapter" href="Text/chapter.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine><itemref idref="chapter"/></spine>
</package>'''


def make_epub(path: Path, extra=None, chapter=None, second_chapter=False):
    package = PACKAGE
    if second_chapter:
        package = package.replace(
            b"</manifest>",
            b'<item id="chapter2" href="Text/chapter2.xhtml" media-type="application/xhtml+xml"/></manifest>',
        ).replace(b"</spine>", b'<itemref idref="chapter2"/></spine>')
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("mimetype", "application/epub+zip", compress_type=zipfile.ZIP_STORED)
        archive.writestr("META-INF/container.xml", CONTAINER)
        archive.writestr("OPS/package.opf", package)
        archive.writestr(
            "OPS/Text/chapter.xhtml",
            chapter or b'''<?xml version="1.0"?>
<html xmlns="http://www.w3.org/1999/xhtml"><head><title>Chapter fallback</title></head>
<body><h1>Chapter One</h1><p>Hello <em>reader</em>.</p>
<p><img src="../Images/picture.png" alt="Cover"/>After image.</p></body></html>''',
        )
        if second_chapter:
            archive.writestr(
                "OPS/Text/chapter2.xhtml",
                b'<html><body><p>Second chapter</p><img src="../Images/picture.png" alt="Repeated"/></body></html>',
            )
        archive.writestr("OPS/Images/picture.png", PNG)
        if extra:
            for name, data in extra:
                archive.writestr(name, data)


class ImportEpubTests(unittest.TestCase):
    def test_imports_spine_text_and_nested_relative_image(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            epub = root / "sample.epub"
            output = root / "out"
            make_epub(epub)

            book_path = import_epub.import_epub(epub, output)
            book = json.loads(book_path.read_text(encoding="utf-8"))

            self.assertEqual(book["title"], "Sample Book")
            self.assertEqual(book["chapters"][0]["title"], "Chapter One")
            self.assertEqual(
                book["chapters"][0]["blocks"],
                [
                    {"text": "Chapter One"},
                    {"text": "Hello reader."},
                    {"image": "img-1.png", "alt": "Cover"},
                    {"text": "After image."},
                ],
            )
            self.assertEqual((output / "img-1.png").read_bytes(), PNG)

    def test_external_image_is_ignored_without_fetching(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            epub = root / "external.epub"
            chapter = b'''<html><body><p>Before</p>
<img src="https://example.invalid/image.png" alt="remote"/><p>After</p>
</body></html>'''
            make_epub(epub, chapter=chapter)

            output = root / "out"
            book = json.loads(import_epub.import_epub(epub, output).read_text(encoding="utf-8"))
            self.assertEqual(
                book["chapters"][0]["blocks"],
                [{"text": "Before"}, {"text": "After"}],
            )
            self.assertFalse((output / "img-1.png").exists())

    def test_reuses_image_across_chapters(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            epub = root / "repeated.epub"
            output = root / "out"
            make_epub(epub, second_chapter=True)

            book = json.loads(import_epub.import_epub(epub, output).read_text(encoding="utf-8"))
            first_image = next(block for block in book["chapters"][0]["blocks"] if "image" in block)
            second_image = next(block for block in book["chapters"][1]["blocks"] if "image" in block)

            self.assertEqual(first_image["image"], "img-1.png")
            self.assertEqual(second_image["image"], "img-1.png")
            self.assertEqual(sorted(path.name for path in output.iterdir()), ["book.json", "img-1.png"])

    def test_agent_index_opt_in_and_reused_directory(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            epub, output = root / "a.epub", root / "out"
            index = output / "agent-index.jsonl"
            make_epub(epub, second_chapter=True)
            with mock.patch("sys.stdout"):
                self.assertEqual(import_epub.main(["--agent-index", str(epub), str(output)]), 0)
            data = index.read_bytes()
            self.assertTrue(data.endswith(b"\n"))
            self.assertNotIn(b"\r", data)
            rows = [json.loads(line) for line in data.decode("utf-8").splitlines()]
            self.assertEqual(rows, [
                {"title": title, "text": text,
                 "route": {"kind": "reader.paragraph", "chapter": chapter, "block": block}}
                for title, text, chapter, block in [
                    ("Chapter One", "Hello reader.", 0, 1),
                    ("Chapter One", "After image.", 0, 3),
                    ("chapter2", "Second chapter", 1, 0),
                ]
            ])
            make_epub(epub, chapter=b"<body><p>Another book</p></body>")
            import_epub.import_epub(epub, output)
            self.assertFalse(index.exists())

    def test_agent_index_unicode_chunk_lengths_and_overlap(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            epub, output = root / "a.epub", root / "out"
            text = ('"浮标🌊\\' * 8500) + '终点'
            make_epub(epub, chapter=("<body><h1>渡船</h1><p>" + text + "</p></body>").encode())
            import_epub.import_epub(epub, output, agent_index=True)
            raw = (output / "agent-index.jsonl").read_bytes()
            self.assertIn("渡船".encode(), raw)
            parts = []
            for line in raw.decode().splitlines():
                self.assertLessEqual(len(line.encode("utf-16-le")) // 2, 16384)
                row = json.loads(line)
                self.assertEqual(row["route"], {"kind": "reader.paragraph", "chapter": 0, "block": 1})
                parts.append(row["text"])
            self.assertGreater(len(parts), 1)
            combined = parts[0]
            for part in parts[1:]:
                self.assertEqual(combined[-128:], part[:128])
                combined += part[128:]
            self.assertEqual(combined, text)

    def test_agent_index_empty_or_oversize_leaves_no_stale_file(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            epub, output = root / "a.epub", root / "out"
            index = output / "agent-index.jsonl"
            make_epub(epub)
            import_epub.import_epub(epub, output, agent_index=True)
            self.assertTrue(index.exists())
            with mock.patch.object(import_epub, "MAX_INDEX_BYTES", index.stat().st_size - 1):
                with self.assertRaisesRegex(import_epub.EpubError, "size limit"):
                    import_epub.import_epub(epub, output, agent_index=True)
            self.assertFalse(index.exists())
            make_epub(epub, chapter=b'<body><h1>Title</h1><p>   </p><img src="../Images/picture.png"/></body>')
            with self.assertRaisesRegex(import_epub.EpubError, "no searchable"):
                import_epub.import_epub(epub, output, agent_index=True)
            self.assertFalse(index.exists())

    def test_rejects_archive_path_traversal(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            epub = root / "unsafe.epub"
            make_epub(epub, extra=[("../escape.txt", b"no")])

            with self.assertRaisesRegex(import_epub.EpubError, "escapes the archive root"):
                import_epub.import_epub(epub, root / "out")
            self.assertFalse((root / "escape.txt").exists())

    def test_rejects_declared_uncompressed_size_over_limit(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            epub = root / "large.epub"
            make_epub(epub)

            with mock.patch.object(import_epub, "MAX_TOTAL_UNCOMPRESSED", 10):
                with self.assertRaisesRegex(import_epub.EpubError, "total uncompressed-size limit"):
                    import_epub.import_epub(epub, root / "out")

    def test_rejects_malformed_package_document(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            epub = root / "malformed.epub"
            with zipfile.ZipFile(epub, "w", compression=zipfile.ZIP_DEFLATED) as archive:
                archive.writestr("META-INF/container.xml", CONTAINER)
                archive.writestr("OPS/package.opf", b"<package>")

            with self.assertRaisesRegex(import_epub.EpubError, "Invalid EPUB package document"):
                import_epub.import_epub(epub, root / "out")


if __name__ == "__main__":
    unittest.main()
