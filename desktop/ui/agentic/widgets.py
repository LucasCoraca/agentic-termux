"""Small drawn things in the header, and the model picker."""
import math

from gi.repository import Gdk, Graphene, Gsk, Gtk, Pango

from . import theme
from .items import VERTICAL

EFFORTS = (("default", "Default"), ("off", "Off"), ("low", "Low"), ("medium", "Medium"), ("high", "High"))
EFFORT_SHORT = {"off": "no thinking", "low": "low effort", "medium": "medium effort", "high": "high effort"}


def tokens(n):
    return str(n) if n < 1000 else f"{n / 1000:.1f}k" if n < 10_000 else f"{round(n / 1000)}k"


class ContextRing(Gtk.Widget):
    """How full the model's context is, drawn around the menu button."""

    SIZE = 40
    STROKE = 3

    def __init__(self):
        super().__init__(can_target=False, width_request=self.SIZE, height_request=self.SIZE)
        self._fraction = 0

    def set_fraction(self, fraction):
        self._fraction = min(1, max(0, fraction))
        self.queue_draw()

    def do_snapshot(self, snapshot):
        colors = theme.colors()
        center = Graphene.Point().init(self.get_width() / 2, self.get_height() / 2)
        radius = (min(self.get_width(), self.get_height()) - self.STROKE) / 2
        stroke = Gsk.Stroke.new(self.STROKE)
        stroke.set_line_cap(Gsk.LineCap.ROUND)

        def paint(path, name):
            color = Gdk.RGBA()
            color.parse(colors[name])
            snapshot.append_stroke(path.to_path(), stroke, color)

        track = Gsk.PathBuilder()
        track.add_circle(center, radius)
        paint(track, "border")
        if self._fraction <= 0.002:
            return
        name = "error" if self._fraction >= .95 else "warning" if self._fraction >= .8 else "text"
        arc = Gsk.PathBuilder()
        if self._fraction >= .999:
            arc.add_circle(center, radius)
        else:
            angle = 2 * math.pi * self._fraction - math.pi / 2
            arc.move_to(center.x, center.y - radius)
            arc.svg_arc_to(radius, radius, 0, self._fraction > .5, True,
                           center.x + radius * math.cos(angle), center.y + radius * math.sin(angle))
        paint(arc, name)


class ModelPicker(Gtk.Popover):
    """Models of every provider, and how much the model should think."""

    def __init__(self, on_use, on_refresh, on_settings):
        super().__init__(css_classes=["menu-like"], has_arrow=False, width_request=340)
        self._on_use = on_use
        self._on_refresh = on_refresh
        self._settings = None
        self._loading = set()
        box = Gtk.Box(orientation=VERTICAL, spacing=8)
        self._search = Gtk.Entry(css_classes=["search"], placeholder_text="Model name", primary_icon_name="oc-search-symbolic")
        self._search.connect("changed", lambda *_: self._fill())
        self._search.connect("activate", lambda *_: self._entered())
        box.append(self._search)
        self._list = Gtk.Box(orientation=VERTICAL)
        box.append(Gtk.ScrolledWindow(child=self._list, propagate_natural_height=True, max_content_height=340,
                                      hscrollbar_policy=Gtk.PolicyType.NEVER))
        box.append(Gtk.Label(label="Reasoning effort", xalign=0, css_classes=["section"], margin_start=8, margin_top=4))
        efforts = Gtk.Box(css_classes=["efforts"], homogeneous=True)
        self._efforts = {}
        for value, name in EFFORTS:
            button = Gtk.ToggleButton(label=name, group=next(iter(self._efforts.values()), None))
            button.connect("clicked", lambda _, v=value: self._on_use(self._settings["active"], effort=v))
            self._efforts[value] = button
            efforts.append(button)
        box.append(efforts)
        manage = Gtk.Button(label="Manage providers…", css_classes=["model"])
        manage.get_child().set_xalign(0)
        manage.connect("clicked", lambda *_: self.popdown() or on_settings())
        box.append(manage)
        self.set_child(box)
        self.connect("map", lambda *_: self._opened())

    def _opened(self):
        self._search.set_text("")
        for provider in self._settings["providers"]:
            if provider["id"] not in self._loading:
                self._loading.add(provider["id"])
                self._on_refresh(provider["id"], lambda *_, p=provider["id"]: (self._loading.discard(p), self._fill()))
        self._fill()

    def set_settings(self, settings):
        self._settings = settings
        active = next(p for p in settings["providers"] if p["id"] == settings["active"])
        self._efforts[active["effort"]].set_active(True)
        if self.get_mapped():
            self._fill()

    def _entered(self):
        name = self._search.get_text().strip()
        if name:
            self._use(self._settings["active"], name)

    def _use(self, provider, model):
        self.popdown()
        self._on_use(provider, model=model)

    def _fill(self):
        while child := self._list.get_first_child():
            self._list.remove(child)
        query = self._search.get_text().strip().lower()
        many = len(self._settings["providers"]) > 1
        for provider in self._settings["providers"]:
            active = provider["id"] == self._settings["active"]
            names = list(provider["models"])
            if provider["model"] and provider["model"] not in names:
                names.insert(0, provider["model"])
            names = [n for n in names if query in n.lower()]
            if many:
                self._list.append(Gtk.Label(label=provider["name"], xalign=0, css_classes=["section"],
                                            margin_start=8, margin_top=8, margin_bottom=2))
            for name in names[:200]:
                line = Gtk.Box(spacing=8)
                line.append(Gtk.Label(label=name, xalign=0, hexpand=True, ellipsize=Pango.EllipsizeMode.MIDDLE))
                if active and name == provider["model"]:
                    line.append(Gtk.Image(icon_name="object-select-symbolic"))
                button = Gtk.Button(child=line, css_classes=["model"])
                button.connect("clicked", lambda _, p=provider["id"], n=name: self._use(p, n))
                self._list.append(button)
            if not names:
                text = "Loading models…" if provider["id"] in self._loading else \
                    "Press Enter to use this name" if query and active else "" if query else "Its server does not answer or lists no models"
                if text:
                    self._list.append(Gtk.Label(label=text, xalign=0, wrap=True, css_classes=["small", "tertiary"],
                                                margin_start=8, margin_top=6, margin_bottom=6))


class Dots(Gtk.Box):
    """Three dots that brighten in turn while the agent works."""

    def __init__(self):
        super().__init__(spacing=4, valign=Gtk.Align.CENTER)
        self._dots = [Gtk.Box(css_classes=["dot"], valign=Gtk.Align.CENTER) for _ in range(3)]
        for dot in self._dots:
            self.append(dot)

    def set_on(self, on):
        # Off means no animation at all, so an idle window draws nothing.
        for dot in self._dots:
            dot.set_css_classes(["dot", "on"] if on else ["dot"])
        self.set_visible(on)


