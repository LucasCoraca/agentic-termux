"""Bar, line and pie charts, drawn like the Android app's: thin marks with rounded data ends, a quiet
grid, a fixed order of colors. Never color alone: two or more series get a legend, and pointing at or
clicking a bar, point or slice gives its values in words."""
import math

from gi.repository import Adw, Gdk, Graphene, Gsk, Gtk, Pango

from . import theme
from .openui_lang import UiNode, number, to_text

MAX_SERIES = 8
FADED = .35


# -------------------------------------------------------------------- data

def labels(arg):
    return [to_text(o) for o in arg] if isinstance(arg, list) else []


def values(arg):
    """Numbers, None where there is none."""
    if not isinstance(arg, list):
        return []
    return [None if o is None or not math.isfinite(number(o)) else number(o) for o in arg]


def series(arg):
    """(name, values) of each series, from number[], Series[] or number[][]."""
    if not isinstance(arg, list):
        return []
    if all(o is None or isinstance(o, (float, str)) for o in arg):
        return [(None, values(arg))]
    out = []
    for i, o in enumerate(arg, 1):
        if isinstance(o, UiNode):
            out.append((o.string("name") or f"Series {i}", values(o.arg("values"))))
        elif isinstance(o, list):
            out.append((f"Series {i}", values(o)))
    return out[:MAX_SERIES]


def percent(value, total):
    p = value * 100 / total if total > 0 else 0
    return f"{p:.1f}%" if p < 10 else f"{math.floor(p + .5)}%"


def compact(v):
    """1200 is 1200, 12000 is 12k, 3500000 is 3.5M."""
    for size, unit in ((1e9, "B"), (1e6, "M"), (1e3, "k")):
        if abs(v) >= max(size, 1e4):
            return f"{v / size:.1f}".removesuffix(".0") + unit
    return to_text(v)


def ticks(low, high):
    """Round numbers from 0, or the minimum if negative, to the maximum."""
    low, high = min(0, low), max(0, high)
    if low == high:
        high = low + 1
    raw = (high - low) / 4
    size = 10 ** math.floor(math.log10(raw))
    step = next((m * size for m in (1, 2, 2.5, 5, 10) if raw <= m * size * (1 + 1e-9)), 10 * size)
    first, last = math.floor(low / step + 1e-9), math.ceil(high / step - 1e-9)
    return [i * step for i in range(first, last + 1)]


# -------------------------------------------------------------------- drawing

def _color(name, alpha=1.0):
    color = Gdk.RGBA()
    color.parse(theme.colors()[name])
    color.alpha *= alpha
    return color


def _point(x, y):
    return Graphene.Point().init(x, y)


class _Plot(Gtk.Widget):
    """A drawing where one part can be chosen."""

    def __init__(self, count, height):
        super().__init__(hexpand=True, height_request=height, has_tooltip=True, focusable=True)
        self.count = count
        self.selected = -1
        self.on_select = None
        click = Gtk.GestureClick()
        click.connect("released", lambda _, n, x, y: self.select(self.hit(x, y)))
        self.add_controller(click)
        keys = Gtk.EventControllerKey()
        keys.connect("key-pressed", self._key)
        self.add_controller(keys)
        self.connect("query-tooltip", self._tooltip)

    def describe(self):
        self.update_property([Gtk.AccessibleProperty.LABEL], [". ".join(self.words(i) for i in range(self.count))])

    def _tooltip(self, _, x, y, keyboard, tooltip):
        i = -1 if keyboard else self.hit(x, y)
        if i < 0:
            return False
        tooltip.set_text(self.words(i))
        return True

    def _key(self, _, key, *__):
        step = {Gdk.KEY_Right: 1, Gdk.KEY_Down: 1, Gdk.KEY_Left: -1, Gdk.KEY_Up: -1}.get(key)
        if not step or not self.count:
            return False
        i = (self.selected + step) % self.count if self.selected >= 0 else 0
        if i != self.selected:
            self.select(i)
        return True

    def select(self, i):
        if i >= 0:
            self.selected = -1 if i == self.selected else i
            self.on_select(None if self.selected < 0 else self.words(self.selected))
            self.queue_draw()

    def do_measure(self, orientation, for_size):
        return (120, 400, -1, -1) if orientation == Gtk.Orientation.HORIZONTAL else (0, 0, -1, -1)

    def layout(self, text, size=11, bold=False, width=None):
        layout = self.create_pango_layout(text)
        font = self.get_pango_context().get_font_description().copy()
        font.set_size(int(size * .75 * Pango.SCALE))
        if bold:
            font.set_weight(Pango.Weight.SEMIBOLD)
        layout.set_font_description(font)
        if width is not None:
            layout.set_width(max(1, int(width * Pango.SCALE)))
            layout.set_ellipsize(Pango.EllipsizeMode.END)
        return layout

    def width_of(self, texts):
        return max((self.layout(t).get_pixel_size().width for t in texts), default=0)

    def text(self, snapshot, text, x, y, align=0, color="text2", **style):
        """Centered on y; align 0 starts at x, .5 centers there, 1 ends there."""
        layout = self.layout(text, **style)
        _, box = layout.get_pixel_extents()
        snapshot.save()
        snapshot.translate(_point(round(x - box.x - box.width * align), round(y - box.height / 2)))
        snapshot.append_layout(layout, _color(color))
        snapshot.restore()

    @staticmethod
    def line(snapshot, x1, y1, x2, y2, color, width=1):
        path = Gsk.PathBuilder()
        path.move_to(x1, y1)
        path.line_to(x2, y2)
        snapshot.append_stroke(path.to_path(), Gsk.Stroke.new(width), _color(color))

    @staticmethod
    def dot(snapshot, x, y, radius, color):
        path = Gsk.PathBuilder()
        path.add_circle(_point(x, y), radius)
        snapshot.append_fill(path.to_path(), Gsk.FillRule.WINDING, _color(color))


class _Axes(_Plot):
    """What bar and line charts share: round values on the axis, and the baseline at zero."""

    def __init__(self, names, data, height):
        count = max([len(names), *(len(v) for _, v in data)])
        self.names = names + [str(i + 1) for i in range(len(names), count)]
        self.data = data
        numbers = [v for _, vs in data for v in vs if v is not None]
        self.ticks = ticks(min(numbers, default=0), max(numbers, default=0))
        super().__init__(count, height)
        self.describe()

    def words(self, i):
        parts = [self.names[i]]
        for name, vs in self.data:
            v = self.value(vs, i)
            parts.append((f"{name} " if name else "") + ("–" if v is None else to_text(v)))
        return "  ·  ".join(parts)

    @staticmethod
    def value(vs, i):
        return vs[i] if i < len(vs) else None

    def share(self, v):
        return (v - self.ticks[0]) / (self.ticks[-1] - self.ticks[0])

    def left(self):
        return self.width_of(map(compact, self.ticks)) + 6

    def grid(self, snapshot, left, right, y):
        for t in self.ticks:
            at = round(y(t)) + .5
            self.line(snapshot, left, at, right, at, "border-strong" if t == 0 else "border")
            self.text(snapshot, compact(t), left - 6, at, 1)

    def every(self, slot, space):
        """Which labels to leave out so that the others do not collide."""
        return max(1, math.ceil((min(self.width_of(self.names), 80) + space) / max(1, slot)))


class BarPlot(_Axes):
    def __init__(self, names, data, horizontal):
        self.horizontal = horizontal
        m = max(1, len(data))
        self.row = max(16, 10 * m + 2 * (m - 1)) + 10
        count = max([len(names), *(len(v) for _, v in data)])
        super().__init__(names, data, self.row * count + 4 if horizontal else 200)

    def hit(self, x, y):
        if self.horizontal:
            i = int(y // self.row)
        else:
            left = self.left()
            i = int((x - left) // ((self.get_width() - left) / max(1, self.count)))
        return i if 0 <= i < self.count else -1

    def do_snapshot(self, snapshot):
        (self._rows if self.horizontal else self._columns)(snapshot)

    def _bar(self, snapshot, x, y, w, h, corners, s, i):
        """Round at the data end only."""
        r = min(4, w / 2, h / 2)
        size = [Graphene.Size().init(r, r) if c else Graphene.Size().init(0, 0) for c in corners]
        box = Gsk.RoundedRect()
        box.init(Graphene.Rect().init(x, y, w, h), *size)
        path = Gsk.PathBuilder()
        path.add_rounded_rect(box)
        snapshot.append_fill(path.to_path(), Gsk.FillRule.WINDING,
                             _color(f"series{s + 1}", 1 if self.selected in (-1, i) else FADED))

    def _columns(self, snapshot):
        direct = len(self.data) == 1 and self.count <= 12  # The values themselves fit above the bars.
        left, right = self.left(), self.get_width()
        top, bottom = 16 if direct else 6, self.get_height() - 20
        m = max(1, len(self.data))
        slot = (right - left) / max(1, self.count)
        width = max(2, min(24, (slot * .72 - 2 * (m - 1)) / m))
        every = self.every(slot, 6)

        def y(v):
            return bottom - self.share(v) * (bottom - top)
        self.grid(snapshot, left, right, y)
        for i, name in enumerate(self.names):
            center = left + slot * (i + .5)
            for s, (_, vs) in enumerate(self.data):
                v = self.value(vs, i)
                if v is None:
                    continue
                x = center - (width * m + 2 * (m - 1)) / 2 + s * (width + 2)
                up = v >= 0
                self._bar(snapshot, x, min(y(v), y(0)), width, abs(y(v) - y(0)), (up, up, not up, not up), s, i)
                if direct:
                    self.text(snapshot, compact(v), x + width / 2, y(v) + (-8 if up else 9), .5, "text")
            if i % every == 0:
                self.text(snapshot, name, center, self.get_height() - 9, .5,
                          width=None if self.layout(name).get_pixel_size().width <= slot * every - 4 else max(16, slot * every - 4))

    def _rows(self, snapshot):
        names = min(self.width_of(self.names), self.get_width() * .35)
        left = names + 8
        shown = self.width_of(compact(v) for _, vs in self.data for v in vs if v is not None)
        right = self.get_width() - shown - 6
        m = max(1, len(self.data))

        def x(v):
            return left + self.share(v) * (right - left)
        self.line(snapshot, round(x(0)) + .5, 0, round(x(0)) + .5, self.get_height(), "border-strong")
        for i, name in enumerate(self.names):
            top = i * self.row + 5
            self.text(snapshot, name, 0, top + (m * 10 + (m - 1) * 2) / 2, width=names + 1)
            for s, (_, vs) in enumerate(self.data):
                v = self.value(vs, i)
                if v is None:
                    continue
                up = v >= 0
                self._bar(snapshot, min(x(v), x(0)), top + s * 12, abs(x(v) - x(0)), 10, (not up, up, up, not up), s, i)
                self.text(snapshot, compact(v), max(x(v), x(0)) + 4, top + s * 12 + 5, 0, "text")


class LinePlot(_Axes):
    def __init__(self, names, data):
        super().__init__(names, data, 200)

    def _x(self, i, left):
        first, last = left + 6, self.get_width() - (28 if len(self.data) == 1 else 8)
        return (first + last) / 2 if self.count <= 1 else first + (last - first) * i / (self.count - 1)

    def hit(self, x, y):
        left = self.left()
        return min(range(self.count), key=lambda i: abs(self._x(i, left) - x), default=-1)

    def do_snapshot(self, snapshot):
        left, right = self.left(), self.get_width()
        top, bottom = 10, self.get_height() - 20

        def y(v):
            return bottom - self.share(v) * (bottom - top)

        def x(i):
            return self._x(i, left)
        self.grid(snapshot, left, right, y)
        every = self.every(x(1) - x(0) if self.count > 1 else right, 8)
        for i in range(0, self.count, every):
            half = self.layout(self.names[i]).get_pixel_size().width / 2
            self.text(snapshot, self.names[i], min(x(i), right - half), self.get_height() - 9, .5)
        if self.selected >= 0:
            self.line(snapshot, x(self.selected), top, x(self.selected), bottom, "border-strong")
        stroke = Gsk.Stroke.new(2)
        stroke.set_line_cap(Gsk.LineCap.ROUND)
        stroke.set_line_join(Gsk.LineJoin.ROUND)
        for s, (_, vs) in enumerate(self.data):
            path = Gsk.PathBuilder()
            pen = False
            for i, v in enumerate(vs):
                if v is not None:  # A gap in the data is a gap in the line.
                    (path.line_to if pen else path.move_to)(x(i), y(v))
                pen = v is not None
            snapshot.append_stroke(path.to_path(), stroke, _color(f"series{s + 1}"))
        for s, (_, vs) in enumerate(self.data):
            known = [i for i, v in enumerate(vs) if v is not None]
            marks = {self.selected} & set(known) | ({known[-1]} if len(self.data) == 1 and known else set())
            for i in marks:  # With a ring, so it stands off the line.
                self.dot(snapshot, x(i), y(vs[i]), 6, "bg")
                self.dot(snapshot, x(i), y(vs[i]), 4, f"series{s + 1}")
            if len(self.data) == 1 and known:
                last = known[-1]
                self.text(snapshot, compact(vs[last]), x(last), y(vs[last]) - 14, .5, "text")


class PiePlot(_Plot):
    def __init__(self, names, data, donut):
        super().__init__(len(data), 180)
        self.names, self.data, self.donut = names, data, donut
        self.total = sum(data)
        self.describe()

    def words(self, i):
        return f"{self.names[i]}  ·  {to_text(self.data[i])}  ·  {percent(self.data[i], self.total)}"

    def hit(self, x, y):
        dx, dy = x - self.get_width() / 2, y - self.get_height() / 2
        if math.hypot(dx, dy) > min(self.get_width(), self.get_height()) / 2:
            return -1
        angle = (math.atan2(dy, dx) / math.tau + .25) % 1
        for i, v in enumerate(self.data):
            angle -= v / self.total
            if angle <= 1e-9:
                return i
        return self.count - 1

    def do_snapshot(self, snapshot):
        if not self.data:
            return
        radius = (min(self.get_width(), self.get_height()) - 8) / 2
        cx, cy = self.get_width() / 2, self.get_height() / 2

        def edge(turn):
            return cx + math.sin(turn * math.tau) * radius, cy - math.cos(turn * math.tau) * radius
        at = 0
        turns = []
        for i, v in enumerate(self.data):
            share = v / self.total
            path = Gsk.PathBuilder()
            if share > .9999:
                path.add_circle(_point(cx, cy), radius)
            else:
                path.move_to(cx, cy)
                path.line_to(*edge(at))
                path.svg_arc_to(radius, radius, 0, share > .5, True, *edge(at + share))
                path.close()
            snapshot.append_fill(path.to_path(), Gsk.FillRule.WINDING,
                                 _color(f"series{i % MAX_SERIES + 1}", 1 if self.selected in (-1, i) else FADED))
            turns.append(at)
            at += share
        if len(turns) > 1:
            for turn in turns:
                self.line(snapshot, cx, cy, *edge(turn), "bg", 2)
        if self.donut:
            self.dot(snapshot, cx, cy, radius * .62, "bg")
            chosen = self.selected
            self.text(snapshot, percent(self.data[chosen], self.total) if chosen >= 0 else compact(self.total),
                      cx, cy - 5, .5, "text", size=18, bold=True)
            small = self.names[chosen] if chosen >= 0 else "Total"
            wide = self.layout(small).get_pixel_size().width > radius * 1.1
            self.text(snapshot, small, cx, cy + 14, .5, width=radius * 1.1 if wide else None)


# -------------------------------------------------------------------- charts

class Chart(Gtk.Box):
    """A plot with its legend, and under it what was clicked."""

    def __init__(self, plot, legend):
        super().__init__(orientation=Gtk.Orientation.VERTICAL)
        self.plot = plot
        self.append(plot)
        if legend:
            row = Adw.WrapBox(child_spacing=14, line_spacing=4, margin_top=8)
            for i, name in enumerate(legend):
                item = Gtk.Box(spacing=6)
                item.append(Gtk.Box(css_classes=["ui-swatch", f"series{i % MAX_SERIES + 1}"], valign=Gtk.Align.CENTER))
                item.append(Gtk.Label(label=name, css_classes=["tiny", "secondary"], ellipsize=Pango.EllipsizeMode.END))
                row.append(item)
            self.append(row)
        self._readout = Gtk.Label(xalign=0, wrap=True, visible=False, margin_top=6, css_classes=["small"])
        self.append(self._readout)
        plot.on_select = self._show

    def _show(self, text):
        self._readout.set_text(text or "")
        self._readout.set_visible(bool(text))

    def recolor(self):
        self.plot.queue_draw()


def _legend(data):
    return [name for name, _ in data] if len(data) > 1 else []  # One series is named by the title.


def bar(names, data, horizontal):
    return Chart(BarPlot(names, data, horizontal), _legend(data))


def line(names, data):
    return Chart(LinePlot(names, data), _legend(data))


def pie(names, data, donut):
    slices = [(name, v) for name, v in zip(names, data) if v and v > 0]
    if len(slices) > MAX_SERIES:  # There is no ninth color.
        slices[MAX_SERIES - 1:] = [("Other", sum(v for _, v in slices[MAX_SERIES - 1:]))]
    plot = PiePlot([name for name, _ in slices], [v for _, v in slices], donut)
    return Chart(plot, [plot.words(i) for i in range(len(slices))])
