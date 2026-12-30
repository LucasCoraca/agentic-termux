"""The pane on the right: files, the browser. Beside the chat when there is room, else over it."""
from gi.repository import Gtk, Pango

from .items import VERTICAL, icon_button


class SidePanel(Gtk.Box):
    def __init__(self):
        super().__init__(orientation=VERTICAL, css_classes=["side-panel"])
        self._split = None
        self._on_close = None
        self.current = None  # The name given to `open`.
        bar = Gtk.Box(spacing=2, margin_start=14, margin_end=8, height_request=60)
        self._lead = Gtk.Box()
        bar.append(self._lead)
        titles = Gtk.Box(orientation=VERTICAL, valign=Gtk.Align.CENTER, hexpand=True)
        self._title = Gtk.Label(xalign=0, ellipsize=Pango.EllipsizeMode.MIDDLE, css_classes=["title-text"])
        self._subtitle = Gtk.Label(xalign=0, ellipsize=Pango.EllipsizeMode.START, css_classes=["subtitle"], visible=False)
        titles.append(self._title)
        titles.append(self._subtitle)
        bar.append(titles)
        self._actions = Gtk.Box(spacing=2)
        bar.append(self._actions)
        bar.append(icon_button("close", "Close", self.close, size=18))
        self.append(Gtk.WindowHandle(child=bar))
        self._place = Gtk.Box(orientation=VERTICAL, vexpand=True)
        self.append(self._place)

    def attach(self, split):
        self._split = split
        split.connect("notify::show-sidebar", self._shown)

    def open(self, name, title, widget, actions=(), on_close=None, lead=()):
        """Shows a widget. The one shown before is taken out, not destroyed; its on_close runs."""
        self._clear()
        self.current, self._on_close = name, on_close
        self.set_title(title)
        self._place.append(widget)
        widget.set_vexpand(True)
        for button in actions:
            self._actions.append(button)
        for button in lead:
            self._lead.append(button)
        self._split.set_show_sidebar(True)

    def set_title(self, title, subtitle=""):
        self._title.set_text(title)
        self._subtitle.set_text(subtitle)
        self._subtitle.set_visible(bool(subtitle))

    def close(self):
        self._split.set_show_sidebar(False)

    def _shown(self, *_):
        if not self._split.get_show_sidebar():
            self._clear()

    def _clear(self):
        on_close, self._on_close, self.current = self._on_close, None, None
        for box in (self._place, self._actions, self._lead):
            while child := box.get_first_child():
                box.remove(child)
        if on_close:
            on_close()
