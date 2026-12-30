"""Answers with cards, charts and forms: OpenUI Lang programs as native widgets.

A program is shown again whenever more of it arrives or its state changes. Every widget is kept as
long as what it shows is the same, so typing, focus, the open tab and scroll positions survive.
"""
import json
import re

from gi.repository import Adw, GLib, Graphene, Gsk, Gtk, Pango

from . import openui_charts as charts
from . import openui_lang as lang
from .markdown import CodeBlock, Markdown
from .openui_lang import Action, StateRef, UiNode, number, to_text, truthy

VERTICAL = Gtk.Orientation.VERTICAL
_EMAIL = re.compile(r"[\w.+%-]{1,256}@[A-Za-z0-9][A-Za-z0-9-]{0,64}(\.[A-Za-z0-9][A-Za-z0-9-]{0,25})+")
_GAPS = {"none": 0, "s": 6, "l": 20}


# -------------------------------------------------------------------- layout

class _Columns(Gtk.LayoutManager):
    """Columns of the same width, as many as fit; children of a line are equally high."""

    LEAST = 100

    def __init__(self, gap):
        super().__init__()
        self.gap = gap

    @staticmethod
    def _children(widget):
        child = widget.get_first_child()
        while child:
            if child.should_layout():
                yield child
            child = child.get_next_sibling()

    def _split(self, widget, width):
        """The children line by line, and the width of a column."""
        kids = list(self._children(widget))
        if not kids:
            return [], 0
        least = max(self.LEAST, *(c.measure(Gtk.Orientation.HORIZONTAL, -1)[0] for c in kids))
        n = max(1, min(len(kids), int((width + self.gap) // (least + self.gap))))
        return [kids[i:i + n] for i in range(0, len(kids), n)], max(0, (width - self.gap * (n - 1)) // n)

    def do_get_request_mode(self, widget):
        return Gtk.SizeRequestMode.HEIGHT_FOR_WIDTH

    def _heights(self, widget, width):
        lines, column = self._split(widget, width)
        return lines, column, [max(c.measure(VERTICAL, column)[1] for c in kids) for kids in lines]

    def do_measure(self, widget, orientation, for_size):
        if orientation == Gtk.Orientation.HORIZONTAL:
            sizes = [c.measure(orientation, -1)[:2] for c in self._children(widget)]
            least = max((s[0] for s in sizes), default=0)
            most = max((s[1] for s in sizes), default=0) * len(sizes) + self.gap * max(0, len(sizes) - 1)
            return least, max(least, most), -1, -1
        if for_size < 0:
            for_size = self.do_measure(widget, Gtk.Orientation.HORIZONTAL, -1)[1]
        heights = self._heights(widget, for_size)[2]
        height = sum(heights) + self.gap * max(0, len(heights) - 1)
        return height, height, -1, -1

    def do_allocate(self, widget, width, height, baseline):
        lines, column, heights = self._heights(widget, width)
        y = 0
        most = len(lines[0]) if lines else 1
        rtl = widget.get_direction() == Gtk.TextDirection.RTL
        for kids, line_height in zip(lines, heights):
            for i, child in enumerate(kids):
                x = round(i * (width + self.gap) / most)  # So that the last one ends at the edge.
                wide = max(column, round((i + 1) * (width + self.gap) / most) - self.gap - x)
                child.allocate(wide, line_height, -1, _place(width - x - wide if rtl else x, y))
            y += line_height + self.gap


def _place(x, y):
    return Gsk.Transform.new().translate(Graphene.Point().init(x, y))


def _columns(gap):
    box = Gtk.Box()
    box.set_layout_manager(_Columns(gap))
    return box


def _column(gap=0, **properties):
    return Gtk.Box(orientation=VERTICAL, spacing=gap, **properties)


def _label(text, *css, **properties):
    return Gtk.Label(label=text or "", xalign=0, wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR, css_classes=list(css), **properties)


def _nodes(value):
    return [o for o in value if isinstance(o, UiNode)] if isinstance(value, list) else []


# -------------------------------------------------------------------- parts

class Part:
    """Something shown. `update` takes a new value and says whether the widget could be kept."""

    def __init__(self, view, form, value):
        self.view = view
        self.form = form
        self.value = value
        self.widget = self.build(value)

    def build(self, n):
        raise NotImplementedError

    def update(self, n):
        return False

    def fits(self, value, form):
        """Whether this can show the value; if so it does."""
        if type(value) is not type(self.value) or form != self.form or isinstance(value, UiNode) and value.name != self.value.name:
            return False
        if value != self.value:
            if not self.update(value):
                return False
            self.value = value
        return True


class Slots:
    """The parts in a box, by their place in the program: one that is not defined yet leaves a gap."""

    def __init__(self, view, form, box):
        self.view, self.form, self.box = view, form, box
        self.parts = []

    def fill(self, values):
        values = values if isinstance(values, list) else [values]
        before = None
        for i, value in enumerate(values):
            old = self.parts[i] if i < len(self.parts) else None
            if old and value is not None and old.fits(value, self.form):
                before = old.widget
                continue
            if old:
                self.box.remove(old.widget)
            part = self.view.part(value, self.form)
            if part:
                self.box.insert_child_after(part.widget, before)
                before = part.widget
            self.parts[i:i + 1] = [part]
        for part in self.parts[len(values):]:
            if part:
                self.box.remove(part.widget)
        del self.parts[len(values):]


class Text(Part):
    def build(self, value):
        self.text = Markdown(self.view.folder)
        self.text.set_text(to_text(value), whole=True)
        return self.text

    def update(self, value):
        self.text.set_text(to_text(value), whole=True)
        return True


class Group(Part):
    """An array where a component was expected."""

    def build(self, value):
        box = _column(12)
        self.slots = Slots(self.view, self.form, box)
        self.slots.fill(value)
        return box

    def update(self, value):
        self.slots.fill(value)
        return True


class Unknown(Group):
    """Shows its children if it has any; it may be a typo."""

    @staticmethod
    def _inside(n):
        kids = [a for a in [*n.args, *n.named.values()] if isinstance(a, (UiNode, list))]
        return kids or [to_text(n.args[0]) if n.args else ""]

    def build(self, n):
        return super().build(self._inside(n))

    def update(self, n):
        return super().update(self._inside(n))


class Stack(Part):
    @staticmethod
    def _style(n):
        return n.string("direction"), n.string("gap"), n.string("align")

    def build(self, n):
        direction, gap, align = self._style(n)
        gap = _GAPS.get(gap, 12)
        self.align = {"center": Gtk.Align.CENTER, "end": Gtk.Align.END}.get(align) if direction != "row" else None
        box = _columns(gap) if direction == "row" else _column(gap)
        self.slots = Slots(self.view, self.form, box)
        self._fill(n)
        return box

    def _fill(self, n):
        self.slots.fill(n.arg("children"))
        for part in self.slots.parts:
            # Charts, forms and the like take the whole width anyway.
            if part and self.align and isinstance(part.value, (str, UiNode)) and not isinstance(part, (Stack, Card, Form)) \
                    and not isinstance(part.widget, charts.Chart):
                part.widget.set_halign(self.align)

    def update(self, n):
        if self._style(n) != self._style(self.value):
            return False
        self._fill(n)
        return True


class Card(Part):
    def build(self, n):
        variant = n.string("variant")
        box = _column(10, css_classes=[] if variant == "plain" else ["ui-card", "filled"] if variant == "filled" else ["ui-card"])
        self.slots = Slots(self.view, self.form, box)
        self.slots.fill(n.arg("children"))
        return box

    def update(self, n):
        if n.string("variant") != self.value.string("variant"):
            return False
        self.slots.fill(n.arg("children"))
        return True


class CardHeader(Part):
    def build(self, n):
        box = _column()
        box.append(_label(n.string("title"), "ui-title"))
        if n.string("subtitle"):
            box.append(_label(n.string("subtitle"), "small", "secondary"))
        return box


class TextContent(Part):
    def build(self, n):
        self.text = Markdown(self.view.folder)
        variant = n.string("variant")
        if variant in ("small", "muted", "large", "large-heavy", "heading"):
            self.text.add_css_class("ui-" + variant)
        self.text.set_text(n.string("text") or "", whole=True)
        return self.text

    def update(self, n):
        if n.string("variant") != self.value.string("variant"):
            return False
        self.text.set_text(n.string("text") or "", whole=True)
        return True


class Callout(Part):
    MARKS = {"success": "✓", "warning": "!", "error": "✕"}

    def build(self, n):
        variant = n.string("variant") if n.string("variant") in self.MARKS else "info"
        box = Gtk.Box(spacing=10, css_classes=["ui-callout"])
        box.append(Gtk.Label(label=self.MARKS.get(variant, "i"), valign=Gtk.Align.START, css_classes=["ui-mark", variant]))
        body = _column(2, hexpand=True)
        if n.string("title"):
            body.append(_label(n.string("title"), "medium"))
        text = Markdown(self.view.folder)
        text.set_text(n.string("text") or "", whole=True)
        body.append(text)
        box.append(body)
        return box


class Divider(Part):
    def build(self, n):
        return Gtk.Box(css_classes=["rule"], valign=Gtk.Align.CENTER)


class Stat(Part):
    def build(self, n):
        box = _column(1, css_classes=["ui-card", "ui-stat"])
        box.append(_label(n.string("label"), "tiny", "secondary"))
        box.append(_label(n.string("value"), "ui-value"))
        if n.string("change"):
            trend = n.string("trend")
            # An arrow and words, never color alone.
            arrow, css = {"up": ("▲ ", "ui-up"), "down": ("▼ ", "error-text")}.get(trend, ("", "secondary"))
            box.append(_label(arrow + n.string("change"), "tiny", css))
        return box


class Progress(Part):
    def build(self, n):
        box = _column(4)
        line = Gtk.Box(spacing=8)
        self.name = _label("", "small", hexpand=True)
        self.share = Gtk.Label(css_classes=["small", "secondary"], valign=Gtk.Align.START)
        line.append(self.name)
        line.append(self.share)
        self.bar = Gtk.ProgressBar(css_classes=["ui-progress"])
        box.append(line)
        box.append(self.bar)
        self.update(n)
        return box

    def update(self, n):
        most = 100 if n.arg("max") is None else number(n.arg("max"))
        fraction = max(0, min(1, number(n.arg("value")) / most)) if most > 0 else 0
        self.name.set_text(n.string("label") or "")
        self.share.set_text(f"{int(fraction * 100 + .5)}%")
        self.bar.set_fraction(fraction)
        return True


class Tags(Part):
    def build(self, n):
        box = Adw.WrapBox(child_spacing=6, line_spacing=6)
        for item in n.arg("items") if isinstance(n.arg("items"), list) else []:
            box.append(Gtk.Label(label=to_text(item), css_classes=["ui-tag"], ellipsize=Pango.EllipsizeMode.END))
        return box


class List(Part):
    def build(self, n):
        box = _column(4)
        ordered = truthy(n.arg("ordered"))
        for i, item in enumerate(n.arg("items") if isinstance(n.arg("items"), list) else [], 1):
            row = Gtk.Box(spacing=8)
            row.append(Gtk.Label(label=f"{i}." if ordered else "•", xalign=1 if ordered else .5, yalign=0,
                                 width_request=20 if ordered else 12, css_classes=["prose", "ui-marker"]))
            part = self.view.part(item, None)
            if part:
                part.widget.set_hexpand(True)
                row.append(part.widget)
            box.append(row)
        return box


class Table(Part):
    def build(self, n):
        columns = [n] if n.name == "Col" else _nodes(n.arg("columns"))
        grid = Gtk.Grid(css_classes=["ui-table"])
        rows = max((len(c.arg("values")) for c in columns if isinstance(c.arg("values"), list)), default=0)
        for x, column in enumerate(columns):
            values = column.arg("values") if isinstance(column.arg("values"), list) else []
            align = column.string("align")
            end = align == "end" if align else bool(values) and all(v is None or isinstance(v, float) for v in values)
            for y in range(rows + 1):
                text = to_text(values[y - 1] if y <= len(values) else None) if y else column.string("label") or ""
                cell = _label(text, *(["ui-cell"] + (["head"] if not y else []) + (["first"] if not x else [])),
                              hexpand=True, selectable=bool(y), max_width_chars=34, width_chars=min(len(text), 8))
                cell.set_xalign(1 if end else 0)
                cell.set_justify(Gtk.Justification.RIGHT if end else Gtk.Justification.LEFT)
                cell.set_yalign(0)
                grid.attach(cell, x, y, 1, 1)
        return Gtk.ScrolledWindow(child=grid, vscrollbar_policy=Gtk.PolicyType.NEVER, propagate_natural_height=True,
                                  propagate_natural_width=True)


class Code(Part):
    def build(self, n):
        return CodeBlock(n.string("code") or "")


class ChartPart(Part):
    def build(self, n):
        names = charts.labels(n.arg("labels"))
        if n.name == "PieChart":
            return charts.pie(names, charts.values(n.arg("values")), n.string("variant") == "donut")
        data = charts.series(n.arg("series"))
        return charts.line(names, data) if n.name == "LineChart" else charts.bar(names, data, n.string("variant") == "horizontal")


class Tabs(Part):
    def build(self, n):
        box = _column(10)
        self.bar = Adw.WrapBox(child_spacing=6, line_spacing=6)
        self.pages = Gtk.Stack(vhomogeneous=False, hhomogeneous=False, transition_type=Gtk.StackTransitionType.CROSSFADE,
                               transition_duration=120)
        box.append(self.bar)
        box.append(self.pages)
        self.tabs = []  # (button, slots, page)
        self.update(n)
        return box

    def update(self, n):
        items = _nodes(n.arg("items"))
        for i, item in enumerate(items):
            if i == len(self.tabs):
                page = _column(10)
                self.pages.add_child(page)
                button = Gtk.ToggleButton(css_classes=["neutral", "ui-tab"], group=self.tabs[0][0] if self.tabs else None)
                button.connect("toggled", lambda b, page=page: b.get_active() and self.pages.set_visible_child(page))
                self.bar.append(button)
                self.tabs.append((button, Slots(self.view, self.form, page), page))
                button.set_active(i == 0)
            button, slots, _ = self.tabs[i]
            button.set_label(item.string("label") or "")
            slots.fill(item.arg("children"))
        while len(self.tabs) > len(items):
            button, _, page = self.tabs.pop()
            self.bar.remove(button)
            self.pages.remove(page)
            if button.get_active() and self.tabs:
                self.tabs[-1][0].set_active(True)
        return True


class Accordion(Part):
    def build(self, n):
        box = _column()
        self.sections = []  # (outer box, title, slots)
        self.box = box
        self.update(n)
        return box

    def update(self, n):
        items = _nodes(n.arg("items"))
        for i, item in enumerate(items):
            if i == len(self.sections):
                self._add(truthy(item.arg("open")))
            _, title, slots = self.sections[i]
            title.set_text(item.string("title") or "")
            slots.fill(item.arg("children"))
        while len(self.sections) > len(items):
            self.box.remove(self.sections.pop()[0])
        return True

    def _add(self, is_open):
        outer = _column(css_classes=["ui-section", "open"] if is_open else ["ui-section"])
        line = Gtk.Box(spacing=8)
        line.append(Gtk.Image(icon_name="oc-chevron-symbolic", pixel_size=16, css_classes=["tertiary", "chevron"]))
        title = _label("", "medium", hexpand=True)
        line.append(title)
        body = _column(8, css_classes=["ui-section-body"])
        reveal = Gtk.Revealer(child=body, reveal_child=is_open, transition_duration=200)
        head = Gtk.Button(child=line, css_classes=["row"])

        def toggle(*_):
            on = not reveal.get_reveal_child()
            reveal.set_reveal_child(on)
            (outer.add_css_class if on else outer.remove_css_class)("open")
            head.update_state([Gtk.AccessibleState.EXPANDED], [int(on)])
        head.connect("clicked", toggle)
        head.update_state([Gtk.AccessibleState.EXPANDED], [int(is_open)])
        outer.append(head)
        outer.append(reveal)
        self.box.append(outer)
        self.sections.append((outer, title, Slots(self.view, self.form, body)))


class Button(Part):
    def build(self, n):
        variant = n.string("variant")
        css = {"primary": ["primary"], "ghost": ["ui-ghost"], "danger": ["neutral", "error-text"]}.get(variant, ["neutral"])
        self.button = Gtk.Button(css_classes=css, halign=Gtk.Align.START, valign=Gtk.Align.CENTER,
                                 child=Gtk.Label(ellipsize=Pango.EllipsizeMode.END))
        self.button.connect("clicked", lambda *_: self.view.run(self.value.arg("action"), self.form))
        self.update(n)
        return self.button

    def update(self, n):
        if n.string("variant") != self.value.string("variant"):
            return False
        self.button.get_child().set_text(n.string("label") or "")
        self.button.set_sensitive(isinstance(n.arg("action"), Action))
        return True


class Buttons(Part):
    def build(self, n):
        box = Adw.WrapBox(child_spacing=8, line_spacing=8)
        self.slots = Slots(self.view, self.form, box)
        self.slots.fill(n.arg("buttons"))
        return box

    def update(self, n):
        self.slots.fill(n.arg("buttons"))
        return True


class Form(Part):
    def build(self, n):
        self.id = n.string("id") or self.view.name("form")
        box = _column()
        controls = _column(12)
        buttons = _column(margin_top=14)
        box.append(controls)
        box.append(buttons)
        self.controls = Slots(self.view, self.id, controls)
        self.buttons = Slots(self.view, self.id, buttons)
        self.update(n)
        return box

    def update(self, n):
        if n.string("id") != self.value.string("id"):
            return False
        self.controls.fill(n.arg("controls"))
        self.buttons.fill(n.arg("buttons"))
        return True


class FormControl(Part):
    def build(self, n):
        box = _column(5)
        self.label = _label("", "small", "medium")
        self.hint = _label("", "tiny", "secondary")
        field = _column()
        for widget in (self.label, field, self.hint):
            box.append(widget)
        self.field = Slots(self.view, self.form, field)
        self.update(n)
        return box

    def update(self, n):
        self.label.set_text(n.string("label") or "")
        self.hint.set_text(n.string("hint") or "")
        self.hint.set_visible(bool(n.string("hint")))
        self.field.fill(n.arg("field"))
        return True


# -------------------------------------------------------------------- fields

class Field(Part):
    """Holds one value of the form. What the user entered wins over what the program says, except for
    a $variable, which others can change too."""

    def build(self, n):
        self.name = n.string("name") or self.view.name(n.name.lower())
        self.quiet = True
        box = _column(3)
        self.input = self.make(n)
        self.problem = _label("", "tiny", "error-text", visible=False)
        box.append(self.input)
        box.append(self.problem)
        value = self.view.form[self.name] if self.name in self.view.form and not n.bound else n.arg("value")
        self.put(self.clean(value))
        self.view.form[self.name] = self.get()
        self.quiet = False
        return box

    def update(self, n):
        same = [n.arg(p) == self.value.arg(p) for p in lang.PARAMS[n.name] if p != "value"]
        if not all(same) or n.bound != self.value.bound:
            return False
        if n.bound and self.clean(n.arg("value")) != self.get():
            self.quiet = True
            self.put(self.clean(n.arg("value")))
            self.view.form[self.name] = self.get()
            self.quiet = False
        return True

    def clean(self, value):
        """The program's value as `get` would give it."""
        return "" if value is None else to_text(value)

    def changed(self, *_):
        if self.quiet:
            return
        self.set_problem(None)
        self.view.form[self.name] = self.get()
        if self.value.bound:
            self.view.set_state(self.value.bound, self.stored())

    def stored(self):
        """What a bound $variable gets."""
        return self.get()

    def rules(self):
        rules = self.value.arg("rules") if "rules" in lang.PARAMS[self.value.name] else None
        if rules is True:
            return ["required"]
        words = rules if isinstance(rules, list) else re.split(r"[,|\s]+", rules) if isinstance(rules, str) else []
        return [to_text(r).strip().lower() for r in words]

    def check(self):
        rules = self.rules()
        text = to_text(self.get()).strip()
        email = "email" in rules or self.value.name == "Input" and self.value.string("type") == "email"
        problem = "Required" if "required" in rules and not text else \
            "Not a valid email address" if email and text and not _EMAIL.fullmatch(text) else None
        self.set_problem(problem)
        return problem is None

    def set_problem(self, text):
        self.problem.set_text(text or "")
        self.problem.set_visible(bool(text))
        (self.input.add_css_class if text else self.input.remove_css_class)("ui-wrong")

    def focus(self):
        self.input.grab_focus()


class Input(Field):
    PURPOSES = {"number": Gtk.InputPurpose.NUMBER, "email": Gtk.InputPurpose.EMAIL, "password": Gtk.InputPurpose.PASSWORD,
                "url": Gtk.InputPurpose.URL}

    def make(self, n):
        self.kind = n.string("type")
        entry = Gtk.Entry(css_classes=["ui-input"], placeholder_text=n.string("placeholder"),
                          input_purpose=self.PURPOSES.get(self.kind, Gtk.InputPurpose.FREE_FORM),
                          visibility=self.kind != "password")
        entry.connect("changed", self._typed)
        return entry

    def _typed(self, entry):
        text = entry.get_text()
        if self.kind == "number" and (allowed := re.sub(r"[^\d.,+-]", "", text)) != text:
            at = entry.get_position()
            entry.set_text(allowed)  # Comes back here.
            entry.set_position(max(0, at - 1))
            return
        self.changed()

    def put(self, value):
        self.input.set_text(value)

    def get(self):
        return self.input.get_text()

    def stored(self):
        return number(self.get()) if self.kind == "number" else self.get()

    def update(self, n):
        # "2." is on its way to 2.5: the number is the same, so what was typed stays.
        if self.kind == "number" and n.bound and number(self.get()) == number(n.arg("value")):
            n = UiNode(n.name, n.args, {**n.named, "value": self.get()}, n.bound)
        return super().update(n)


class TextArea(Field):
    def make(self, n):
        self.view_ = Gtk.TextView(wrap_mode=Gtk.WrapMode.WORD_CHAR, accepts_tab=False, height_request=66)
        self.buffer = self.view_.get_buffer()
        hint = Gtk.Label(label=n.string("placeholder") or "", xalign=0, wrap=True, css_classes=["placeholder"], can_target=False,
                         halign=Gtk.Align.START, valign=Gtk.Align.START)
        self.buffer.connect("changed", lambda b: hint.set_visible(b.get_char_count() == 0))
        self.buffer.connect("changed", self.changed)
        scroll = Gtk.ScrolledWindow(child=self.view_, propagate_natural_height=True, max_content_height=240,
                                    hscrollbar_policy=Gtk.PolicyType.NEVER)
        box = Gtk.Overlay(child=scroll, css_classes=["ui-input", "ui-area"])
        box.add_overlay(hint)
        return box

    def put(self, value):
        self.buffer.set_text(value)

    def get(self):
        return self.buffer.get_text(*self.buffer.get_bounds(), False)

    def focus(self):
        self.view_.grab_focus()


class Select(Field):
    def make(self, n):
        self.options = []  # (value, label)
        for item in n.arg("items") if isinstance(n.arg("items"), list) else []:
            if isinstance(item, UiNode):
                value = item.string("value") or ""
                self.options.append((value, item.string("label") or value))
            elif item is not None:
                self.options.append((to_text(item), to_text(item)))
        self.current = ""
        line = Gtk.Box(spacing=8)
        self.shown = Gtk.Label(xalign=0, hexpand=True, ellipsize=Pango.EllipsizeMode.END)
        line.append(self.shown)
        line.append(Gtk.Image(icon_name="pan-down-symbolic", css_classes=["tertiary"]))
        self.list = Gtk.ListBox(css_classes=["conversations"], selection_mode=Gtk.SelectionMode.BROWSE)
        for _, label in self.options:
            self.list.append(Gtk.ListBoxRow(child=_label(label, valign=Gtk.Align.CENTER)))
        self.list.connect("row-activated", self._chosen)
        scroll = Gtk.ScrolledWindow(child=self.list, propagate_natural_height=True, propagate_natural_width=True,
                                    max_content_height=320, hscrollbar_policy=Gtk.PolicyType.NEVER)
        self.popover = Gtk.Popover(child=scroll, has_arrow=False, css_classes=["menu-like"])
        button = Gtk.MenuButton(child=line, popover=self.popover, css_classes=["ui-select"])
        self.popover.connect("map", lambda *_: scroll.set_size_request(button.get_width() - 18, -1))
        return button

    def _chosen(self, _, row):
        self.popover.popdown()
        self.put(self.options[row.get_index()][0])
        self.changed()

    def put(self, value):
        self.current = value
        i = next((i for i, (v, _) in enumerate(self.options) if v == value), -1)
        self.shown.set_text(self.options[i][1] if i >= 0 else self.value.string("placeholder") or "")
        self.shown.set_css_classes([] if i >= 0 else ["placeholder"])
        self.list.select_row(self.list.get_row_at_index(i) if i >= 0 else None)

    def get(self):
        return self.current


class Checkbox(Field):
    def make(self, n):
        box = Gtk.CheckButton(child=_label(n.string("label"), "prose"), css_classes=["ui-check"])
        box.connect("toggled", self.changed)
        return box

    def clean(self, value):
        return truthy(value)

    def put(self, value):
        self.input.set_active(value)

    def get(self):
        return self.input.get_active()


class Slider(Field):
    def make(self, n):
        self.low = number(n.arg("min"))
        high = 100.0 if n.arg("max") is None else number(n.arg("max"))
        self.step = 1.0 if n.arg("step") is None else max(1e-9, number(n.arg("step")))
        if high <= self.low:
            high = self.low + 1
        self.steps = max(1, min(10_000, int((high - self.low) / self.step + .5)))
        box = Gtk.Box(spacing=8)
        self.scale = Gtk.Scale(adjustment=Gtk.Adjustment(lower=0, upper=self.steps, step_increment=1, page_increment=max(1, self.steps / 10)),
                               hexpand=True, round_digits=0, css_classes=["ui-slider"])
        self.shown = Gtk.Label(xalign=1, width_chars=5, css_classes=["ui-number"])
        self.scale.connect("value-changed", self._moved)
        box.append(self.scale)
        box.append(self.shown)
        return box

    def _moved(self, *_):
        self.shown.set_text(to_text(self.get()))
        self.changed()

    def clean(self, value):
        """The closest the slider can be."""
        at = 0 if value is None else (number(value) - self.low) / self.step
        return self.low + max(0, min(self.steps, int(at + .5))) * self.step

    def put(self, value):
        self.scale.set_value(round((value - self.low) / self.step))
        self.shown.set_text(to_text(value))

    def get(self):
        return self.low + round(self.scale.get_value()) * self.step


_PARTS = {cls.__name__: cls for cls in (Stack, Card, CardHeader, TextContent, Callout, Divider, Stat, Progress, Tags, List,
                                        Table, Tabs, Accordion, Button, Buttons, Form, FormControl, Input, TextArea,
                                        Select, Checkbox, Slider)}
_PARTS.update(Col=Table, CodeBlock=Code, BarChart=ChartPart, LineChart=ChartPart, PieChart=ChartPart)


# -------------------------------------------------------------------- a program

class Program(Gtk.Box):
    """One ```openui-lang block of a message, with its state and what was entered."""

    def __init__(self, folder, on_prompt):
        super().__init__(orientation=VERTICAL)
        self.folder = folder
        self._on_prompt = on_prompt
        self.state = {}
        self.form = {}  # Field values by name, in the order the fields appeared.
        self._source = None
        self._streaming = False
        self._eval = None
        self._names = 0
        self._redraw = 0
        self._building = 0
        box = _column()
        self._slots = Slots(self, None, box)
        self.append(box)
        self._problems = _label("", "ui-problems", visible=False, margin_top=6, selectable=True)
        self.append(self._problems)

    def set_program(self, source, streaming):
        if streaming and self._source is not None and self._streaming and \
                source[:source.rfind("\n") + 1] == self._source[:self._source.rfind("\n") + 1]:
            return  # Only whole lines count while more arrives.
        if (source, streaming) == (self._source, self._streaming):
            return
        self._source, self._streaming = source, streaming
        self._eval = lang.Evaluator(lang.parse(source, streaming), self.state)
        self._show()

    def _show(self):
        errors = list(self._eval.program.errors)
        try:
            root = self._eval.root()
            self._slots.fill(root if not isinstance(root, list) else [root])
        except (RecursionError, TypeError, ValueError, OverflowError) as e:
            errors.append(str(e))
        if not self._streaming and not any(self._slots.parts):
            self._problems.set_text("\n".join(["(nothing to show)", *errors[:3]]))
        else:  # Quietly: the rest is shown.
            self._problems.set_text("Some of this could not be shown:\n" + "\n".join(errors[:3]) if errors else "")
        self._problems.set_visible(not self._streaming and bool(self._problems.get_text()))

    def part(self, value, form):
        if value is None or value == "" or isinstance(value, Action):
            return None
        if isinstance(value, UiNode):
            kind = _PARTS.get(value.name, Unknown)
        else:
            kind = Group if isinstance(value, list) else Text
        self._building += 1
        try:
            part = kind(self, form, value)
        finally:
            self._building -= 1
        if self._streaming and not self._building:
            part.widget.add_css_class("item")  # Slides in, as messages do.
        return part

    def name(self, kind):
        self._names += 1
        return f"{kind}{self._names - 1}"

    # ---------------------------------------------------------------- state and actions

    def set_state(self, name, value):
        self.state[name] = value
        if not self._redraw:  # Not at once: the widget that changed is still telling others.
            self._redraw = GLib.idle_add(self._draw_again)

    def _draw_again(self):
        self._redraw = 0
        self._show()
        return GLib.SOURCE_REMOVE

    def _fields(self):
        """Every field shown, in order."""
        found = []

        def visit(o):
            if isinstance(o, Field):
                found.append(o)
            for value in vars(o).values():
                for item in value if isinstance(value, list) else [value]:
                    for one in item if isinstance(item, tuple) else [item]:
                        if isinstance(one, Slots):
                            for part in filter(None, one.parts):
                                visit(part)
        for part in filter(None, self._slots.parts):
            visit(part)
        return found

    def run(self, action, form):
        if not isinstance(action, Action):
            return
        if form is not None:
            wrong = [f for f in self._fields() if f.form == form and not f.check()]
            if wrong:
                wrong[0].focus()
                return
        redraw = False
        for step in action.steps:
            args = step.args
            first = args[0] if args else None
            if step.name == "ToAssistant":
                context = self._eval.now(args[1]) if len(args) > 1 else None
                self._on_prompt(self._prompt("" if first is None else to_text(self._eval.now(first)), context, form))
            elif step.name == "OpenUrl" and first is not None:
                url = to_text(self._eval.now(first))
                if url.lower().startswith(("http://", "https://")):  # Never files or other programs.
                    Gtk.UriLauncher.new(url).launch(self.get_root(), None, None)
            elif step.name == "Set" and len(args) > 1 and isinstance(first, StateRef):
                self.state[first.name] = self._eval.now(args[1])
                redraw = True
            elif step.name == "Reset":
                for ref in args:
                    if isinstance(ref, StateRef):
                        default = self._eval.program.state.get(ref.name)
                        self.state[ref.name] = None if default is None else self._eval.now(default)
                        redraw = True
        if redraw:
            self._show()

    def _prompt(self, message, context, form):
        """What the agent is told: the button's message, then the form and the context as JSON."""
        out = message
        if self.form:
            out += "\n\nForm" + (f' "{form}"' if form is not None else "") + ": " + _json(self.form)
        return out if context is None else out + "\n\nContext: " + _json(context)

    def recolor(self):
        _recolor(self)


def _json(value):
    def plain(v):
        if isinstance(v, dict):
            return {str(k): plain(o) for k, o in v.items()}
        if isinstance(v, list):
            return [plain(o) for o in v]
        if isinstance(v, float):
            return int(v) if v.is_integer() and abs(v) < 1e15 else float(to_text(v)) if abs(v) < float("inf") else None
        return v if v is None or isinstance(v, bool) else to_text(v)
    return json.dumps(plain(value), ensure_ascii=False, separators=(",", ":"))


def _recolor(widget):
    """Markdown has its colors in the text, charts are drawn with them."""
    child = widget.get_first_child()
    while child:
        following = child.get_next_sibling()
        if isinstance(child, (Markdown, charts.Chart)):
            child.recolor()
        else:
            _recolor(child)
        child = following


# -------------------------------------------------------------------- a message

class Message(Gtk.Box):
    """The body of an answer: Markdown, with programs between it. Only what grew is shown again."""

    def __init__(self, folder, on_prompt):
        super().__init__(orientation=VERTICAL, spacing=12)
        self._folder = folder
        self._on_prompt = on_prompt
        self._text = None
        self._whole = False
        self._parts = []

    def set_text(self, text, whole=False):
        """`whole` once no more follows."""
        if text == self._text and self._whole and not whole:
            return  # A finished answer looked at again.
        self._text, self._whole = text, whole
        if not whole:
            text = _hold_back(text)
        segments = [s for s in lang.split(text) if s.ui or s.text.strip()] if "```" in text else [lang.Segment(False, text)]
        for i, segment in enumerate(segments):
            part = self._parts[i] if i < len(self._parts) else None
            if part is None or segment.ui != isinstance(part, Program):
                self._cut(i)
                part = Program(self._folder, self._on_prompt) if segment.ui else Markdown(self._folder)
                self._parts.append(part)
                self.append(part)
            if segment.ui:
                part.set_program(segment.text, not whole and not segment.closed)
            else:
                part.set_text(segment.text.strip("\n") if len(segments) > 1 else segment.text, whole=whole)
        self._cut(len(segments))

    def _cut(self, count):
        for part in self._parts[count:]:
            self.remove(part)
        del self._parts[count:]

    def recolor(self):
        for part in self._parts:
            part.recolor()


def _hold_back(text):
    """Without a last line that may become the start of a program, which would show as code first."""
    at = text.rfind("\n") + 1
    last = text[at:].strip()
    return text[:at] if last and "```openui-lang".startswith(last) and last.startswith("`") else text
