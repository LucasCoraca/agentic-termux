"""The list of conversations."""
import time

from gi.repository import Gdk, GLib, Gtk, Pango

from . import items
from .items import VERTICAL

MAX_ROWS = 150


def ago(ms):
    seconds = time.time() - ms / 1000
    if seconds < 60:
        return "just now"
    for size, unit in ((3600, "m"), (86400, "h"), (604800, "d")):
        if seconds < size:
            return f"{int(seconds // {'m': 60, 'h': 3600, 'd': 86400}[unit])}{unit} ago"
    return time.strftime("%b %-d, %Y", time.localtime(ms / 1000))


class Row(Gtk.ListBoxRow):
    def __init__(self, header):
        super().__init__()
        box = Gtk.Box(orientation=VERTICAL, valign=Gtk.Align.CENTER, margin_top=6, margin_bottom=6, spacing=2)
        line = Gtk.Box(spacing=6)
        self._title = Gtk.Label(xalign=0, hexpand=True, ellipsize=Pango.EllipsizeMode.END)
        self._free = items.icon("unlock", 14, "tertiary")
        self._time = Gtk.Label(css_classes=["small", "secondary"])
        for widget in (self._title, self._free, self._time):
            line.append(widget)
        box.append(line)
        self._snippet = Gtk.Label(xalign=0, wrap=True, lines=2, ellipsize=Pango.EllipsizeMode.END,
                                  css_classes=["small", "secondary"], visible=False)
        box.append(self._snippet)
        self.set_child(box)
        self.set(header)

    def set(self, header):
        self.header = header
        self._title.set_text(header["title"] or "New conversation")
        self._free.set_visible(header["mode"] == "free")
        self._snippet.set_text(header.get("snippet", ""))
        self._snippet.set_visible(bool(header.get("snippet")))
        self.show_time()

    def show_time(self):
        h = self.header
        self._time.set_text("Needs permission" if h.get("waiting") else "Working…" if h.get("running") else ago(h["updatedAt"]))
        (self._time.add_css_class if h.get("running") and not h.get("waiting") else self._time.remove_css_class)("busy")


class Sidebar(Gtk.Box):
    def __init__(self, on_new, on_open, on_search, menu_for):
        super().__init__(orientation=VERTICAL, css_classes=["sidebar"])
        self._on_open = on_open
        self._on_search = on_search
        self._menu_for = menu_for
        self._headers = {}
        self._rows = {}
        self._found = None
        self._current = None
        self._search_source = 0

        top = Gtk.Box(margin_start=20, margin_end=12, margin_top=14, margin_bottom=12)
        top.append(Gtk.WindowControls(side=Gtk.PackType.START, css_classes=["start"]))
        top.append(Gtk.Label(label="Conversations", xalign=0, hexpand=True, css_classes=["sidebar-title"]))
        self.append(Gtk.WindowHandle(child=top))
        content = Gtk.Box(spacing=6, halign=Gtk.Align.CENTER)
        content.append(items.icon("new", 18))
        content.append(Gtk.Label(label="New conversation"))
        new = Gtk.Button(child=content, css_classes=["new"], margin_start=16, margin_end=16, margin_bottom=10, tooltip_text="Ctrl+N")
        new.connect("clicked", lambda *_: on_new())
        self.append(new)
        self.search = Gtk.Entry(css_classes=["search"], placeholder_text="Search conversations", margin_start=16, margin_end=16,
                                margin_bottom=8, primary_icon_name="oc-search-symbolic")
        self.search.connect("changed", self._search_changed)
        keys = Gtk.EventControllerKey()
        keys.connect("key-pressed", lambda _, key, *a: key == Gdk.KEY_Escape and (self.search.set_text("") or True))
        self.search.add_controller(keys)
        self.append(self.search)
        self._list = Gtk.ListBox(css_classes=["conversations"], margin_start=10, margin_end=10, activate_on_single_click=True)
        self._list.connect("row-activated", lambda _, row: self._on_open(row.header["id"]))
        self._list.set_placeholder(Gtk.Label(label="Nothing here yet", css_classes=["secondary", "small"], margin_top=12))
        press = Gtk.GestureClick(button=Gdk.BUTTON_SECONDARY)
        press.connect("pressed", self._context)
        self._list.add_controller(press)
        self.append(Gtk.ScrolledWindow(child=self._list, vexpand=True, hscrollbar_policy=Gtk.PolicyType.NEVER))
        GLib.timeout_add_seconds(60, self._tick)

    def _tick(self):
        for row in self._rows.values():
            row.show_time()
        return GLib.SOURCE_CONTINUE

    def set_all(self, headers):
        self._headers = {h["id"]: h for h in headers}
        self._rebuild()

    def update(self, header):
        old = self._headers.get(header["id"])
        self._headers[header["id"]] = header
        row = self._rows.get(header["id"])
        if self._found is None and (not row or old["updatedAt"] != header["updatedAt"]):
            first = self._list.get_row_at_index(0)
            if not row or first is not row:
                self._rebuild()
                return
        if row:
            row.set({**header, "snippet": row.header.get("snippet", "")})

    def remove(self, conversation):
        self._headers.pop(conversation, None)
        self._rebuild()

    def header(self, conversation):
        return self._headers.get(conversation)

    def recent_folders(self):
        """Folders of the newest conversations."""
        newest = sorted(self._headers.values(), key=lambda h: -h["updatedAt"])
        return list(dict.fromkeys(h["workDir"] for h in newest))[:5]

    def select(self, conversation):
        self._current = conversation
        row = self._rows.get(conversation)
        if row:
            self._list.select_row(row)
        else:
            self._list.unselect_all()

    def _rebuild(self):
        shown = self._found
        if shown is None:
            shown = sorted(self._headers.values(), key=lambda h: -h["updatedAt"])
        self._list.remove_all()
        self._rows = {}
        for header in shown[:MAX_ROWS]:  # Search finds the rest.
            row = Row(header)
            self._rows[header["id"]] = row
            self._list.append(row)
        self.select(self._current)

    def _search_changed(self, *_):
        if self._search_source:
            GLib.source_remove(self._search_source)
        self._search_source = GLib.timeout_add(150, self._search)

    def _search(self):
        self._search_source = 0
        query = self.search.get_text().strip()
        if not query:
            self._found = None
            self._rebuild()
        else:
            self._on_search(query, lambda found: self._show_found(query, found))
        return GLib.SOURCE_REMOVE

    def _show_found(self, query, found):
        if query == self.search.get_text().strip():
            self._found = found
            self._rebuild()

    def _context(self, gesture, n, x, y):
        row = self._list.get_row_at_y(int(y))
        if row:
            menu = Gtk.PopoverMenu(menu_model=self._menu_for(row.header["id"]), has_arrow=False, halign=Gtk.Align.START)
            menu.set_parent(self._list)
            rect = Gdk.Rectangle()
            rect.x, rect.y = int(x), int(y)
            menu.set_pointing_to(rect)
            menu.connect("closed", lambda *_: GLib.idle_add(menu.unparent))
            menu.popup()
