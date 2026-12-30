"""The file panel: the conversation's folder, and a preview of the file chosen."""
import os
from collections import OrderedDict

from gi.repository import Gdk, Gio, GLib, GObject, Graphene, Gtk, Pango

from . import file_links, items, previews, theme
from .file_links import display, extension, size
from .items import VERTICAL
from .markdown import Markdown, text_label
from .previews import MARKDOWN, OFFICE, WEB, work
from .sidebar import ago

MAX_ENTRIES = 3000
MAX_MARKDOWN = 150_000


class Entry(GObject.Object):
    def __init__(self, path, folder, bytes_, modified, children):
        super().__init__()
        self.path = path
        self.name = os.path.basename(path)
        self.folder = folder
        what = size(bytes_) if not folder else "" if children is None else f"{children} item{'' if children == 1 else 's'}"
        self.meta = " · ".join(filter(None, (what, ago(modified * 1000))))
        self.key = (self.name, folder, self.meta)


def list_folder(folder):
    """Folders first, then files, by name, hidden ones last."""
    found = []
    with os.scandir(folder) as scan:
        for entry in scan:
            found.append(entry)
            if len(found) >= MAX_ENTRIES:
                break
    count = len(found) <= 300
    out = []
    for entry in found:
        try:
            folder_ = entry.is_dir()
            stat = entry.stat()
        except OSError:  # A link to nowhere.
            folder_, stat = False, entry.stat(follow_symlinks=False)
        children = None
        if folder_ and count:
            try:
                children = len(os.listdir(entry.path))
            except OSError:
                pass
        out.append(Entry(entry.path, folder_, stat.st_size, stat.st_mtime, children))
    out.sort(key=lambda e: (not e.folder, e.name.startswith("."), e.name.casefold()))
    return out


def _stamp(path):
    try:
        return os.stat(path).st_mtime_ns
    except OSError:
        return 0


def message(text):
    return Gtk.Label(label=text, wrap=True, justify=Gtk.Justification.CENTER, css_classes=["tool-summary"], margin_top=32,
                     margin_start=24, margin_end=24, valign=Gtk.Align.START, selectable=True)


def marker():
    """Behind the line a link points to."""
    color = Gdk.RGBA()
    color.parse(theme.colors()["selection"])
    color.alpha = 0.22
    return color


class LineNumbers(Gtk.Widget):
    """Numbers beside the lines of a text view; draws only those in sight."""

    def __init__(self, view, lines, marked):
        super().__init__(css_classes=["mono", "line-numbers"])
        self._view = view
        self._marked = marked
        self._width = self.create_pango_layout(str(lines)).get_pixel_size()[0] + 22

    def do_measure(self, orientation, for_size):
        width = self._width if orientation == Gtk.Orientation.HORIZONTAL else 0
        return width, width, -1, -1

    def do_snapshot(self, snapshot):
        color = Gdk.RGBA()
        color.parse(theme.colors()["text3"])
        seen = self._view.get_visible_rect()
        line, _ = self._view.get_line_at_y(seen.y)
        while True:
            y, height = self._view.get_line_yrange(line)
            if y > seen.y + seen.height:
                break
            layout = self.create_pango_layout(str(line.get_line() + 1))
            width, own = layout.get_pixel_size()
            if line.get_line() + 1 == self._marked:  # GTK leaves the line itself plain when it is empty.
                snapshot.append_color(marker(), Graphene.Rect().init(0, y - seen.y, self._width, height))
            snapshot.save()
            snapshot.translate(Graphene.Point().init(self._width - width - 10, y - seen.y + (height - 3 - own) / 2))
            snapshot.append_layout(layout, color)
            snapshot.restore()
            if not line.forward_line():
                break


def text_view(text, lines, cut, line, top=0):
    """Code with line numbers: `line` marked and in sight when above 0, or `top` as the first one shown."""
    view = Gtk.TextView(editable=False, monospace=True, cursor_visible=False, css_classes=["mono", "source"], left_margin=10,
                        right_margin=16, top_margin=10, bottom_margin=10, pixels_below_lines=3)  # The numbers count on this 3.
    tabs = Pango.TabArray.new(1, True)
    tabs.set_tab(0, Pango.TabAlign.LEFT, 4 * view.create_pango_layout("0").get_pixel_size()[0])
    view.set_tabs(tabs)
    buffer = view.get_buffer()
    buffer.set_text(text)
    numbers = LineNumbers(view, lines, line)
    view.set_gutter(Gtk.TextWindowType.LEFT, numbers)
    scroll = Gtk.ScrolledWindow(child=view, vexpand=True)
    scroll.get_vadjustment().connect("value-changed", lambda *_: numbers.queue_draw())
    if 0 < line <= lines:
        start = buffer.get_iter_at_line(line - 1)[1]
        end = start.copy()
        end.forward_line()
        buffer.apply_tag(buffer.create_tag("line", paragraph_background_rgba=marker()), start, end)
    if 0 < (top or line) <= lines:
        mark = buffer.create_mark("top", buffer.get_iter_at_line((top or line) - 1)[1], True)
        tries = [30]

        def go():
            # Lines further down get their height while idle, so the first tries can miss.
            tries[0] -= 1
            seen, place = view.get_visible_rect(), view.get_iter_location(buffer.get_iter_at_mark(mark))
            if view.get_mapped() and seen.height > 0 and seen.y <= place.y <= seen.y + seen.height - place.height:
                view.scroll_to_mark(mark, 0, True, 0, 0 if top else 0.3)
                return GLib.SOURCE_REMOVE
            view.scroll_to_mark(mark, 0, True, 0, 0 if top else 0.3)
            return tries[0] > 0
        GLib.idle_add(go)
        GLib.timeout_add(100, go)
    box = Gtk.Box(orientation=VERTICAL)
    box.append(scroll)
    if cut:
        box.append(Gtk.Label(label=f"Showing the first {lines} lines; very long lines are cut." if lines > 1 else "Only the start is shown.",
                             xalign=0, css_classes=["small", "secondary"], margin_start=16, margin_top=8, margin_bottom=10))
    return box


def _text_in(preview):
    """The text view in a preview made by text_view, or None."""
    first = preview.get_first_child() if preview else None
    child = first.get_child() if isinstance(first, Gtk.ScrolledWindow) else None
    return child if isinstance(child, Gtk.TextView) else None


class Moving(Gtk.Picture):
    """An animated picture; it only runs while it is on screen."""

    def __init__(self, animation):
        super().__init__(content_fit=Gtk.ContentFit.SCALE_DOWN)
        self._iter = animation.get_iter(None)
        self._source = 0
        self.connect("map", lambda *_: self._next())
        self.connect("unmap", lambda *_: self._stop())

    def _next(self):
        self._iter.advance(None)
        self.set_paintable(previews.texture(self._iter.get_pixbuf()))
        delay = self._iter.get_delay_time()
        self._source = GLib.timeout_add(max(20, delay), self._next) if delay >= 0 else 0
        return GLib.SOURCE_REMOVE

    def _stop(self):
        if self._source:
            GLib.source_remove(self._source)
            self._source = 0


class PdfPage(Gtk.Widget):
    """Keeps the page's shape while it is drawn, so scrolling does not jump."""

    def __init__(self):
        super().__init__(css_classes=["pdf-page"], margin_top=4, margin_bottom=4, margin_start=10, margin_end=10)
        self.shape = (1, 1)
        self.texture = None

    def do_get_request_mode(self):
        return Gtk.SizeRequestMode.HEIGHT_FOR_WIDTH

    def do_measure(self, orientation, for_size):
        if orientation == Gtk.Orientation.HORIZONTAL:
            return 100, 600, -1, -1
        height = round((for_size if for_size > 0 else 600) * self.shape[1] / self.shape[0])
        return height, height, -1, -1

    def do_snapshot(self, snapshot):
        area = Graphene.Rect().init(0, 0, self.get_width(), self.get_height())
        white = Gdk.RGBA()
        white.parse("#ffffff")
        snapshot.append_color(white, area)
        if self.texture:
            snapshot.append_texture(self.texture, area)


def pdf_view(path, shapes):
    """The pages, drawn when they come into sight."""
    model = Gtk.StringList.new([str(i + 1) for i in range(len(shapes))])
    factory = Gtk.SignalListItemFactory()
    drawn = OrderedDict()

    def bind(_, item):
        number = item.get_position() + 1
        page = item.get_child()
        page.number = number
        page.shape = shapes[number - 1]
        page.texture = drawn.get(number)
        page.queue_resize()
        if page.texture:
            return
        width = min(2000, max(600, view.get_width()) * view.get_scale_factor())

        def done(texture, error):
            if error:
                return
            drawn[number] = texture
            while len(drawn) > 8:
                drawn.popitem(last=False)
            if page.number == number:
                page.texture = texture
                page.queue_draw()
        # Skipped if it scrolled past before its turn came.
        work(lambda: previews.pdf_page(path, number, width) if page.number == number else _skip(), done)

    def unbind(_, item):
        item.get_child().number = 0
        item.get_child().texture = None

    factory.connect("setup", lambda _, item: (item.set_child(PdfPage()), item.set_activatable(False)))
    factory.connect("bind", bind)
    factory.connect("unbind", unbind)
    view = Gtk.ListView(model=Gtk.NoSelection(model=model), factory=factory, css_classes=["pages"])
    return Gtk.ScrolledWindow(child=view, hscrollbar_policy=Gtk.PolicyType.NEVER)


def _skip():
    raise ValueError("no longer needed")


class Page:
    """Shows pages made from documents. Their text is escaped and their policy allows no loading at all;
    the page's own script only switches sheets and scales slides.

    The view is the window's only one, see web.py. Its process, which holds nearly all of the memory, ends with the preview."""

    def __init__(self, open_link):
        from . import web
        WebKit = web.webkit()
        self._web, self._show = web, None

        def decide(decision, kind):
            if kind == WebKit.PolicyDecisionType.RESPONSE:
                return False
            action = decision.get_navigation_action()
            uri = action.get_request().get_uri()
            if uri.startswith("about:") and kind == WebKit.PolicyDecisionType.NAVIGATION_ACTION:
                return False
            decision.ignore()
            if action.is_user_gesture() and uri.startswith(("https://", "http://", "mailto:")):
                open_link(uri)
            return True

        def loaded(event):
            if event == WebKit.LoadEvent.FINISHED and self._show:
                show, self._show = self._show, None
                show(self.view)
        self._decide, self._loaded = decide, loaded
        self.view = web.take(self, decide, loaded)

    def load(self, html, show):
        """Calls show(view) once the page is there."""
        self._show = show
        self._web.take(self, self._decide, self._loaded)
        self.view.load_html(html, None)

    def end(self):
        self._show = None
        self._web.end(self)


class Files:
    """The file panel of a window. Made when it is first opened."""

    def __init__(self, window):
        self._window = window
        self.root = None
        self.folder = None
        self.file = None
        self._line = 0
        self._source = False
        # A file opened from the chat: back from it closes the panel.
        self._direct = False
        self._turn = 0  # Results for an earlier one are dropped.
        self._monitor = None
        self._changed = 0
        self._poll = 0
        self._shown_keys = None
        self._page = None  # For Office files, once one was opened.

        self._store = Gio.ListStore(item_type=Entry)
        factory = Gtk.SignalListItemFactory()
        factory.connect("setup", self._row)
        factory.connect("bind", self._bind)
        self._list = Gtk.ListView(model=Gtk.NoSelection(model=self._store), factory=factory, single_click_activate=True,
                                  css_classes=["files"])
        self._list.connect("activate", lambda _, i: self._chosen(self._store.get_item(i)))
        self._note = message("")
        self._scroll = Gtk.ScrolledWindow(child=self._list, hscrollbar_policy=Gtk.PolicyType.NEVER)
        self._place = Gtk.Stack(transition_type=Gtk.StackTransitionType.CROSSFADE, transition_duration=120, vexpand=True)
        self._place.add_named(self._scroll, "list")
        self._place.add_named(self._note, "note")
        keys = Gtk.EventControllerKey()
        keys.connect("key-pressed", lambda _, key, code, state: self._key(key, state))
        self._place.add_controller(keys)

        self._back = items.icon_button("back", "Back", self.back, "strong", size=20)
        self._code = items.icon_button("code", "Show the source", self._toggle_source)
        self._web = items.icon_button("globe", "Open in the browser", self._open_web)
        self._other = items.icon_button("open-external", "Open with another app", lambda: self._open_with(self.file))
        self._refresh = items.icon_button("refresh", "Refresh", self.refresh)

    # ---------------------------------------------------------------- opening

    def show(self, folder, target=None, line=0):
        """Shows the folder, or a file (or folder) in it opened from the chat."""
        folder = os.path.normpath(folder)
        if folder != self.root:
            self.root, self.folder, self.file = folder, folder, None
        panel = self._window.panel
        if panel.current != "files":
            panel.open("files", "", self._place, (self._code, self._web, self._other, self._refresh), self._closed, lead=(self._back,))
        if target and os.path.isdir(target):
            self.show_folder(target)
        elif target:
            self.open_file(target, line)
            self._direct = True
        else:
            self.refresh()

    def _closed(self):
        self._turn += 1
        self._watch(None)
        self._drop_preview()  # Its memory goes; the place stays the same for the next time.
        if self._direct:  # The folder button shows the folder again, not the file from the chat.
            self.folder, self.file, self._direct = self.root, None, False

    def _drop_preview(self):
        old = self._place.get_child_by_name("preview")
        if old:
            self._place.set_visible_child_name("list")
            self._place.remove(old)
            self._removed(old)

    def _show_preview(self, widget):
        old = self._place.get_child_by_name("preview")
        if old:
            self._place.remove(old)
        self._place.add_named(widget, "preview")
        self._place.set_visible_child_name("preview")
        if old and old is not widget:
            self._removed(old)

    def _removed(self, preview):
        if self._page and preview is self._page.view:
            self._page.end()

    def _show_page(self, html, show):
        if not self._page:
            try:
                self._page = Page(self._open_link)
            except (ValueError, ImportError):
                show(message("Install gir1.2-webkit-6.0 to see Office files here: sudo apt install gir1.2-webkit-6.0"))
                return
        self._page.load(html, show)

    def refresh(self):
        if self.file:
            self._load_file()
        else:
            self.show_folder(self.folder or self.root, keep=True)

    def show_folder(self, folder, keep=False):
        same = keep and folder == self.folder and self._shown_keys is not None
        self.folder, self.file, self._direct = folder, None, False
        self._turn += 1
        turn = self._turn
        self._watch(folder)
        self._bar()

        def done(entries, error):
            if turn != self._turn:
                return
            self._drop_preview()
            keys = [e.key for e in entries or ()]
            if not same or keys != self._shown_keys:
                at = self._scroll.get_vadjustment().get_value() if same else 0
                self._store.splice(0, self._store.get_n_items(), entries or [])
                GLib.idle_add(lambda: self._scroll.get_vadjustment().set_value(at))
            self._shown_keys = keys
            if error or not entries:
                self._note.set_text("This folder can't be read." if error else "This folder is empty.")
            self._place.set_visible_child_name("list" if entries else "note")
        work(lambda: list_folder(folder), done)

    def open_file(self, path, line=0):
        self._direct = False
        self.file, self._line, self._source = path, line, line > 0
        self.folder = os.path.dirname(path)
        self._shown_keys = None
        self._load_file()

    def back(self):
        if self.file and not self._direct:
            self.show_folder(self.folder)
        elif not self.file and self.folder != self.root:
            inside = file_links.is_inside(self.folder, self.root)
            self.show_folder(os.path.dirname(self.folder) if inside else self.root)
        else:
            self._window.panel.close()

    def _key(self, key, state):
        if key == Gdk.KEY_BackSpace or key == Gdk.KEY_Left and state & Gdk.ModifierType.ALT_MASK:
            self.back()
            return True
        return False

    # ---------------------------------------------------------------- the bar

    def _bar(self, extra=""):
        shown = self.file or self.folder
        root = not self.file and shown == self.root
        self._back.set_visible(not root)
        where = display(shown)
        subtitle = f"Working folder · {where}" if root else where
        if self.file:
            try:
                subtitle += " · " + size(os.path.getsize(self.file))
            except OSError:
                pass
        self._window.panel.set_title(os.path.basename(shown) or shown, subtitle + extra)
        ext = extension(self.file) if self.file else ""
        self._code.set_visible(ext in MARKDOWN)
        self._code.set_tooltip_text("Show the text formatted" if self._source else "Show the source")
        (self._code.add_css_class if self._source else self._code.remove_css_class)("on")
        self._web.set_visible(ext in WEB)
        self._other.set_visible(bool(self.file))

    def _toggle_source(self):
        self._source, self._line = not self._source, 0
        self._load_file()

    def _open_web(self):
        opener = getattr(self._window, "open_in_browser", None)
        if opener:
            opener(self.file)
        else:
            Gtk.FileLauncher.new(Gio.File.new_for_path(self.file)).launch(self._window, None, None)

    def _open_with(self, path):
        def done(launcher, result):
            try:
                launcher.launch_finish(result)
            except GLib.Error as e:
                if not e.matches(Gtk.dialog_error_quark(), Gtk.DialogError.DISMISSED):
                    self._window.toast("No app can open this file")
        launcher = Gtk.FileLauncher.new(Gio.File.new_for_path(path))
        launcher.set_always_ask(True)
        launcher.launch(self._window, None, done)

    # ---------------------------------------------------------------- the list

    def _row(self, _, item):
        row = Gtk.Box(spacing=14, margin_start=8, margin_end=8, height_request=52)
        row.append(Gtk.Image(pixel_size=20))
        texts = Gtk.Box(orientation=VERTICAL, valign=Gtk.Align.CENTER, hexpand=True, spacing=1)
        texts.append(Gtk.Label(xalign=0, ellipsize=Pango.EllipsizeMode.MIDDLE))
        texts.append(Gtk.Label(xalign=0, ellipsize=Pango.EllipsizeMode.END, css_classes=["tiny", "tertiary"]))
        row.append(texts)
        press = Gtk.GestureClick(button=Gdk.BUTTON_SECONDARY)
        press.connect("pressed", lambda g, n, x, y: self._menu(row, item.get_item(), x, y))
        row.add_controller(press)
        item.set_child(row)

    def _bind(self, _, item):
        entry = item.get_item()
        image = item.get_child().get_first_child()
        name = image.get_next_sibling().get_first_child()
        image.set_from_icon_name("oc-folder-symbolic" if entry.folder else "oc-file-symbolic")
        image.set_css_classes(["folder"] if entry.folder else ["tertiary"])
        name.set_text(entry.name)
        name.set_css_classes(["file-name", "secondary"] if entry.name.startswith(".") else ["file-name"])
        name.get_next_sibling().set_text(entry.meta)

    def _chosen(self, entry):
        if entry.folder:
            self.show_folder(entry.path)
        else:
            self.open_file(entry.path)

    def _menu(self, row, entry, x, y):
        group = Gio.SimpleActionGroup()
        menu = Gio.Menu()

        def add(text, name, action):
            entry_ = Gio.SimpleAction.new(name, None)
            entry_.connect("activate", lambda *_: action())
            group.add_action(entry_)
            menu.append(text, "file." + name)
        add("Add to the message", "mention", lambda: self.mention(entry.path))
        if not entry.folder:
            add("Open with another app…", "with", lambda: self._open_with(entry.path))
        add("Show in the file manager", "where", lambda: Gtk.FileLauncher.new(Gio.File.new_for_path(entry.path))
            .open_containing_folder(self._window, None, None))
        add("Copy the path", "copy", lambda: self._window.get_clipboard().set(entry.path))
        popover = Gtk.PopoverMenu(menu_model=menu, has_arrow=False, halign=Gtk.Align.START)
        popover.insert_action_group("file", group)
        popover.set_parent(row)
        at = Gdk.Rectangle()
        at.x, at.y = int(x), int(y)
        popover.set_pointing_to(at)
        popover.connect("closed", lambda *_: GLib.idle_add(popover.unparent))
        popover.popup()

    def mention(self, path):
        """Puts a reference to the file in the message being written."""
        text = file_links.mention(path, self.root)
        self._window.composer.insert(f"`{text}`")
        self._window.toast(f"Added {text} to the message")

    # ---------------------------------------------------------------- the preview

    def _load_file(self, top=0):
        path, line = self.file, self._line
        self._turn += 1
        turn = self._turn
        self._watch(path)
        self._bar()
        ext = extension(path)

        def show(widget, extra=""):
            if turn == self._turn:
                self._show_preview(widget)
                if extra:
                    self._bar(extra)

        def failed(error):
            show(message(f"Can't read this file: {error}"))

        def when(build):
            def done(result, error):
                if turn == self._turn:
                    failed(error) if error else build(result)
            return done

        def binary():
            kind = Gio.content_type_guess(path, None)[0]
            show(message(f"No preview for this file ({Gio.content_type_get_mime_type(kind) or kind}, {size(os.path.getsize(path))})."))

        if not os.path.isfile(path):
            show(message(f"Not found: {display(path)}"))
        elif ext in previews.IMAGES:
            def picture(result):
                (texture, width, height), moving = result
                widget = Moving(moving) if moving else Gtk.Picture(paintable=texture, content_fit=Gtk.ContentFit.SCALE_DOWN)
                box = Gtk.Box(css_classes=["pages"])
                for side in ("start", "end", "top", "bottom"):
                    getattr(widget, "set_margin_" + side)(12)
                widget.set_hexpand(True)
                box.append(widget)
                show(box, f" · {width}×{height}")
            work(lambda: (previews.image(path), previews.animation(path) if ext in ("gif", "webp") else None), when(picture))
        elif ext in OFFICE:
            self._window.call("file.office", when(lambda html: self._show_page(html, show)), path=path)
        elif ext in previews.OLD_OFFICE:
            show(message("This is an old Office format (.doc, .xls, .ppt), which can't be previewed. Open it in another app, "
                         "or save it as .docx, .xlsx or .pptx."))
        elif ext == "pdf":
            work(lambda: previews.pdf_pages(path), when(lambda pages: show(
                pdf_view(path, pages), f" · {len(pages)} page{'' if len(pages) == 1 else 's'}")))
        else:
            def text(result):
                if result is None:
                    binary()
                elif ext in MARKDOWN and not self._source and len(result[0]) < MAX_MARKDOWN:
                    page = Markdown((self.folder, self.root))
                    page.set_text(result[0])
                    for side in ("start", "end", "top", "bottom"):
                        getattr(page, "set_margin_" + side)(20)
                    show(Gtk.ScrolledWindow(child=Gtk.Viewport(child=page, vscroll_policy=Gtk.ScrollablePolicy.NATURAL),
                                            hscrollbar_policy=Gtk.PolicyType.NEVER))
                else:
                    show(text_view(*result, line, top))
            work(lambda: previews.read_text(path), when(text))

    def _open_link(self, uri):
        Gtk.UriLauncher.new(uri).launch(self._window, None, None)

    # ---------------------------------------------------------------- changes on disk

    def _watch(self, path):
        if self._monitor:
            self._monitor.cancel()
            self._monitor = None
        if self._changed:
            GLib.source_remove(self._changed)
            self._changed = 0
        if self._poll:
            GLib.source_remove(self._poll)
            self._poll = 0
        if path:
            # Notices do not come from network folders, nor when other programs use up the system's watches.
            stamp = _stamp(path)
            self._poll = GLib.timeout_add_seconds(2, lambda: self._look(path, stamp))
            try:
                self._monitor = Gio.File.new_for_path(path).monitor(Gio.FileMonitorFlags.WATCH_MOVES, None)
                self._monitor.connect("changed", self._on_change)
            except GLib.Error:
                pass  # The refresh button still works.

    def _on_change(self, monitor, file, other, event):
        # Reading a file is an event too, of attributes; an agent at work causes many of the others.
        if event != Gio.FileMonitorEvent.ATTRIBUTE_CHANGED and not self._changed and monitor is self._monitor:
            self._changed = GLib.timeout_add(400, self._changed_now)

    def _look(self, path, stamp):
        if _stamp(path) == stamp:
            return GLib.SOURCE_CONTINUE
        self._poll = 0
        if not self._changed:
            self._changed_now()
        return GLib.SOURCE_REMOVE

    def _changed_now(self):
        self._changed = 0
        view = _text_in(self._place.get_child_by_name("preview")) if self.file else None
        if view:  # Whoever is reading stays at the same line.
            self._load_file(view.get_line_at_y(view.get_visible_rect().y)[0].get_line() + 1)
        else:
            self.refresh()
        return GLib.SOURCE_REMOVE
