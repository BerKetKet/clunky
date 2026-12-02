#!/usr/bin/env python3
"""Deterministic EPUB fixture generator for Azath / kfx_converter tests."""

import argparse
import hashlib
import os
import struct
import zipfile
import zlib

FIXED_DT = (2026, 1, 1, 0, 0, 0)


def write_zip_entry(zf: zipfile.ZipFile, name: str, data: bytes, compress_type: int = zipfile.ZIP_DEFLATED) -> None:
    zi = zipfile.ZipInfo(filename=name, date_time=FIXED_DT)
    zi.compress_type = compress_type
    zi.external_attr = 0o644 << 16
    zf.writestr(zi, data)


def make_png(width: int, height: int, rgb: tuple[int, int, int]) -> bytes:
    """Create a minimal valid deterministic RGB PNG."""
    def chunk(tag: bytes, payload: bytes) -> bytes:
        crc = zlib.crc32(tag + payload) & 0xFFFFFFFF
        return struct.pack(">I", len(payload)) + tag + payload + struct.pack(">I", crc)

    row = b"\x00" + bytes(rgb) * width
    raw = row * height
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", ihdr)
        + chunk(b"IDAT", zlib.compress(raw, level=1))
        + chunk(b"IEND", b"")
    )


def build_epub(
    out_path: str,
    title: str,
    author: str | None,
    uid: str,
    isbn: str | None = None,
    lang: str = "en",
    body_html: str = "<h1>Chapter 1</h1><p>Deterministic fixture body text.</p>",
    extra_images: list[tuple[str, bytes]] | None = None,
) -> None:
    meta_lines = [
        f'<dc:title>{title}</dc:title>',
        f'<dc:language>{lang}</dc:language>',
        f'<dc:identifier id="bookid">{uid}</dc:identifier>',
    ]
    if author is not None:
        meta_lines.append(f'<dc:creator>{author}</dc:creator>')
    if isbn is not None:
        meta_lines.append(f'<dc:identifier id="isbn">urn:isbn:{isbn}</dc:identifier>')

    manifest_items = [
        '<item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>',
        '<item id="chap1" href="chap1.xhtml" media-type="application/xhtml+xml"/>',
    ]
    for idx, (img_name, _) in enumerate(extra_images or []):
        manifest_items.append(
            f'<item id="img{idx}" href="{img_name}" media-type="image/png"/>'
        )

    opf = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="bookid">\n'
        '  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">\n'
        + "\n".join(f"    {line}" for line in meta_lines)
        + '\n  </metadata>\n'
        '  <manifest>\n'
        + "\n".join(f"    {item}" for item in manifest_items)
        + '\n  </manifest>\n'
        '  <spine toc="ncx">\n'
        '    <itemref idref="chap1"/>\n'
        '  </spine>\n'
        '</package>\n'
    )

    ncx = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">\n'
        f'  <head><meta name="dtb:uid" content="{uid}"/></head>\n'
        f'  <docTitle><text>{title}</text></docTitle>\n'
        '  <navMap><navPoint id="np1" playOrder="1"><navLabel><text>Chapter 1</text></navLabel>'
        '<content src="chap1.xhtml"/></navPoint></navMap>\n'
        '</ncx>\n'
    )

    xhtml = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        '<html xmlns="http://www.w3.org/1999/xhtml">\n'
        f'<head><title>{title}</title></head>\n'
        f'<body>{body_html}</body>\n'
        '</html>\n'
    )

    container = (
        '<?xml version="1.0"?>\n'
        '<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">\n'
        '  <rootfiles>\n'
        '    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>\n'
        '  </rootfiles>\n'
        '</container>\n'
    )

    with zipfile.ZipFile(out_path, "w") as zf:
        write_zip_entry(zf, "mimetype", b"application/epub+zip", compress_type=zipfile.ZIP_STORED)
        write_zip_entry(zf, "META-INF/container.xml", container.encode("utf-8"))
        write_zip_entry(zf, "OEBPS/content.opf", opf.encode("utf-8"))
        write_zip_entry(zf, "OEBPS/toc.ncx", ncx.encode("utf-8"))
        write_zip_entry(zf, "OEBPS/chap1.xhtml", xhtml.encode("utf-8"))
        for img_name, img_bytes in extra_images or []:
            write_zip_entry(zf, f"OEBPS/{img_name}", img_bytes, compress_type=zipfile.ZIP_STORED)


def make_100mb_image_heavy_epub(out_path: str) -> None:
    """Create a >100 MB EPUB with 5 distinct referenced PNG images (~21 MB each)."""
    target_per_image = 21 * 1024 * 1024
    images: list[tuple[str, bytes]] = []
    img_tags: list[str] = []
    for i in range(5):
        base_png = make_png(32, 32, (40 * i + 20, 120, 240 - 40 * i))
        # Deterministic trailing payload chunk after IEND so zip_stored yields >100 MB total
        pad_len = max(0, target_per_image - len(base_png))
        marker = f"FIXTURE_IMG_{i:02d}_".encode("ascii")
        pad = (marker * ((pad_len // len(marker)) + 1))[:pad_len]
        name = f"images/plate_{i}.png"
        images.append((name, base_png + pad))
        img_tags.append(f'<p><img src="{name}" alt="Plate {i}"/></p>')

    build_epub(
        out_path=out_path,
        title="Deterministic Image Heavy 100MB Fixture",
        author="Azath Fixture Suite",
        uid="fixture-image-heavy-100mb-v1",
        isbn="9780000000002",
        body_html="<h1>Gallery</h1>\n" + "\n".join(img_tags),
        extra_images=images,
    )


def main() -> None:
    parser = argparse.ArgumentParser(description="Generate deterministic Round 170 EPUB fixtures.")
    parser.add_argument("--out-dir", required=True, help="Output directory for generated EPUBs.")
    args = parser.parse_args()

    os.makedirs(args.out_dir, exist_ok=True)

    build_epub(
        os.path.join(args.out_dir, "small.epub"),
        title="Small Deterministic Fixture",
        author="Jane Doe",
        uid="fixture-small-v1",
        isbn="9780000000001",
    )
    make_100mb_image_heavy_epub(os.path.join(args.out_dir, "image_heavy_100mb.epub"))
    build_epub(
        os.path.join(args.out_dir, "accented_author.epub"),
        title="L'Étranger",
        author="José García Márquez",
        uid="fixture-accented-author-v1",
        isbn="9780000000003",
        lang="fr",
    )
    build_epub(
        os.path.join(args.out_dir, "amharic_title.epub"),
        title="ፍቅር እስከ መቃብር",
        author="Haddis Alemayehu",
        uid="fixture-amharic-title-v1",
        isbn="9780000000004",
        lang="am",
    )
    build_epub(
        os.path.join(args.out_dir, "no_author.epub"),
        title="Anonymous Monograph",
        author=None,
        uid="fixture-no-author-v1",
        isbn="9780000000005",
    )
    build_epub(
        os.path.join(args.out_dir, "no_isbn.epub"),
        title="No ISBN Essay",
        author="Ada Lovelace",
        uid="fixture-no-isbn-v1",
        isbn=None,
    )
    with open(os.path.join(args.out_dir, "corrupt.epub"), "wb") as f:
        f.write(b"NOT_A_VALID_EPUB_ARCHIVE_CORRUPT_HEADER_0000")
    build_epub(
        os.path.join(args.out_dir, "duplicate_a.epub"),
        title="Duplicate Title Fixture",
        author="Same Author",
        uid="fixture-duplicate-a-v1",
        isbn="9780000000008",
        body_html="<h1>Copy A</h1><p>Variant A content.</p>",
    )
    build_epub(
        os.path.join(args.out_dir, "duplicate_b.epub"),
        title="Duplicate Title Fixture",
        author="Same Author",
        uid="fixture-duplicate-b-v1",
        isbn="9780000000009",
        body_html="<h1>Copy B</h1><p>Variant B content.</p>",
    )

    for fname in sorted(os.listdir(args.out_dir)):
        if fname.endswith(".epub"):
            fpath = os.path.join(args.out_dir, fname)
            h = hashlib.sha256()
            with open(fpath, "rb") as f:
                while True:
                    chunk = f.read(1024 * 1024)
                    if not chunk:
                        break
                    h.update(chunk)
            print(f"{h.hexdigest()}  {os.path.getsize(fpath):>10d}  {fname}")


if __name__ == "__main__":
    main()
