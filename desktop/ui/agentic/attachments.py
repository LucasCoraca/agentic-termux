"""Miniatures: files attached to a message, and what tools read or showed the model."""
import os
import re

from gi.repository import Gtk, Pango

from . import items, previews
from .file_links import extension, size
from .items import VERTICAL

TILE = 88
BANDS = {"x": "sheet", "p": "slides"}


def _open(widget, path):
    widget.get_root().open_file(path)


class Miniature(Gtk.Button):
    """A picture of a file, read when it first comes on screen. Opens the file on click."""

    def __init__(self, path, height, widest=2.0, narrowest=0.5, on_missing=None):
        super().__init__(css_classes=["miniature"], tooltip_text=os.path.basename(path), overflow=Gtk.Overflow.HIDDEN,
                         width_request=round(height * max(narrowest, min(1, widest))), height_request=height, valign=Gtk.Align.START)
        self._path, self._height = path, height
        self._limits = narrowest, widest
        self._on_missing = on_missing
        self._asked = False
        self.connect("clicked", lambda *_: _open(self, path))
        self.connect("map", self._load)

    def _load(self, *_):
        if not self._asked:
            self._asked = True
            side = self._height * 3 * self.get_scale_factor()
            previews.work(lambda: previews.thumbnail(self._path, side), self._show)

    def _show(self, texture, error):
        root = self.get_root()
        if texture:
            ratio = max(self._limits[0], min(self._limits[1], texture.get_width() / texture.get_height()))
            self.set_size_request(round(self._height * ratio), self._height)
            # In an overlay the picture's own size does not count, only the shape chosen above.
            frame = Gtk.Overlay()
            frame.add_overlay(Gtk.Picture(paintable=texture, content_fit=Gtk.ContentFit.COVER))
            self.set_child(frame)
        elif not error and root:  # A document without a saved picture: its first lines on a little page.
            root.call("file.text", self._show_text, path=self._path)
        else:
            self._failed()

    def _show_text(self, result, error):
        if error:
            self._failed()
            return
        ext = extension(self._path)
        self.set_size_request(round(self._height * (.75 if ext[0] == "d" else 4 / 3)), self._height)
        self.set_child(document(ext, result["text"]))

    def _failed(self):
        if self._on_missing:
            self._on_missing(self)
        else:
            self.set_child(items.icon("file", 20, "tertiary"))


def _clean(line):
    """A line of extracted text without its Markdown."""
    s = line.strip()
    if re.match(r"\|?\s*:?-{3,}", s) or re.match(r"(Presentation|Workbook|Document) with |Cells [A-Z]+\d+|Merged: |\[image\]", s):
        return ""
    s = re.sub(r"^#+\s*", "", s).replace("**", "").replace("`", "")
    s = re.sub(r"^[-*]\s+", "• ", s)
    return re.sub(r"\s*\|\s*", "   ", s.strip("| ")).strip() if s.startswith("|") else s


def document(ext, text):
    """A white page with a band that names the type, and the start of the text (or of the first sheet)."""
    page = Gtk.Box(orientation=VERTICAL, css_classes=["mini-page", BANDS.get(ext[0], "text")])
    page.append(Gtk.Label(label=ext.upper(), xalign=0, css_classes=["band"]))
    if ext[0] == "x":
        rows = []
        for line in text.split("\n"):
            if line.strip().startswith("|"):
                if not re.match(r"\|?\s*:?-{3,}", line.strip()):
                    rows.append([c.strip().replace("**", "") for c in line.strip().strip("|").split("|")][1:])
            elif rows:
                break
        rows = rows[1:8]  # Without the column letters.
        if rows:
            grid = Gtk.Grid(column_homogeneous=True, vexpand=True)
            for y, row in enumerate(rows):
                for x in range(min(5, max(map(len, rows)))):
                    grid.attach(Gtk.Label(label=row[x] if x < len(row) else "", xalign=0, ellipsize=Pango.EllipsizeMode.END,
                                          width_chars=1, css_classes=["cell-first"] if y == 0 else ["cell"]), x, y, 1, 1)
            page.append(grid)
            return _clip(page)
    lines = list(filter(None, map(_clean, text.split("\n"))))[:9]
    for i, line in enumerate(lines):
        page.append(Gtk.Label(label=line[:80], xalign=0, ellipsize=Pango.EllipsizeMode.END, width_chars=1,
                              css_classes=["line-first"] if i == 0 else ["line"]))
    return _clip(page)


def _clip(page):
    frame = Gtk.Overlay()
    frame.add_overlay(page)
    return frame


def attachment(path, on_remove=None):
    """A file attached to a message: small and removable in the message box, larger in the chat."""
    overlay = Gtk.Overlay(valign=Gtk.Align.START)
    if extension(path) in previews.IMAGES and os.path.exists(path):
        overlay.set_child(Miniature(path, 64, 1, 1) if on_remove else Miniature(path, 160, 1.9, .4))
    else:
        row = Gtk.Box(spacing=8, margin_start=10, margin_end=12 if not on_remove else 30)
        row.append(items.icon("file", 18, "tertiary"))
        texts = Gtk.Box(orientation=VERTICAL, valign=Gtk.Align.CENTER)
        texts.append(Gtk.Label(label=os.path.basename(path), xalign=0, ellipsize=Pango.EllipsizeMode.MIDDLE, max_width_chars=24,
                               css_classes=["small"]))
        try:
            texts.append(Gtk.Label(label="Folder" if os.path.isdir(path) else size(os.path.getsize(path)), xalign=0,
                                   css_classes=["tiny", "tertiary"]))
        except OSError:
            texts.append(Gtk.Label(label="No longer there", xalign=0, css_classes=["tiny", "tertiary"]))
        row.append(texts)
        chip = Gtk.Button(child=row, css_classes=["miniature"], tooltip_text=path, height_request=64 if on_remove else 52)
        chip.connect("clicked", lambda *_: _open(chip, path))
        overlay.set_child(chip)
    if on_remove:
        remove = Gtk.Button(child=items.icon("close", 12), css_classes=["remove"], tooltip_text="Remove", halign=Gtk.Align.END,
                            valign=Gtk.Align.START)
        remove.connect("clicked", lambda *_: on_remove())
        overlay.add_overlay(remove)
    return overlay


class Strip(Gtk.ScrolledWindow):
    """Attached files side by side; scrolls when there are too many."""

    def __init__(self, **options):
        self.row = Gtk.Box(spacing=6)
        super().__init__(child=self.row, vscrollbar_policy=Gtk.PolicyType.NEVER, propagate_natural_height=True,
                         propagate_natural_width=True, **options)

    def show_files(self, paths, on_remove=None):
        while child := self.row.get_first_child():
            self.row.remove(child)
        for path in paths:
            self.row.append(attachment(path, on_remove and (lambda p=path: on_remove(p))))


def tool_files(item, folder):
    """What to show under a tool's row: pictures it showed the model, else the document it read."""
    if item.get("images"):
        return [p for p in item["images"] if os.path.exists(p)]
    if item.get("name") == "read" and item.get("status") == "done":
        path = items.parse_args(item.get("args")).get("path")
        if isinstance(path, str) and previews.has_thumbnail(path):
            target = os.path.normpath(os.path.join(folder or "/", os.path.expanduser(path)))
            return [target] if os.path.isfile(target) else []
    return []


def tool_row(paths):
    row = Gtk.Box(spacing=8, margin_start=28, margin_top=2, margin_bottom=6)

    def missing(tile):
        row.remove(tile)
        row.set_visible(row.get_first_child() is not None)
    for path in paths:
        row.append(Miniature(path, TILE, on_missing=missing))
    return Gtk.ScrolledWindow(child=row, vscrollbar_policy=Gtk.PolicyType.NEVER, propagate_natural_height=True)


