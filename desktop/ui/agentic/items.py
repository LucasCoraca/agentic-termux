"""What a conversation is made of: messages, tool calls, notes. One widget for each item."""
import json

from gi.repository import Gtk, Pango

from .markdown import Markdown, copy_text, text_label
from .openui import Message

VERTICAL = Gtk.Orientation.VERTICAL
IMAGES = (".png", ".jpg", ".jpeg", ".webp", ".gif")

TOOL_ICONS = {
    "shell": "tool-shell", "read": "tool-read", "write": "tool-write", "list": "tool-search", "skill": "tool-todo",
    "skill_manage": "tool-todo", "agent": "tool-agent", "subagents": "tool-agent", "conversations": "tool-search",
    "secrets": "lock", "routines": "refresh", "calendar": "tool-todo", "notifications": "tool-read", "alarm": "tool-api",
    "desktop": "tool-api", "browser": "globe",
}
TOOL_NAMES = {"agent": "Sub-agent", "subagents": "Sub-agents", "skill_manage": "Skill"}


def tool_label(name):
    if name.startswith("mcp__"):
        server, _, tool = name[5:].partition("__")
        return f"{server} · {tool}".replace("_", " ")
    return TOOL_NAMES.get(name) or name[:1].upper() + name[1:].replace("_", " ")


# What Claude Code brings itself.
CLAUDE_TOOLS = {"Bash", "Read", "Write", "Edit", "NotebookEdit", "Glob", "Grep", "WebFetch", "WebSearch", "Task", "Agent"}


def parse_args(text):
    try:
        args = json.loads(text or "{}")
        return args if isinstance(args, dict) else {}
    except ValueError:
        return {}


def tool_summary(name, args):
    """One line that says what a call does."""
    def arg(key):
        value = args.get(key)
        return value if isinstance(value, str) else ""

    if name == "shell":
        text = arg("command")
    elif name in ("read", "write", "list"):
        text = arg("path")
    elif name == "agent":
        text = arg("description")
    elif name == "browser":
        what = arg("url") or arg("text") or arg("script") or arg("key") or arg("device") or (f"[{args['ref']}]" if args.get("ref") else "")
        text = " ".join(filter(None, (arg("action"), what)))
    elif name in ("subagents", "memory", "skill_manage", "skill"):
        what = arg("message") or arg("name") or arg("content") or arg("old_text") or arg("id")
        text = ": ".join(filter(None, (arg("action"), what)))
    elif name in ("conversations", "secrets", "routines", "calendar", "notifications", "alarm", "desktop"):
        what = next(filter(None, map(arg, ("name", "query", "title", "label", "target", "text", "command", "app", "from", "id"))), "")
        text = ": ".join(filter(None, (arg("action").replace("_", " "), what)))
    elif name in CLAUDE_TOOLS:
        text = next(filter(None, map(arg, ("command", "file_path", "notebook_path", "pattern", "url", "query", "description", "path"))), "")
    else:
        text = json.dumps(args, ensure_ascii=False) if args else ""
    return " ".join(text.split())[:300]


def icon(name, size=16, *css):
    image = Gtk.Image(icon_name=f"oc-{name}-symbolic", pixel_size=size, css_classes=list(css))
    return image


def icon_button(name, tooltip, action, *css, size=18):
    button = Gtk.Button(css_classes=["icon", *css], tooltip_text=tooltip, child=icon(name, size), valign=Gtk.Align.CENTER)
    button.connect("clicked", lambda *_: action())
    return button


class Expander(Gtk.Box):
    """A quiet one-line row that opens to show more. What it shows is built the first time."""

    def __init__(self, icon_name, build):
        super().__init__(orientation=VERTICAL)
        self._build = build
        self.line = Gtk.Box(spacing=8)
        self.line.append(icon(icon_name, 16, "tertiary"))
        self.header = Gtk.Button(child=self.line, css_classes=["row"])
        self.header.connect("clicked", lambda *_: self.toggle())
        self.revealer = Gtk.Revealer(transition_type=Gtk.RevealerTransitionType.SLIDE_DOWN, transition_duration=200)
        self.append(self.header)
        self.append(self.revealer)

    @property
    def open(self):
        return self.revealer.get_reveal_child()

    def toggle(self):
        self.set_open(not self.open)

    def set_open(self, on):
        if on and not self.revealer.get_child():
            self.revealer.set_child(self._build())
        self.revealer.set_reveal_child(on)
        (self.add_css_class if on else self.remove_css_class)("open")
        self.header.update_state([Gtk.AccessibleState.EXPANDED], [int(on)])


class UserItem(Gtk.Box):
    def __init__(self, item, chat):
        super().__init__(orientation=VERTICAL, spacing=6, halign=Gtk.Align.END, margin_top=12, margin_bottom=12)
        self.text = item.get("content") or ""
        files = item.get("attachments") or []
        if files:
            from .attachments import Strip
            strip = Strip(halign=Gtk.Align.END)
            strip.show_files(files)
            self.append(strip)
        row = Gtk.Box(spacing=4, halign=Gtk.Align.END)
        self.rewind = icon_button("rewind", "Edit and send again from here", lambda: chat.on_rewind(self), "small-icon", size=16)
        row.append(self.rewind)
        if self.text:
            label = text_label(["bubble"])
            label.set_text(self.text)
            label.set_max_width_chars(64)
            row.append(label)
        self.append(row)


class AssistantItem(Gtk.Box):
    def __init__(self, item, chat):
        super().__init__(orientation=VERTICAL, spacing=8, margin_top=8, margin_bottom=8)
        self._chat = chat
        self.item = item
        self._thought = None
        self._thought_text = None
        self._body = None
        self._actions = None
        self.refresh()

    def refresh(self):
        item = self.item
        reasoning = (item.get("reasoning") or "").strip()
        content = item.get("content") or ""
        thinking = self._chat.running and not item.get("thoughtMs") and not content and self._chat.is_last(self)
        if reasoning:
            if not self._thought:
                self._make_thought(thinking)
            if self._thought_text:
                self._thought_text.set_text(reasoning)
            if thinking:
                self._thought_label.set_text("Thinking")
                self._thought_label.add_css_class("busy")
            elif self._thought_label.has_css_class("busy") or not self._thought_label.get_text():
                self._thought_label.remove_css_class("busy")
                self._thought_label.set_text(self._thought_time())
                self._thought.set_open(False)
        if content:
            if not self._body:
                self._body = Message(self._chat.folder, self._chat.send_prompt)
                self.append(self._body)
            self._body.set_text(content)

    def _make_thought(self, thinking):
        def build():
            self._thought_text = text_label(["thought"])
            self._thought_text.set_text((self.item.get("reasoning") or "").strip())
            box = Gtk.Box(css_classes=["card"], margin_top=4)
            box.append(self._thought_text)
            return box

        self._thought = Expander("thinking", build)
        self._thought_label = Gtk.Label(css_classes=["tool-summary"])
        self._thought.line.append(self._thought_label)
        self._thought.line.append(icon("chevron", 16, "tertiary", "chevron"))
        self._thought.header.set_halign(Gtk.Align.START)
        self.prepend(self._thought)
        if thinking:
            self._thought.set_open(True)

    def _thought_time(self):
        ms = self.item.get("thoughtMs") or 0
        if not ms:
            return "Thought"
        s = max(1, round(ms / 1000))
        return f"Thought for {s}s" if s < 60 else f"Thought for {s // 60}m {s % 60}s"

    def finish(self):
        """The reply is complete."""
        self.refresh()
        if self._body:
            self._body.set_text(self.item["content"], whole=True)
            if not self._actions:
                self._actions = Gtk.Box(margin_start=-6)
                for make in self._chat.reply_buttons:
                    self._actions.append(make(self.item))
                copy = Gtk.Button(icon_name="oc-copy-symbolic", css_classes=["icon", "small-icon"], tooltip_text="Copy")
                copy.connect("clicked", lambda *_: copy_text(copy, self.item["content"]))
                self._actions.append(copy)
                self.append(self._actions)

    def recolor(self):
        if self._body:
            self._body.recolor()


class ToolItem(Expander):
    MAX_SHOWN = 6000

    def __init__(self, item, chat):
        self.item = item
        self._chat = chat
        name = item.get("name") or ""
        super().__init__(TOOL_ICONS.get(name, "tool-api" if name.startswith("mcp__") else "tool-generic"), self._make_body)
        self._name = Gtk.Label(css_classes=["tool-name"])
        self._summary = Gtk.Label(xalign=0, hexpand=True, ellipsize=Pango.EllipsizeMode.END, css_classes=["tool-summary"])
        if name == "shell":
            self._summary.add_css_class("mono")
        self._status = Gtk.Label(css_classes=["small"], visible=False)
        for widget in (self._name, self._summary, self._status, icon("chevron", 16, "tertiary", "chevron")):
            self.line.append(widget)
        self._output = None
        self._files, self._shown_files = None, []
        self._view = None
        self.refresh()

    def _state(self):
        if self.item.get("agentState") == "running":
            return "running"
        return self.item.get("status")

    def refresh(self):
        item = self.item
        name = item.get("name") or ""
        self._name.set_text(tool_label(name))
        self._summary.set_text(tool_summary(name, parse_args(item.get("args"))))
        state = self._state()
        (self._name.add_css_class if state == "running" else self._name.remove_css_class)("busy")
        text, css = {"error": ("failed", "error-text"), "denied": ("Denied", "secondary"),
                     "stopped": ("Stopped", "secondary")}.get(state, ("", ""))
        code = self._exit_code()
        if state == "done" and code not in (None, "0"):
            text, css = f"exit {code}", "secondary"
        self._status.set_visible(bool(text))
        self._status.set_text(text)
        self._status.set_css_classes(["small", css] if css else ["small"])
        self._show_files()
        show = None if self._view or state != "done" else self._chat.on_view(item)
        if show:  # A plugin has more to show than text.
            self._view = Gtk.Button(label=show[0], css_classes=["chip"], halign=Gtk.Align.START, margin_top=4, margin_bottom=6, margin_start=28)
            self._view.connect("clicked", lambda *_: show[1]())
            self.append(self._view)
        if self._output:
            self._fill()

    def _show_files(self):
        """Miniatures of what the tool read or showed the model, under its row."""
        from . import attachments
        paths = attachments.tool_files(self.item, self._chat.folder)
        if paths != self._shown_files:
            if self._files:
                self.remove(self._files)
            self._shown_files, self._files = paths, attachments.tool_row(paths) if paths else None
            if self._files:
                self.insert_child_after(self._files, self.header)

    def _exit_code(self):
        first = (self.item.get("result") or "").split("\n", 1)[0]
        return first[len("exit_code: "):] if first.startswith("exit_code: ") else None

    def _make_body(self):
        card = Gtk.Box(orientation=VERTICAL, css_classes=["card"], margin_top=2, margin_bottom=8, margin_start=4)
        self._input = text_label(["mono", "pad"])
        self._output = text_label(["mono", "pad", "secondary"])
        self._scroll = Gtk.ScrolledWindow(child=self._output, max_content_height=280, propagate_natural_height=True,
                                          hscrollbar_policy=Gtk.PolicyType.NEVER, css_classes=["result"])
        # The end of what a command prints is what matters while it runs.
        adjustment = self._scroll.get_vadjustment()
        adjustment.connect("changed", lambda a: self._state() == "running" and a.set_value(a.get_upper()))
        self._actions = Gtk.Box(spacing=8, margin_start=12, margin_end=12, margin_bottom=12, homogeneous=True)
        for text, action in (("Send it a message", self._chat.on_message_agent), ("Stop it", self._chat.on_stop_agent)):
            button = Gtk.Button(label=text, css_classes=["neutral"])
            button.connect("clicked", lambda _, action=action: action(self.item))
            self._actions.append(button)
        for widget in (self._input, self._actions, self._scroll):
            card.append(widget)
        self._fill()
        return card

    def _cut(self, text):
        return text if len(text) <= self.MAX_SHOWN else text[:self.MAX_SHOWN] + "\n…"

    def _fill(self):
        item = self.item
        name = item.get("name")
        args = parse_args(item.get("args"))
        if name == "shell":
            shown = "$ " + str(args.get("command", ""))
        elif name == "write":
            shown = f"{args.get('path', '')}\n\n{args.get('content', '')}"
        elif name in ("read", "list"):
            shown = str(args.get("path", ""))
        elif name == "agent":
            shown = str(args.get("prompt", ""))
        else:
            shown = json.dumps(args, indent=2, ensure_ascii=False) if args else ""
        self._input.set_text(self._cut(shown))
        self._input.set_visible(bool(shown))

        output = (item.get("output") or "").rstrip("\n")
        result = item.get("result") or ""
        if name == "shell" and self._exit_code() is not None:
            text = output or (f"exit code {self._exit_code()}" if self._exit_code() != "0" else "Done, nothing printed")
        else:
            text = result or output
        self._output.set_text(self._cut(text.rstrip("\n")))
        self._scroll.set_visible(bool(text))
        self._actions.set_visible(item.get("agentState") == "running")

    def finish(self):
        self.refresh()

    def recolor(self):
        pass


class NoteItem(Gtk.Box):
    """A compaction of the context, or an error."""

    def __init__(self, item, chat):
        super().__init__(orientation=VERTICAL, css_classes=["note"], margin_top=6, margin_bottom=6)
        self.item = item
        self._chat = chat
        self._label = text_label(["small"])
        self._summary = None
        self.append(self._label)
        if item["type"] == "error":
            again = Gtk.Button(label="Try again", css_classes=["chip"], halign=Gtk.Align.START, margin_top=8)
            again.connect("clicked", lambda *_: chat.on_try_again())
            self.append(again)
        if item["type"] == "compaction":
            click = Gtk.GestureClick()
            click.connect("released", lambda *_: self._toggle())
            self._label.set_selectable(False)
            self._label.add_controller(click)
        self.refresh()

    def _toggle(self):
        if not self.item.get("content"):
            return
        if not self._summary:
            self._summary = Gtk.Revealer(child=Markdown(self._chat.folder))
            self._summary.get_child().set_margin_top(10)
            self._summary.get_child().set_text(self.item["content"])
            self.append(self._summary)
        self._summary.set_reveal_child(not self._summary.get_reveal_child())

    def refresh(self):
        item = self.item
        error = item["type"] == "error" or item.get("status") == "error"
        text = item.get("content") if item["type"] == "error" else item.get("name") or ""
        if item["type"] == "compaction" and item.get("content"):
            text += "\nClick to show the summary"
        self._label.set_text(text or "")
        self._label.set_css_classes(["small", "error-text" if error else "secondary"])
        self._label.set_xalign(0 if item["type"] == "error" else 0.5)
        self._label.set_justify(Gtk.Justification.LEFT if item["type"] == "error" else Gtk.Justification.CENTER)
        (self._label.add_css_class if item.get("status") == "running" else self._label.remove_css_class)("busy")

    def finish(self):
        self.refresh()

    def recolor(self):
        if self._summary:
            self._summary.get_child().recolor()


def make(item, chat):
    return {"user": UserItem, "assistant": AssistantItem, "tool": ToolItem}.get(item["type"], NoteItem)(item, chat)
