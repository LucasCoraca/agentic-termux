"""Reads files for previews and miniatures. Everything here may take a while: run it with `work`."""
import os
import re
import subprocess
import zipfile
from concurrent.futures import ThreadPoolExecutor

from gi.repository import Gdk, GdkPixbuf, GLib

from .file_links import extension

IMAGES = {"png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif", "ico", "tif", "tiff"}
MARKDOWN = {"md", "markdown", "mdx"}
WEB = {"html", "htm", "xhtml", "svg"}
OFFICE = {"docx", "docm", "dotx", "dotm", "xlsx", "xlsm", "xltx", "xltm", "pptx", "pptm", "ppsx", "ppsm", "potx", "potm"}
OLD_OFFICE = {"doc", "xls", "ppt", "pps", "dot", "xlt", "pot"}
MAX_TEXT = 512 * 1024
MAX_LINES = 5000
MAX_LINE = 2000
MAX_SIDE = 2048

_pool = ThreadPoolExecutor(3, "previews")


def work(function, done):
    """Runs `function` on another thread, then `done(result, error)` on the UI's."""
    def run():
        try:
            answer = (function(), None)
        except Exception as e:  # Whatever a damaged file causes is shown in its place.
            answer = (None, getattr(e, "message", None) or str(e) or type(e).__name__)
        GLib.idle_add(lambda: done(*answer) and False)
    _pool.submit(run)


class Missing(Exception):
    """A program this needs is not installed."""


def _run(*command):
    try:
        return subprocess.run(command, capture_output=True, timeout=30, check=True).stdout
    except FileNotFoundError:
        raise Missing("Install poppler-utils to see PDF files here: sudo apt install poppler-utils") from None
    except subprocess.CalledProcessError as e:
        raise ValueError(e.stderr.decode(errors="replace").strip().split("\n")[-1] or "not a readable file") from None


def read_text(path):
    """(text, lines, cut), or None when it looks binary."""
    with open(path, "rb") as file:
        data = file.read(MAX_TEXT)
        cut = bool(file.read(1))
    if b"\0" in data[:8000]:
        return None
    text = data.decode("utf-8", "replace").replace("\r\n", "\n")
    lines = text.split("\n")
    if cut and len(lines) > 1:
        lines.pop()  # Do not end in the middle of a line.
    elif lines[-1] == "" and len(lines) > 1:
        lines.pop()
    if len(lines) > MAX_LINES:
        cut = True
        del lines[MAX_LINES:]
    for i, line in enumerate(lines):
        if len(line) > MAX_LINE:  # Minified code: one line of 100 KB takes seconds to lay out.
            cut = True
            lines[i] = line[:MAX_LINE] + " …"
    return "\n".join(lines), len(lines), cut


def image(path, side=MAX_SIDE):
    """A picture upright and at most `side` pixels: (texture, width and height of the original)."""
    kind, width, height = GdkPixbuf.Pixbuf.get_file_info(path)
    if not kind:
        raise ValueError("not a readable picture")
    if max(width, height) > side:
        pixbuf = GdkPixbuf.Pixbuf.new_from_file_at_size(path, side, side)
    else:
        pixbuf = GdkPixbuf.Pixbuf.new_from_file(path)
    pixbuf = pixbuf.apply_embedded_orientation() or pixbuf
    return texture(pixbuf), width, height


def texture(pixbuf):
    kind = Gdk.MemoryFormat.R8G8B8A8 if pixbuf.get_has_alpha() else Gdk.MemoryFormat.R8G8B8
    return Gdk.MemoryTexture.new(pixbuf.get_width(), pixbuf.get_height(), kind, pixbuf.read_pixel_bytes(), pixbuf.get_rowstride())


def animation(path):
    """The moving picture in the file, or None if it stands still or is too large to keep in memory."""
    if os.path.getsize(path) > 20_000_000:
        return None
    moving = GdkPixbuf.PixbufAnimation.new_from_file(path)
    return None if moving.is_static_image() else moving


def pdf_pages(path):
    """Width and height of every page."""
    out = _run("pdfinfo", "-f", "1", "-l", "9999", path).decode(errors="replace")
    pages = []
    for size in re.finditer(r"^Page +\d+ size: +([\d.]+) x ([\d.]+).*\n(?:Page +\d+ rot: +(\d+))?", out, re.M):
        w, h = float(size[1]), float(size[2])
        pages.append((h, w) if size[3] in ("90", "270") else (w, h))
    if not pages:
        raise ValueError("not a readable PDF")
    return pages


def pdf_page(path, number, width):
    n = str(number)
    data = _run("pdftocairo", "-png", "-singlefile", "-f", n, "-l", n, "-scale-to-x", str(width), "-scale-to-y", "-1", path, "-")
    return Gdk.Texture.new_from_bytes(GLib.Bytes.new(data))


def saved_thumbnail(path):
    """The miniature that PowerPoint and some others save in the file."""
    with zipfile.ZipFile(path) as archive:
        for entry in archive.infolist():
            if re.fullmatch(r"docprops/thumbnail\.(jpe?g|png)", entry.filename.lower()) and entry.file_size < 4_000_000:
                shown = Gdk.Texture.new_from_bytes(GLib.Bytes.new(archive.read(entry)))
                # Tiny placeholders look worse than text.
                return shown if max(shown.get_width(), shown.get_height()) >= 96 else None


def has_thumbnail(path):
    ext = extension(path)
    return ext in IMAGES or ext == "pdf" or ext in OFFICE


def thumbnail(path, side):
    """A small texture of the file, or None when only its text can be shown."""
    ext = extension(path)
    if ext in IMAGES:
        return image(path, side)[0]
    if ext == "pdf":
        return pdf_page(path, 1, side)
    return saved_thumbnail(path) if ext in OFFICE else None
