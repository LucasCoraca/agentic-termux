"""Markdown as native widgets, updated in place while a reply streams in."""
import os

from gi.repository import Gdk, GLib, Gtk, Pango
from markdown_it import MarkdownIt

from . import file_links, theme

# breaks: models put steps on separate lines without blank lines between them.
_parser = MarkdownIt("commonmark", {"breaks": True, "html": False}).enable(["table", "strikethrough"])
_WEB = ("http://", "https://", "mailto:")

escape = GLib.markup_escape_text


def _inline(tokens, folder):
    """Inline tokens as Pango markup."""
    code = theme.colors()["strong"]
    out = []
    links = []
    for t in tokens:
        kind = t.type
        if kind == "text":
            out.append(escape(t.content))
        elif kind in ("softbreak", "hardbreak"):
            out.append("\n")
        elif kind == "strong_open":
            out.append('<span weight="620">')
        elif kind == "em_open":
            out.append("<i>")
        elif kind == "s_open":
            out.append("<s>")
        elif kind == "strong_close":
            out.append("</span>")
        elif kind == "em_close":
            out.append("</i>")
        elif kind == "s_close":
            out.append("</s>")
        elif kind == "link_open":
            url = t.attrGet("href") or ""
            if not url.startswith(_WEB):
                target = file_links.resolve(url, folder)
                url = file_links.uri(target) if target else ""
            ok = bool(url) and not t.attrGet("href").startswith("#")
            links.append(ok)
            if ok:
                out.append(f'<a href="{escape(url)}">')
        elif kind == "link_close":
            if links.pop():
                out.append("</a>")
        elif kind == "image":
            out.append(escape(t.content or t.attrGet("src") or ""))
        elif kind == "code_inline":
            # The thin spaces are Inter's: in a monospaced font they are as wide as any other.
            text = (f'<span background="{code}">\u2009<span font_family="OpenMono Nerd" size="93%">'
                    f'{escape(t.content)}</span>\u2009</span>')
            path = _file(t.content, folder)
            # A link inside a link is not valid markup.
            out.append(f'<a href="{escape(path)}">{text}</a>' if path and not any(links) else text)
        else:
            out.append(escape(t.content))
    return "".join(out)


def _file(text, folder):
    """file:// address of a path the agent mentioned, if there is such a file."""
    target = file_links.resolve(text, folder) if file_links.looks_like_path(text) else None
    return file_links.uri(target) if target and os.path.exists(target[0]) else None


def text_label(css, selectable=True):
    label = Gtk.Label(xalign=0, wrap=True, selectable=selectable, css_classes=css)
    label.set_wrap_mode(Pango.WrapMode.WORD_CHAR)
    return label


def _on_link(label, uri):
    if uri.startswith("file://"):
        label.get_root().open_file(*file_links.parse(uri, "/"))
        return True
    return False


def _prose(markup, *css):
    label = text_label(["prose", *css])
    label.set_markup(markup)
    label.connect("activate-link", _on_link)
    return label


class CodeBlock(Gtk.Overlay):
    def __init__(self, text):
        super().__init__(css_classes=["code"])
        self.label = Gtk.Label(xalign=0, selectable=True, css_classes=["mono"])
        scroll = Gtk.ScrolledWindow(child=self.label, vscrollbar_policy=Gtk.PolicyType.NEVER, propagate_natural_height=True)
        self.set_child(scroll)
        copy = Gtk.Button(icon_name="oc-copy-symbolic", css_classes=["icon", "small-icon"], tooltip_text="Copy",
                          halign=Gtk.Align.END, valign=Gtk.Align.START)
        copy.connect("clicked", lambda *_: copy_text(copy, self.label.get_text()))
        self.add_overlay(copy)
        self.set_text(text)

    def set_text(self, text):
        self.label.set_text(text.rstrip("\n"))


def copy_text(button, text):
    Gdk.Display.get_default().get_clipboard().set(text)
    button.set_icon_name("object-select-symbolic")
    GLib.timeout_add(1200, lambda: button.set_icon_name("oc-copy-symbolic"))


def _split(tokens):
    """Groups tokens into (opening token, tokens inside) for each block at this level."""
    i = 0
    while i < len(tokens):
        start = i
        depth = tokens[i].nesting
        while depth > 0:
            i += 1
            depth += tokens[i].nesting
        yield tokens[start], tokens[start + 1:i]
        i += 1


def _build(token, inside, folder):
    kind = token.type
    if kind == "paragraph_open":
        return _prose(_inline(inside[0].children, folder))
    if kind == "heading_open":
        return _prose(_inline(inside[0].children, folder), "h" + str(min(3, int(token.tag[1]))))
    if kind in ("fence", "code_block"):
        return CodeBlock(token.content)
    if kind in ("bullet_list_open", "ordered_list_open"):
        return _list(token, inside, folder)
    if kind == "blockquote_open":
        box = _column(inside, folder)
        box.add_css_class("quote")
        return box
    if kind == "table_open":
        return _table(inside, folder)
    if kind == "hr":
        return Gtk.Box(css_classes=["rule"])
    return _prose(escape(token.content))


def _column(tokens, folder, spacing=12):
    box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=spacing)
    for token, inside in _split(tokens):
        box.append(_build(token, inside, folder))
    return box


def _list(token, inside, folder):
    # In a tight list the parser hides the paragraphs.
    tight = any(t.type == "paragraph_open" and t.hidden for t in inside)
    box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4 if tight else 10)
    number = int(token.attrGet("start") or 1)
    for _, item in _split(inside):
        row = Gtk.Box(spacing=8)
        mark = "•"
        if token.type == "ordered_list_open":
            mark = f"{number}."
            number += 1
        row.append(Gtk.Label(label=mark, xalign=1, yalign=0, width_request=18, css_classes=["prose"]))
        content = _column(item, folder, 4 if tight else 10)
        content.set_hexpand(True)
        row.append(content)
        box.append(row)
    return box


def _table(tokens, folder):
    grid = Gtk.Grid(css_classes=["table"])
    rows = [[t.children for t in inside if t.type == "inline"]
            for _, section in _split(tokens) for _, inside in _split(section)]
    for y, row in enumerate(rows):
        for x, cell in enumerate(row):
            label = _prose(_inline(cell, folder), "cell")
            label.set_hexpand(True)
            label.set_yalign(0)
            label.set_width_chars(min(12, max((len(c.content) for c in cell), default=0)))
            for name, on in (("head", y == 0), ("odd", y and y % 2 == 0), ("last-row", y == len(rows) - 1),
                             ("last-column", x == len(row) - 1)):
                if on:
                    label.add_css_class(name)
            grid.attach(label, x, y, 1, 1)
    return grid


class Markdown(Gtk.Box):
    """Shows Markdown text. `set_text` with a longer version of the same text only touches the end."""

    def __init__(self, folder):
        super().__init__(orientation=Gtk.Orientation.VERTICAL, spacing=14)
        self._folder = folder
        self._text = ""
        # What is shown: (kind, source, widget) of each block.
        self._blocks = []
        # Where the last block starts. Text can only still change that one, so while more
        # arrives only it is read again: the cost does not grow with the reply.
        self._last = 0

    def set_text(self, text, whole=False):
        """`whole` reads everything again: a link's address may come after its use."""
        if text == self._text and not whole:
            return
        grown = not whole and self._blocks and text.startswith(self._text)
        keep, start = (len(self._blocks) - 1, self._last) if grown else (0, 0)
        self._text = text
        tail = text[start:]
        lines = tail.splitlines(keepends=True)
        offset = 0
        new = []
        env = {}
        tokens = _parser.parse(tail, env)
        if whole and env.get("references"):
            self._cut(0)  # The same source can now mean something else.
        for token, inside in _split(tokens):
            first, end = token.map or (0, len(lines))
            source = "".join(lines[first:end])
            offset = sum(map(len, lines[:first]))
            new.append((token, inside, source))
        for i, (token, inside, source) in enumerate(new):
            at = keep + i
            old = self._blocks[at] if at < len(self._blocks) else None
            if old and old[0] == token.type:
                widget = old[2]
                if old[1] == source:
                    continue
                if token.type == "paragraph_open":
                    widget.set_markup(_inline(inside[0].children, self._folder))
                    self._blocks[at] = (token.type, source, widget)
                    continue
                if token.type == "fence":
                    widget.set_text(token.content)
                    self._blocks[at] = (token.type, source, widget)
                    continue
            self._cut(at)
            widget = _build(token, inside, self._folder)
            self.append(widget)
            self._blocks.append((token.type, source, widget))
        self._cut(keep + len(new))
        self._last = start + offset

    def _cut(self, count):
        for _, _, widget in self._blocks[count:]:
            self.remove(widget)
        del self._blocks[count:]

    def recolor(self):
        """Builds everything again: colors are part of the markup."""
        text, self._text = self._text, ""
        self._cut(0)
        self._last = 0
        self.set_text(text)
