"""Pages of plugins as a part of the window: a panel beside the chat, in the app's colors, without anything of a browser.

A plugin asks for it with "view" in its plugin.json. Its program prints an address on this computer and serves it until its
input ends, which is when the panel closes. The page may send {"say": text} to the agent and {"title": text, "status": text} for the panel's title bar."""
import json
import os
from urllib.parse import urlencode

from gi.repository import Adw, Gio, GLib, Gtk

from . import theme, web
from .items import icon_button, parse_args

COLORS = {"bg": "bg", "panel": "bg", "ink": "text", "soft": "text2", "line": "border", "accent": "accent", "on-accent": "on-accent",
          "bad": "error", "good": "success"}


class PluginViews:
    def __init__(self, window):
        self._window = window
        self._views = []
        self._view = None      # The plugin on view
        self._item = None      # What of it: the path after its address
        self._address = None   # Of its program, once that runs
        self._process = None
        self._title = self._status = ""
        self._closed_by_user = set()
        self._place = Gtk.Box(vexpand=True)
        self.web = None
        self._back = icon_button("back", "All", lambda: self._go(""), "strong", size=20)
        self.button = icon_button("cube", "3D designs", self.toggle)
        self.button.set_visible(False)
        window.header_buttons.append(self.button)
        window.event_handlers.setdefault("plugins", []).append(lambda e: self.connected())
        window.event_handlers.setdefault("item.set", []).append(self._changed)
        Adw.StyleManager.get_default().connect_after("notify::dark", lambda *_: self._dress())

    def connected(self):
        def got(views, error):
            self._views = views or []
            self.button.set_visible(bool(self._views))
            if self._views:
                self.button.set_tooltip_text(self._views[0]["title"])
        self._window.call("plugin.views", got)

    # ---------------------------------------------------------------- what to show

    def _path(self, item):
        """(plugin, path, tool) for a tool call that is about something a plugin can show."""
        name = item.get("name") or ""
        for view in self._views:
            if name.startswith(f"mcp__{view['id']}__") and view["path"]:
                try:
                    values = {k: v for k, v in parse_args(item.get("args")).items() if isinstance(v, str) and v and v.replace("-", "").replace("_", "").isalnum()}
                    return view, view["path"].format_map(values), name.rsplit("__", 1)[1]
                except (KeyError, ValueError, IndexError, AttributeError):
                    return None
        return None

    def of(self, item):
        """A button's text and action for a tool call in the chat, or None."""
        found = self._path(item)
        if found and found[2] in found[0]["open"]:
            return "Open in 3D" if found[0]["id"] == "design3d" else f"Open {found[0]['title']}", lambda: self.show(*found[:2])
        return None

    def _changed(self, e):
        """The agent worked on something: it comes up by itself where there is room beside the chat."""
        if e.get("conversation") != self._window.current or e["item"].get("type") != "tool" or e["item"].get("status") != "done":
            return
        found = self._path(e["item"])
        if not found:
            return
        view, path, tool = found
        asked, panel = tool in view["open"], self._window.panel.current
        if panel == "view" and (view, path) == (self._view, self._item):
            return
        if asked or panel in (None, "view") and self._window.has_room and path not in self._closed_by_user:
            self.show(view, path)

    def toggle(self):
        if self._window.panel.current == "view":
            self._window.panel.close()
        elif self._views:
            last = next(filter(None, map(self._path, reversed([i for i in self._window.chat.items if i["type"] == "tool"]))), None)
            self.show(*(last[:2] if last else (self._views[0], "")))

    # ---------------------------------------------------------------- showing

    def show(self, view, path):
        self._closed_by_user.discard(path)
        if self._window.panel.current != "view" or view is not self._view:
            try:
                web.webkit()
            except (ValueError, ImportError):
                self._window.toast("This needs WebKitGTK: sudo apt install gir1.2-webkit-6.0")
                return
            if self._window.panel.current == "view":
                self._window.panel.close()
            self._view = view
            self._window.panel.open("view", view["title"], self._place, on_close=self._closed, lead=(self._back,))
            self.button.add_css_class("on")
            self.web = web.take(self, self._decide, lambda _: None, self._said, self._save, gpu=True, background=theme.colors()["bg"])
            if self.web.get_parent() is not self._place:
                if self.web.get_parent():
                    self.web.unparent()
                self._place.append(self.web)
            self.web.set_hexpand(True)
            self._start()
        self._go(path)

    def _start(self):
        launcher = Gio.SubprocessLauncher.new(Gio.SubprocessFlags.STDIN_PIPE | Gio.SubprocessFlags.STDOUT_PIPE | Gio.SubprocessFlags.STDERR_SILENCE)
        for name, value in self._view["env"].items():
            launcher.setenv(name, value, True)
        launcher.set_cwd(os.path.expanduser("~"))
        self._address = None
        try:
            process = self._process = launcher.spawnv(["/usr/bin/env", *self._view["command"]])
        except GLib.Error as e:
            self._window.toast(e.message)
            return

        def ready(stream, result):
            line = stream.read_line_finish_utf8(result)[0]
            if process is not self._process:
                return
            if line and line.startswith("http://127.0.0.1:"):
                self._address = line.strip()
                self._go(self._item)
            else:
                self._window.toast(f"{self._view['title']} could not start")
        reader = Gio.DataInputStream.new(process.get_stdout_pipe())
        reader.read_line_async(GLib.PRIORITY_DEFAULT, None, ready)

    def _look(self):
        """The app's colors, after the address, where they are not sent anywhere."""
        palette = theme.colors()
        return urlencode({"app": "dark" if palette is theme.DARK else "light", **{k: palette[v].lstrip("#") for k, v in COLORS.items()}})

    def _go(self, path):
        self._item, self._title, self._status = path, "", ""
        self._back.set_visible(bool(path))
        self._name()
        if self._address:
            self.web.load_uri(f"{self._address}{path}#{self._look()}")

    def _dress(self):
        if self._window.panel.current == "view" and self._address:
            self.web.evaluate_javascript(f"location.hash={json.dumps(self._look())}", -1, None, None, None, None)

    def _name(self):
        if self._window.panel.current == "view":
            self._window.panel.set_title(self._item and self._title or self._view["title"], self._status)

    def _closed(self):
        """By its button, or because something else takes the panel."""
        if self._item:
            self._closed_by_user.add(self._item)
        self.button.remove_css_class("on")
        self._place.remove(self.web)
        web.end(self)
        process, self._process, self._address = self._process, None, None
        if process:
            process.get_stdin_pipe().close(None)

    def taken(self):
        pass  # The panel closed first.

    # ---------------------------------------------------------------- the page

    def _decide(self, decision, kind):
        from gi.repository import WebKit
        if kind == WebKit.PolicyDecisionType.RESPONSE:
            if decision.is_mime_type_supported():
                return False
            decision.download()
            return True
        uri = decision.get_navigation_action().get_request().get_uri()
        if self._address and uri.startswith(self._address) and kind == WebKit.PolicyDecisionType.NAVIGATION_ACTION:
            path = uri[len(self._address):].split("#")[0]
            if path != self._item and "/api/" not in path:  # A link in the page.
                self._item, self._title, self._status = path, "", ""
                self._back.set_visible(bool(path))
            return False
        decision.ignore()
        return True

    def _said(self, text):
        try:
            message = json.loads(text)
        except ValueError:
            return
        for name in ("title", "status"):
            if isinstance(message.get(name), str):
                setattr(self, "_" + name, message[name][:120])
        self._name()
        if isinstance(message.get("say"), str) and message["say"].strip():
            self._window.say(message["say"][:4000])

    def _save(self, download):
        folder = GLib.get_user_special_dir(GLib.UserDirectory.DIRECTORY_DOWNLOAD) or os.path.expanduser("~")

        def place(_, suggested):
            name, ending = os.path.splitext(os.path.basename(suggested) or "file")
            path, n = os.path.join(folder, name + ending), 1
            while os.path.exists(path):
                n += 1
                path = os.path.join(folder, f"{name} {n}{ending}")
            os.makedirs(folder, exist_ok=True)
            download.set_destination(path)
            return True
        download.connect("decide-destination", place)
        download.connect("finished", lambda *_: download.get_destination() and self._window.toast(f"Saved to {download.get_destination().replace(os.path.expanduser('~'), '~', 1)}"))
        download.connect("failed", lambda _, error: self._window.toast(error.message))
