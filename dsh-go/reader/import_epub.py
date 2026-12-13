#!/usr/bin/env python3
"""Import an EPUB into a small, plain-text chapter JSON format."""

from __future__ import annotations

import argparse
import html.parser
import json
import os
import posixpath
import re
import sys
import tempfile
import urllib.parse
import zipfile
from pathlib import Path
from typing import Dict, List, Optional, Tuple
import xml.etree.ElementTree as ET


MAX_ARCHIVE_SIZE = 256 * 1024 * 1024
MAX_MEMBER_SIZE = 64 * 1024 * 1024
MAX_TOTAL_UNCOMPRESSED = 256 * 1024 * 1024
MAX_ENTRIES = 5000
MAX_COMPRESSION_RATIO = 2000
CHUNK_SIZE = 64 * 1024
MAX_INDEX_BYTES = 8 * 1024 * 1024
MAX_INDEX_LINE = 16384  # Java String.length(), in UTF-16 code units
INDEX_OVERLAP = 128  # Keep a query crossing a chunk boundary searchable.


class EpubError(ValueError):
    """Raised for unsupported or unsafe EPUB input."""


def _local_name(tag: str) -> str:
    return tag.rsplit("}", 1)[-1].split(":")[-1]


def _canonical_member_path(path: str, *, allow_empty: bool = False, allow_parent: bool = False) -> str:
    """Validate an archive-relative POSIX path and return its normalized form."""
    if not path and allow_empty:
        return ""
    if not path or "\x00" in path:
        raise EpubError("EPUB contains an empty or invalid path")
    path = path.replace("\\", "/")
    if path.startswith("/") or re.match(r"^[A-Za-z]:", path):
        raise EpubError("EPUB contains an absolute path")

    parts = []
    for part in path.split("/"):
        if part in ("", "."):
            continue
        if part == "..":
            if not parts:
                raise EpubError("EPUB path escapes the archive root")
            if not allow_parent:
                raise EpubError("EPUB archive path contains traversal")
            parts.pop()
        else:
            parts.append(part)
    if not parts:
        if allow_empty:
            return ""
        raise EpubError("EPUB contains an invalid path")
    return "/".join(parts)


def _resolve_reference(base_path: str, reference: str) -> Optional[str]:
    """Resolve a package/XHTML URI; return None for external or empty refs."""
    parsed = urllib.parse.urlsplit(reference)
    if parsed.scheme or parsed.netloc or not parsed.path:
        return None
    decoded_path = urllib.parse.unquote(parsed.path)
    combined = posixpath.join(posixpath.dirname(base_path), decoded_path)
    try:
        return _canonical_member_path(combined, allow_empty=True, allow_parent=True)
    except EpubError:
        return None


class _SafeArchive:
    def __init__(self, archive: zipfile.ZipFile):
        self.archive = archive
        self.members: Dict[str, zipfile.ZipInfo] = {}
        self.actual_bytes_read = 0
        infos = archive.infolist()
        if len(infos) > MAX_ENTRIES:
            raise EpubError("EPUB has too many archive entries")

        declared_total = 0
        for info in infos:
            is_dir = info.is_dir()
            raw_name = info.filename[:-1] if is_dir and info.filename.endswith("/") else info.filename
            canonical = _canonical_member_path(raw_name)
            if canonical in self.members:
                raise EpubError("EPUB contains duplicate archive paths")
            if not is_dir:
                mode = (info.external_attr >> 16) & 0xFFFF
                if mode and (mode & 0o170000) == 0o120000:
                    raise EpubError("EPUB contains a symbolic link")
                if info.file_size < 0 or info.file_size > MAX_MEMBER_SIZE:
                    raise EpubError("EPUB member exceeds the size limit")
                declared_total += info.file_size
                if info.compress_size == 0 and info.file_size:
                    raise EpubError("EPUB contains an invalid compressed member")
                if info.compress_size and info.file_size / info.compress_size > MAX_COMPRESSION_RATIO:
                    raise EpubError("EPUB member exceeds the compression-ratio limit")
                self.members[canonical] = info
        if declared_total > MAX_TOTAL_UNCOMPRESSED:
            raise EpubError("EPUB exceeds the total uncompressed-size limit")

    def read(self, path: str) -> bytes:
        info = self.members.get(path)
        if info is None:
            raise EpubError("EPUB is missing a referenced file: " + path)
        output = bytearray()
        try:
            with self.archive.open(info, "r") as stream:
                while True:
                    chunk = stream.read(CHUNK_SIZE)
                    if not chunk:
                        break
                    output.extend(chunk)
                    self.actual_bytes_read += len(chunk)
                    if len(output) > MAX_MEMBER_SIZE:
                        raise EpubError("EPUB member exceeds the size limit")
                    if self.actual_bytes_read > MAX_TOTAL_UNCOMPRESSED:
                        raise EpubError("EPUB exceeds the total uncompressed-size limit")
        except (zipfile.BadZipFile, RuntimeError, OSError) as exc:
            raise EpubError("Unable to read EPUB member: " + path) from exc
        return bytes(output)


class _XhtmlReader(html.parser.HTMLParser):
    BLOCK_TAGS = {
        "address", "article", "aside", "blockquote", "div", "dl", "dt", "dd",
        "figcaption", "figure", "footer", "header", "h1", "h2", "h3", "h4",
        "h5", "h6", "hr", "li", "main", "ol", "p", "pre", "section", "table",
        "tbody", "td", "tfoot", "th", "thead", "tr", "ul",
    }
    VOID_TAGS = {"area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr"}
    IGNORED_TAGS = {"script", "style", "noscript", "template"}

    def __init__(self, source_path: str, add_image):
        super().__init__(convert_charrefs=True)
        self.source_path = source_path
        self.add_image = add_image
        self.blocks: List[dict] = []
        self.text_buffer: List[str] = []
        self.head_depth = 0
        self.body_depth = 0
        self.body_seen = False
        self.skip_depth = 0
        self.document_title: List[str] = []
        self.heading_title: List[str] = []
        self.heading_tag: Optional[str] = None
        self.capturing_document_title = False

    def _in_content(self) -> bool:
        return self.head_depth == 0 and (self.body_depth > 0 or not self.body_seen)

    def _flush_text(self) -> None:
        text = " ".join("".join(self.text_buffer).split())
        self.text_buffer.clear()
        if text:
            self.blocks.append({"text": text})

    def handle_starttag(self, tag: str, attrs) -> None:
        tag = tag.lower()
        attributes = dict(attrs)
        if self.skip_depth:
            if tag not in self.VOID_TAGS:
                self.skip_depth += 1
            return
        if tag in self.IGNORED_TAGS:
            self.skip_depth = 1
            return
        if tag == "head":
            self.head_depth += 1
            return
        if tag == "body":
            self.body_seen = True
            self.body_depth += 1
            return
        if tag == "title" and self.head_depth:
            self.capturing_document_title = True
            return
        if self.head_depth:
            return
        if tag in {"h1", "h2", "h3", "h4", "h5", "h6"} and self.heading_tag is None and self._in_content():
            self.heading_tag = tag
            self.heading_title = []
        if not self._in_content():
            return
        if tag in self.BLOCK_TAGS:
            self._flush_text()
        if tag == "br":
            self.text_buffer.append(" ")
        elif tag == "img":
            self._flush_text()
            image_block = self.add_image(self.source_path, attributes.get("src", ""), attributes.get("alt", ""))
            if image_block is not None:
                self.blocks.append(image_block)

    def handle_startendtag(self, tag: str, attrs) -> None:
        self.handle_starttag(tag, attrs)
        if tag.lower() not in self.VOID_TAGS:
            self.handle_endtag(tag)

    def handle_endtag(self, tag: str) -> None:
        tag = tag.lower()
        if self.skip_depth:
            self.skip_depth -= 1
            return
        if tag == "head" and self.head_depth:
            self.head_depth -= 1
            return
        if tag == "body" and self.body_depth:
            self.body_depth -= 1
            return
        if tag == "title" and self.capturing_document_title:
            self.capturing_document_title = False
            return
        if tag == self.heading_tag:
            self.heading_tag = None
        if self.head_depth or not self._in_content():
            return
        if tag in self.BLOCK_TAGS:
            self._flush_text()

    def handle_data(self, data: str) -> None:
        if self.skip_depth:
            return
        if self.capturing_document_title:
            self.document_title.append(data)
        if self.heading_tag is not None and self._in_content():
            self.heading_title.append(data)
        if self._in_content():
            self.text_buffer.append(data)

    def finish(self) -> Tuple[List[dict], str]:
        self.close()
        self._flush_text()
        heading = " ".join("".join(self.heading_title).split())
        document_title = " ".join("".join(self.document_title).split())
        return self.blocks, heading or document_title


def _find_first(element: ET.Element, name: str) -> Optional[ET.Element]:
    for child in element.iter():
        if _local_name(child.tag) == name:
            return child
    return None


def _parse_xml(data: bytes, description: str) -> ET.Element:
    try:
        return ET.fromstring(data)
    except ET.ParseError as exc:
        raise EpubError("Invalid " + description) from exc


def _is_image_data(extension: str, data: bytes) -> bool:
    if extension == ".png":
        return data.startswith(b"\x89PNG\r\n\x1a\n")
    return extension in {".jpg", ".jpeg"} and data.startswith(b"\xff\xd8\xff")


def _agent_index(chapters: List[dict]) -> bytearray:
    data = bytearray()
    for chapter_index, chapter in enumerate(chapters):
        title = chapter["title"]
        for block_index, block in enumerate(chapter["blocks"]):
            text = block.get("text")
            if not text or not text.strip() or (block_index == 0 and text == title):
                continue
            route = {"kind": "reader.paragraph", "chapter": chapter_index, "block": block_index}
            start = 0
            while start < len(text):
                end = min(len(text), start + MAX_INDEX_LINE)
                # Measure the serialized row, including escaped quotes and surrogate pairs.
                while True:
                    row = {"title": title, "text": text[start:end], "route": route}
                    line = json.dumps(row, ensure_ascii=False, separators=(",", ":"))
                    if len(line.encode("utf-16-le")) <= MAX_INDEX_LINE * 2:
                        break
                    end = start + (end - start) // 2
                    if end - start <= INDEX_OVERLAP:
                        raise EpubError("Chapter title exceeds the agent index line limit")
                data.extend(line.encode("utf-8"))
                data.append(10)
                if len(data) > MAX_INDEX_BYTES:
                    raise EpubError("Agent index exceeds the 8 MiB size limit")
                if end == len(text):
                    break
                start = end - INDEX_OVERLAP
    if not data:
        raise EpubError("Cannot create agent index: no searchable paragraphs")
    return data


def import_epub(epub_path: os.PathLike, output_dir: os.PathLike, *, agent_index: bool = False) -> Path:
    epub_path = Path(epub_path)
    output_dir = Path(output_dir)
    try:
        archive_size = epub_path.stat().st_size
    except OSError as exc:
        raise EpubError("Unable to open EPUB: " + str(epub_path)) from exc
    if archive_size > MAX_ARCHIVE_SIZE:
        raise EpubError("EPUB archive exceeds the file-size limit")

    try:
        archive = zipfile.ZipFile(epub_path, "r")
    except (OSError, zipfile.BadZipFile) as exc:
        raise EpubError("Input is not a readable EPUB/ZIP archive") from exc

    with archive:
        safe_archive = _SafeArchive(archive)
        container = _parse_xml(safe_archive.read("META-INF/container.xml"), "EPUB container.xml")
        rootfile = next((node for node in container.iter() if _local_name(node.tag) == "rootfile"), None)
        if rootfile is None:
            raise EpubError("EPUB container.xml has no rootfile")
        package_path = _resolve_reference("", rootfile.attrib.get("full-path", ""))
        if not package_path:
            raise EpubError("EPUB package path is invalid or external")

        package = _parse_xml(safe_archive.read(package_path), "EPUB package document")
        manifest: Dict[str, Tuple[str, str]] = {}
        for item in package.iter():
            if _local_name(item.tag) != "item":
                continue
            item_id = item.attrib.get("id", "")
            href = item.attrib.get("href", "")
            media_type = item.attrib.get("media-type", "").lower()
            resolved = _resolve_reference(package_path, href)
            if item_id and resolved:
                manifest[item_id] = (resolved, media_type)

        spine = next((node for node in package.iter() if _local_name(node.tag) == "spine"), None)
        if spine is None:
            raise EpubError("EPUB package has no spine")

        metadata = next((node for node in package.iter() if _local_name(node.tag) == "metadata"), None)
        book_title = ""
        if metadata is not None:
            for node in metadata.iter():
                if _local_name(node.tag) == "title" and (node.text or "").strip():
                    book_title = " ".join(node.text.split())
                    break
        if not book_title:
            book_title = epub_path.stem

        assets: Dict[str, bytes] = {}
        asset_names: Dict[str, str] = {}
        image_number = 0

        def add_image(chapter_path: str, reference: str, alt: str) -> Optional[dict]:
            nonlocal image_number
            image_path = _resolve_reference(chapter_path, reference)
            if image_path is None or image_path not in safe_archive.members:
                return None
            extension = posixpath.splitext(urllib.parse.urlsplit(reference).path.lower())[1]
            if extension not in {".png", ".jpg", ".jpeg"}:
                return None
            filename = asset_names.get(image_path)
            if filename is None:
                image_data = safe_archive.read(image_path)
                if not _is_image_data(extension, image_data):
                    return None
                image_number += 1
                output_extension = ".jpg" if extension == ".jpeg" else extension
                filename = "img-{}{}".format(image_number, output_extension)
                assets[filename] = image_data
                asset_names[image_path] = filename
            return {"image": filename, "alt": alt or ""}

        chapters: List[dict] = []
        for itemref in spine:
            if _local_name(itemref.tag) != "itemref":
                continue
            idref = itemref.attrib.get("idref", "")
            item = manifest.get(idref)
            if item is None:
                raise EpubError("EPUB spine references an unknown manifest item")
            chapter_path, media_type = item
            if media_type not in {"application/xhtml+xml", "text/html"} and not chapter_path.lower().endswith((".xhtml", ".html", ".htm")):
                continue
            parser = _XhtmlReader(chapter_path, add_image)
            try:
                parser.feed(safe_archive.read(chapter_path).decode("utf-8-sig"))
                blocks, heading = parser.finish()
            except UnicodeDecodeError as exc:
                raise EpubError("Invalid XHTML chapter: " + chapter_path) from exc
            chapter_title = heading or posixpath.splitext(posixpath.basename(chapter_path))[0]
            chapters.append({"title": chapter_title, "blocks": blocks})

    output_dir.mkdir(parents=True, exist_ok=True)
    # Never pair a replacement book with a stale or partially written index.
    index_path = output_dir / "agent-index.jsonl"
    index_path.unlink(missing_ok=True)
    index = _agent_index(chapters) if agent_index else None
    for filename, data in assets.items():
        (output_dir / filename).write_bytes(data)
    book_path = output_dir / "book.json"
    book_path.write_text(json.dumps({"title": book_title, "chapters": chapters}, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    if index is not None:
        temporary = tempfile.NamedTemporaryFile(dir=output_dir, delete=False)
        pending = Path(temporary.name)
        try:
            with temporary:
                temporary.write(index)
            pending.replace(index_path)
        finally:
            pending.unlink(missing_ok=True)
    return book_path


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="Import an EPUB as plain-text chapter JSON.")
    parser.add_argument("epub", help="input EPUB file")
    parser.add_argument("outdir", help="directory for book.json and referenced images")
    parser.add_argument("--agent-index", action="store_true", help="also index paragraphs in agent-index.jsonl for local search")
    args = parser.parse_args(argv)
    try:
        book_path = import_epub(args.epub, args.outdir, agent_index=args.agent_index)
    except EpubError as exc:
        print("import_epub: {}".format(exc), file=sys.stderr)
        return 1
    print(str(book_path))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
