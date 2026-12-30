"""Chooses the folder a conversation works in."""
import os

from gi.repository import Adw, Gio, GLib, Gtk, Pango

from . import items
from .file_links import display
from .items import VERTICAL
from .previews import work


def _folders(path):
    """Folders inside, hidden ones last."""
    with os.scandir(path) as scan:
        names = [e.name for e in scan if e.is_dir()]
    return sorted(names, key=lambda n: (n.startswith("."), n.casefold()))


class FolderDialog(Adw.Dialog):
    def __init__(self, start, recent, on_choose):
        super().__init__(title="Working folder", content_width=520, content_height=600)
        self._on_choose = on_choose
        self._folder = None
        view = Adw.ToolbarView()
        bar = Adw.HeaderBar()
        new = items.icon_button("new", "New folder", self._new_folder)
        new.get_child().set_from_icon_name("folder-new-symbolic")
        bar.pack_start(new)
        view.add_top_bar(bar)
        box = Gtk.Box(orientation=VERTICAL, spacing=10, margin_start=16, margin_end=16, margin_bottom=16)

        chips = Gtk.Box(spacing=6)
        home = os.path.expanduser("~")
        for path in dict.fromkeys([home, *recent]):
            if os.path.isdir(path):
                label = Gtk.Label(label="Home" if path == home else os.path.basename(path) or path, ellipsize=Pango.EllipsizeMode.END,
                                  max_width_chars=18)
                chip = Gtk.Button(child=label, css_classes=["chip"], tooltip_text=display(path))
                chip.connect("clicked", lambda _, p=path: self.go(p))
                chips.append(chip)
        box.append(Gtk.ScrolledWindow(child=chips, vscrollbar_policy=Gtk.PolicyType.NEVER, propagate_natural_height=True))

        self._path = Gtk.Entry(css_classes=["search", "mono"], input_purpose=Gtk.InputPurpose.URL)
        self._path.connect("activate", lambda *_: self._typed(self.go))
        self._path.connect("changed", lambda *_: self._path.remove_css_class("error"))
        box.append(self._path)

        self._names = Gtk.StringList()
        factory = Gtk.SignalListItemFactory()
        factory.connect("setup", self._row)
        factory.connect("bind", lambda _, item: item.get_child().get_last_child().set_text(
            "Parent folder" if item.get_item().get_string() == ".." else item.get_item().get_string()))
        self._list = Gtk.ListView(model=Gtk.NoSelection(model=self._names), factory=factory, single_click_activate=True,
                                  css_classes=["files"])
        self._list.connect("activate", lambda _, i: self.go(os.path.normpath(os.path.join(self._folder, self._names.get_string(i)))))
        self._note = Gtk.Label(css_classes=["small", "secondary"], visible=False)
        box.append(self._note)
        box.append(Gtk.ScrolledWindow(child=self._list, vexpand=True, hscrollbar_policy=Gtk.PolicyType.NEVER))

        buttons = Gtk.Box(spacing=8, homogeneous=True)
        browse = Gtk.Button(label="Browse…", css_classes=["neutral"])
        browse.connect("clicked", lambda *_: self._browse())
        use = Gtk.Button(label="Use this folder", css_classes=["primary"])
        use.connect("clicked", lambda *_: self._typed(self._choose))
        buttons.append(browse)
        buttons.append(use)
        box.append(buttons)
        view.set_content(box)
        self.set_child(view)

        self.go(start)

    def _row(self, _, item):
        row = Gtk.Box(spacing=12, margin_start=8, margin_end=8, height_request=38)
        row.append(items.icon("folder", 18, "folder"))
        row.append(Gtk.Label(xalign=0, ellipsize=Pango.EllipsizeMode.MIDDLE))
        item.set_child(row)

    def go(self, folder):
        """Shows a folder; one that is not there yet shows the nearest that is."""
        there = folder
        while not os.path.isdir(there):
            there = os.path.dirname(there)
        self._folder = there
        self._path.set_text(display(folder))
        self._path.set_position(-1)

        def done(names, error):
            if self._folder == there:
                up = [] if there == "/" else [".."]
                self._names.splice(0, self._names.get_n_items(), up + (names or []))
                self._note.set_visible(bool(error))
                self._note.set_text("This folder can't be read.")
        work(lambda: _folders(there), done)

    def _typed(self, use):
        text = os.path.expanduser(self._path.get_text().strip())
        path = os.path.normpath(os.path.join(self._folder, text))
        # The suggested ~/Agent is made when the conversation starts.
        if os.path.isdir(path) or use == self._choose and os.path.isdir(os.path.dirname(path)):
            use(path)
        else:
            self._path.add_css_class("error")
            self._path.set_tooltip_text("Folder not found")

    def _choose(self, path):
        self.close()
        self._on_choose(path)

    def _browse(self):
        def done(dialog, result):
            try:
                folder = dialog.select_folder_finish(result).get_path()
            except GLib.Error:
                return  # Closed without choosing.
            if folder:
                self._choose(folder)
        Gtk.FileDialog(title="Working folder", initial_folder=Gio.File.new_for_path(self._folder)).select_folder(self.get_root(), None, done)

    def _new_folder(self):
        entry = Gtk.Entry(placeholder_text="Folder name", activates_default=True)
        ask = Adw.AlertDialog(heading="New folder", body=f"In {display(self._folder)}", extra_child=entry, default_response="ok",
                              close_response="cancel")
        ask.add_response("cancel", "Cancel")
        ask.add_response("ok", "Create")
        ask.set_response_appearance("ok", Adw.ResponseAppearance.SUGGESTED)

        def answered(_, response):
            name = entry.get_text().strip()
            if response == "ok" and name and "/" not in name and name not in (".", ".."):
                path = os.path.join(self._folder, name)
                try:
                    os.makedirs(path, exist_ok=True)
                except OSError as e:
                    self._note.set_text(f"Could not create the folder: {e.strerror}")
                    self._note.set_visible(True)
                    return
                self.go(path)
        ask.connect("response", answered)
        ask.present(self)
        entry.grab_focus()
