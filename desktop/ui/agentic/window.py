"""The window: conversations on the left, the one being read on the right."""
import os
import re

from gi.repository import Adw, Gio, GLib, Gtk, Pango

from . import assistant, items, openui_settings  # noqa: F401 (adds itself to the settings)
from .browser import BrowserViews
from .chat import WIDTH, Chat
from .composer import Composer
from .items import VERTICAL
from .file_links import display
from .folders import FolderDialog
from .panel import SidePanel
from .settings import SettingsDialog
from .sidebar import Sidebar
from .views import PluginViews
from .voice import Voice
from .widgets import EFFORT_SHORT, ContextRing, Dots, ModelPicker, tokens


class Window(Adw.ApplicationWindow):
    def __init__(self, app, client):
        super().__init__(application=app, title="Agent", default_width=1080, default_height=760, css_classes=["agent"],
                         width_request=360, height_request=420)
        self._client = client
        self._settings = None
        self._dialog = None
        # The conversation shown, None while a new one has nothing in it yet.
        self.current = None
        self._opening = False
        self._mode = "ask"
        self._folder = None
        self._used = 0
        self._window_size = 0
        self._running = False
        self._status_source = 0

        self._sidebar = Sidebar(self.new, self.open, self._search, self._conversation_menu)
        self._files = None  # The file panel, once opened.
        self.panel = SidePanel()
        self._side = Adw.OverlaySplitView(sidebar=self.panel, content=self._make_main(), sidebar_position=Gtk.PackType.END,
                                          show_sidebar=False, min_sidebar_width=360, max_sidebar_width=900,
                                          sidebar_width_fraction=.5)
        self.panel.attach(self._side)
        self._split = Adw.OverlaySplitView(sidebar=self._sidebar, content=self._side, min_sidebar_width=260,
                                           max_sidebar_width=300, sidebar_width_fraction=.28)
        self._split.connect("notify::collapsed", lambda *_: self._update_toggle())
        self._split.connect("notify::show-sidebar", lambda *_: self._update_toggle())
        narrow = Adw.Breakpoint.new(Adw.BreakpointCondition.parse("max-width: 720sp"))
        narrow.add_setter(self._split, "collapsed", True)
        narrow.add_setter(self._folder_button, "visible", False)  # Also in the menu.
        narrow.add_setter(self._side, "collapsed", True)
        medium = Adw.Breakpoint.new(Adw.BreakpointCondition.parse("max-width: 1100sp"))
        medium.add_setter(self._side, "collapsed", True)
        self.add_breakpoint(medium)
        self.add_breakpoint(narrow)
        self._toasts = Adw.ToastOverlay(child=self._split)
        # Events by name, for parts that live in files of their own: they add a function here.
        self.event_handlers = {}
        self.browser = BrowserViews(self)
        self.open_in_browser = self.browser.open
        self.views = PluginViews(self)
        self.chat.on_view = self.views.of
        self.set_content(self._toasts)
        self._add_actions(app)
        self.voice = Voice(self)
        self.connect("notify::is-active", lambda *_: self._watch())
        Adw.StyleManager.get_default().connect_after("notify::dark", lambda *_: self._recolor())
        self._update_toggle()
        self.composer.view.grab_focus()

    # ---------------------------------------------------------------- layout

    def _make_main(self):
        header = Gtk.Box(spacing=2, margin_start=8, margin_end=8, height_request=60)
        self._toggle = items.icon_button("menu", "Conversations (F9)", self._toggle_sidebar, "strong", size=20)
        header.append(self._toggle)
        block = Gtk.Box(orientation=VERTICAL, valign=Gtk.Align.CENTER)
        self._title = Gtk.Label(xalign=0, ellipsize=Pango.EllipsizeMode.END, css_classes=["title-text"])
        self._subtitle = Gtk.Label(xalign=0, ellipsize=Pango.EllipsizeMode.END, css_classes=["subtitle"])
        block.append(self._title)
        block.append(self._subtitle)
        self._picker = ModelPicker(self._use_model, lambda p, done: self.call("provider.models", done, provider=p), self.show_settings)
        title = Gtk.MenuButton(child=block, popover=self._picker, css_classes=["title-button"], tooltip_text="Choose the model")
        title.get_first_child().set_css_classes(["row"])
        title.set_valign(Gtk.Align.CENTER)
        header.append(title)
        # What is left of the header moves the window.
        header.append(Gtk.Box(hexpand=True))
        self._folder_button = items.icon_button("folder", "Browse the working folder", self.show_files)
        # Buttons that come and go, such as the browser's.
        self.header_buttons = Gtk.Box(spacing=2)
        header.append(self.header_buttons)
        header.append(self._folder_button)
        self._lock_icon = items.icon("lock", 18)
        self._lock = Gtk.Button(child=self._lock_icon, css_classes=["icon"], valign=Gtk.Align.CENTER)
        self._lock.connect("clicked", lambda *_: self._toggle_mode())
        header.append(self._lock)
        self._menu = Gtk.MenuButton(child=items.icon("more", 18), css_classes=["icon"], valign=Gtk.Align.CENTER,
                                    halign=Gtk.Align.CENTER, tooltip_text="More")
        self._menu.set_create_popup_func(lambda button: button.set_menu_model(self._main_menu()))
        self._ring = ContextRing()
        ring = Gtk.Overlay(child=self._menu, width_request=44, valign=Gtk.Align.CENTER)
        self._ring.set_halign(Gtk.Align.CENTER)
        self._ring.set_valign(Gtk.Align.CENTER)
        ring.add_overlay(self._ring)
        header.append(ring)
        header.append(Gtk.WindowControls(side=Gtk.PackType.END, margin_start=6))

        self.chat = Chat(self.try_again, self._rewind, self._message_agent, self._stop_agent)
        self.chat.on_prompt = self._send_prompt
        self._empty = self._make_empty()
        self._stack = Gtk.Stack(transition_type=Gtk.StackTransitionType.CROSSFADE, transition_duration=150, vexpand=True)
        self._stack.add_named(self._empty, "empty")
        self._stack.add_named(self.chat, "chat")

        self._dots = Dots()
        self._status = Gtk.Label(xalign=0, hexpand=True, ellipsize=Pango.EllipsizeMode.END, css_classes=["tool-summary"])
        self._speed = Gtk.Label(css_classes=["speed"])
        status = Gtk.Box(spacing=10, css_classes=["status"])
        for widget in (self._dots, self._status, self._speed):
            status.append(widget)
        body = self.body = Gtk.Overlay(child=self._stack, vexpand=True)
        body.add_overlay(Adw.Clamp(child=status, maximum_size=WIDTH, tightening_threshold=WIDTH, valign=Gtk.Align.END,
                                   margin_start=16, margin_end=16, can_target=False))

        self.composer = Composer(self._send, self._stop, self._answer)
        self.composer.question_forms.update(assistant.FORMS)
        main = Gtk.Box(orientation=VERTICAL)
        main.append(Gtk.WindowHandle(child=header))
        main.append(body)
        main.append(Adw.Clamp(child=self.composer, maximum_size=WIDTH, tightening_threshold=WIDTH, margin_start=16,
                              margin_end=16, margin_bottom=14))
        return main

    def _make_empty(self):
        box = Gtk.Box(orientation=VERTICAL, valign=Gtk.Align.CENTER, halign=Gtk.Align.CENTER, margin_start=40, margin_end=40,
                      margin_bottom=56)
        badge = Gtk.Box(css_classes=["badge"], halign=Gtk.Align.CENTER)
        mark = items.icon("agent", 38)
        mark.set_hexpand(True)
        badge.append(mark)
        box.append(badge)
        box.append(Gtk.Label(label="Start a conversation", css_classes=["hello"], margin_top=18))
        self._hint = Gtk.Label(wrap=True, justify=Gtk.Justification.CENTER, css_classes=["tool-summary"], margin_top=6)
        box.append(self._hint)
        line = Gtk.Box(spacing=6)
        line.append(items.icon("folder", 14))
        self._chip = Gtk.Label(ellipsize=Pango.EllipsizeMode.MIDDLE, max_width_chars=40)
        line.append(self._chip)
        chip = Gtk.Button(child=line, css_classes=["chip"], halign=Gtk.Align.CENTER, margin_top=18,
                          tooltip_text="The folder the agent works in. Click to choose another")
        chip.connect("clicked", lambda *_: self._choose_folder())
        box.append(chip)
        self._setup = Gtk.Button(label="Set up a model", css_classes=["primary"], halign=Gtk.Align.CENTER, margin_top=12)
        self._setup.connect("clicked", lambda *_: self.show_settings())
        box.append(self._setup)
        return box

    def _add_actions(self, app):
        for name, action, keys in (
                ("new", self.new, ["<Ctrl>n"]), ("settings", self.show_settings, ["<Ctrl>comma"]),
                ("search", self._focus_search, ["<Ctrl>f", "<Ctrl>k"]), ("sidebar", self._toggle_sidebar, ["F9"]),
                ("stop", self._stop, ["Escape"]), ("folder", self._choose_folder, []), ("open-folder", self.show_files, ["<Ctrl>e"]),
                ("compact", self._compact, []),
                ("close", self.close, ["<Ctrl>w"])):
            entry = Gio.SimpleAction.new(name, None)
            entry.connect("activate", lambda *_, f=action: f())
            self.add_action(entry)
            app.set_accels_for_action("win." + name, keys)
        for name, action in (("rename", self._rename), ("clear", self._clear), ("delete", self._delete)):
            entry = Gio.SimpleAction.new(name, GLib.VariantType("s"))
            entry.connect("activate", lambda _, value, f=action: f(value.get_string()))
            self.add_action(entry)

    def _conversation_menu(self, conversation):
        menu = Gio.Menu()
        for text, name in (("Rename…", "rename"), ("Clear…", "clear"), ("Delete…", "delete")):
            entry = Gio.MenuItem.new(text, None)
            entry.set_action_and_target_value("win." + name, GLib.Variant("s", conversation))
            menu.append_item(entry)
        return menu

    def _main_menu(self):
        menu = Gio.Menu()
        size = self._window_size
        usage = f"{round(self._used * 100 / size)}% · {tokens(self._used)} / {tokens(size)}" if size else f"{tokens(self._used)} tokens"
        section = Gio.Menu()
        section.append("Compact context", "win.compact")
        section.append("Browse files", "win.open-folder")
        section.append("Change folder…", "win.folder")
        self.voice.add_to_menu(section)
        menu.append_section(f"Context {usage}", section)
        self.lookup_action("compact").set_enabled(bool(self.current and self._used and not self._running))
        self.lookup_action("folder").set_enabled(not self._running)
        if self.current:
            menu.append_section(None, self._conversation_menu(self.current))
        last = Gio.Menu()
        last.append("New conversation", "win.new")
        last.append("Settings", "win.settings")
        menu.append_section(None, last)
        return menu

    # ---------------------------------------------------------------- talking to the daemon

    def call(self, method, done=None, **params):
        self._client.call(method, done or self._failed, **params)

    def _failed(self, _, error):
        if error:
            self.toast(error)

    def toast(self, text):
        toast = Adw.Toast(title=GLib.markup_escape_text(text), timeout=4)
        (self._dialog or self._toasts).add_toast(toast)

    def connected(self, hello):
        first = self._settings is None
        self._sidebar.set_all(hello["conversations"])
        self._set_settings(hello["settings"])
        if first:
            if not self.current:
                self.new()
            self.call("model.detect", lambda *_: None)
        elif self.current:
            self.open(self.current)  # The daemon was started again.
        self.browser.connected(hello["settings"])
        self.views.connected()
        self._watch()

    def _watch(self):
        if self._settings:
            self.call("watch", conversation=self.current if self.is_active() else None)

    def on_event(self, e):
        kind = e["event"]
        for handler in self.event_handlers.get(kind, ()):
            handler(e)
        if kind == "settings":
            self._set_settings(e["settings"])
        elif kind == "conversation":
            self._sidebar.update(e["header"])
            if e["header"]["id"] == self.current:
                self._mode = e["header"]["mode"]
                self._folder = e["header"]["workDir"]
                self._set_running(e["header"]["running"])
                self._update_header()
        elif kind == "conversation.deleted":
            self._sidebar.remove(e["conversation"])
            if e["conversation"] == self.current:
                self.new()
        elif e.get("conversation") == self.current and self._opening:
            pass  # From before what conversation.open is about to return, which has it already.
        elif e.get("conversation") != self.current:
            if kind == "finished" and not e["stopped"] and self.is_active():
                header = self._sidebar.header(e["conversation"])
                if header:
                    self.toast(f"“{header['title']}” " + ("stopped with an error" if e["error"] else "has finished"))
        elif kind == "item.append":
            self.chat.append_text(e["index"], e["field"], e["text"])
        elif kind == "item.add":
            self.chat.add(e["index"], e["item"])
            self._stack.set_visible_child_name("chat")
        elif kind == "item.set":
            self.chat.set(e["index"], e["item"])
        elif kind == "item.truncate":
            self.chat.truncate(e["from"])
            if not self.chat.items:
                self._stack.set_visible_child_name("empty")
        elif kind == "status":
            self._show_status(e["status"])
        elif kind == "question":
            self.composer.ask(e.get("question"))
        elif kind == "usage":
            self._set_usage(e["used"], e["window"])
        elif kind == "speed":
            self._speed.set_text(f"{e['tokensPerSecond']:.1f} tok/s")
        elif kind == "finished":
            self.composer.ask(None)
            if e.get("unread"):
                # Sent too late for the run: back into the box instead of lost.
                self.composer.set("\n\n".join(filter(None, (e["unread"], self.composer.text))), self.composer.files)

    # ---------------------------------------------------------------- conversations

    def _default_folder(self):
        return self._settings.get("lastWorkDir") or os.path.join(self._settings["home"], "Agent")

    def new(self):
        self.voice.quiet()
        self.current = None
        self._opening = False
        self._mode = "free" if self._settings["defaultFree"] else "ask"
        self._folder = self._default_folder()
        self.chat.clear()
        self._stack.set_visible_child_name("empty")
        self._shown_changed()
        self._set_usage(0, self._settings["window"])

    def open(self, conversation):
        """Shows a conversation; one that is at work goes on, shown or not."""
        self.voice.quiet()
        self.current = conversation
        self._opening = opening = object()  # Not a flag: a later one must not end with this one.

        def opened(c, error):
            if self._opening is not opening:
                return  # Another one was chosen meanwhile.
            self._opening = False
            if error:
                self.toast(error)
                self.new()
                return
            self._mode, self._folder = c["mode"], c["workDir"]
            self._running = c["running"]
            self.chat.show(c["items"], self._folder, c["running"])
            self._stack.set_visible_child_name("chat" if c["items"] or c["running"] else "empty")
            self._shown_changed()
            self._set_running(c["running"])
            self._set_usage(c["used"], self._settings["window"])
            run = c.get("run")
            if run:
                self._show_status(run["status"])
                self.composer.ask(run.get("question"))
        self.call("conversation.open", opened, conversation=conversation)

    def _shown_changed(self):
        self._speed.set_text("")
        self.composer.ask(None)
        self._set_running(False)
        self._sidebar.select(self.current)
        self._update_header()
        self._watch()
        if self.panel.current == "files" and self._folder != self._files.root:
            self._files.show(self._folder)
        if self._split.get_collapsed():
            self._split.set_show_sidebar(False)
        self.composer.view.grab_focus()

    def _search(self, query, done):
        self.call("search", lambda found, error: done(found or []), query=query)

    def _rename(self, conversation):
        entry = Gtk.Entry(text=self._sidebar.header(conversation)["title"], activates_default=True)
        self._confirm("Rename conversation", None, "Rename", lambda: self.call(
            "conversation.update", conversation=conversation, title=entry.get_text()), extra=entry)

    def _clear(self, conversation):
        self._confirm("Clear conversation?", "Its messages are deleted for good. Files in its folder stay.", "Clear",
                      lambda: self.call("conversation.clear", conversation=conversation), destructive=True)

    def _delete(self, conversation):
        title = self._sidebar.header(conversation)["title"]
        self._confirm("Delete conversation?", f"“{title}” is deleted for good. Files in its folder stay.", "Delete",
                      lambda: self.call("conversation.delete", conversation=conversation), destructive=True)

    def _confirm(self, title, text, action, done, extra=None, destructive=False):
        dialog = Adw.AlertDialog(heading=title, body=text or "", extra_child=extra, default_response="ok", close_response="cancel")
        dialog.add_response("cancel", "Cancel")
        dialog.add_response("ok", action)
        dialog.set_response_appearance("ok", Adw.ResponseAppearance.DESTRUCTIVE if destructive else Adw.ResponseAppearance.SUGGESTED)
        dialog.connect("response", lambda _, response: response == "ok" and done())
        dialog.present(self)
        if extra:
            extra.grab_focus()

    # ---------------------------------------------------------------- runs

    def _send(self, text, files):
        if text == "/compact" and not files:
            self._compact()
            return
        self.voice.sending()
        if self._running:
            self._show_status("Sent: the agent reads it before its next step")

        def send(conversation):
            self.call("run.send", lambda _, error: error and self._not_sent(text, files, error),
                       conversation=conversation, text=text, attachments=files)

        if self.current:
            send(self.current)
            return

        def created(header, error):
            if error:
                self._not_sent(text, files, error)
                return
            self.current = header["id"]
            self._sidebar.select(self.current)
            self._watch()
            self.chat.show([], self._folder, True)
            send(self.current)
        self.call("conversation.create", created, workDir=self._folder, mode=self._mode)

    def with_conversation(self, then):
        """Calls `then` with the one on view, which a new one becomes only now."""
        if self.current:
            then(self.current)
            return

        def created(header, error):
            if error:
                self.toast(error)
                return
            self.current = header["id"]
            self._sidebar.select(self.current)
            self._watch()
            then(self.current)
        self.call("conversation.create", created, workDir=self._folder, mode=self._mode)

    @property
    def has_room(self):
        """Whether the side panel goes beside the chat, not over it."""
        return not self._side.get_collapsed()

    def say(self, text):
        """From a panel beside the chat. Read before the agent's next step when it is at work."""
        self.chat.follow()
        self._send(text, [])

    def _send_prompt(self, text):
        """From a button or a form in an answer."""
        if self._running:
            self.toast("The agent is still working")
        else:
            self.chat.follow()
            self._send(text, [])

    def _not_sent(self, text, files, error):
        self.composer.set(text, files)
        self.toast(error)

    def _stop(self):
        self.voice.quiet()
        if self.current and self._running:
            self.call("run.stop", conversation=self.current)

    def _answer(self, request, decision, value=None):
        self.call("run.answer", conversation=self.current, request=request, decision=decision, value=value)

    def _compact(self):
        if self.current and not self._running:
            self.call("run.compact", conversation=self.current)

    def _rewind(self, index):
        if self._running:
            self.toast("Stop the agent before rolling back")
            return
        after = len(self.chat.items) - index - 1

        def rewind():
            def done(item, error):
                if error:
                    self.toast(error)
                    return
                self.composer.set(item.get("content") or "", [f for f in item.get("attachments") or [] if os.path.exists(f)])
                self.composer.view.grab_focus()
            self.call("conversation.rollback", done, conversation=self.current, index=index)
        if after:
            self._confirm("Roll back to this message?", "It goes back into the box to edit, and everything after it is removed "
                          "from the conversation. Files the agent changed stay as they are.", "Roll back", rewind)
        else:
            rewind()

    def _message_agent(self, item):
        entry = Gtk.Entry(placeholder_text="New instructions or a correction", activates_default=True)
        self._confirm("Message to the sub-agent", None, "Send", lambda: entry.get_text().strip() and self.call(
            "subagent.send", conversation=self.current, agent=item["agentId"], text=entry.get_text()), extra=entry)

    def _stop_agent(self, item):
        self.call("subagent.stop", conversation=self.current, agent=item["agentId"])

    # ---------------------------------------------------------------- header and status

    def _set_settings(self, settings):
        self._settings = settings
        self.composer.image_folder = settings["attachments"]
        active = next(p for p in settings["providers"] if p["id"] == settings["active"])
        self.composer.set_vision(active["model"], settings["canSee"],
                                 settings["vision"] == "on" or settings.get("detectedVision") is not None)
        self._picker.set_settings(settings)
        if self._dialog:
            self._dialog.set_settings(settings)
        self._set_usage(self._used, settings["window"])
        self._update_header()

    def _use_model(self, provider, **changes):
        def used(_, error):
            if error:
                self.toast(error)
            else:
                self.call("model.detect", lambda *_: None)
        self.call("provider.use", used, provider=provider, **changes)

    def _update_header(self):
        s = self._settings
        if not s:
            return
        header = self._sidebar.header(self.current) if self.current else None
        title = header["title"] if header else ""
        self._title.set_text(title or "New conversation")
        self.set_title(title or "Agent")
        provider = next(p for p in s["providers"] if p["id"] == s["active"])
        parts = [provider["name"]] if len(s["providers"]) > 1 or not provider["model"] else []
        parts.append(provider["model"] or "choose a model")
        if s["window"]:
            parts.append(tokens(s["window"]))
        if provider["effort"] in EFFORT_SHORT:
            parts.append(EFFORT_SHORT[provider["effort"]])
        self._subtitle.set_text(" · ".join(parts) + "  ▾")
        self._setup.set_visible(not provider["model"] and not provider["models"])
        self._hint.set_text("Ask the agent to run commands or work with your files.")

        free = self._mode == "free"
        self._lock_icon.set_from_icon_name(f"oc-{'unlock' if free else 'lock'}-symbolic")
        self._lock.set_css_classes(["icon", "free"] if free else ["icon"])
        self._lock.set_tooltip_text("Tools run without asking. Click to be asked first" if free
                                    else "You are asked before each tool. Click to let them run")
        if self._folder:
            shown = self._folder
            home = s["home"]
            if shown == home or shown.startswith(home + "/"):
                shown = "~" + shown[len(home):]
            self._chip.set_text(shown)
            self._folder_button.set_tooltip_text(f"Browse {shown}")
            self.chat.folder = self._folder

    def _set_running(self, running):
        if running != self._running:
            self._running = running
            if not running:
                self._show_status("")
        self.chat.set_running(running)
        self.composer.set_running(running)
        self._dots.set_on(running)
        if running and not self._status.get_text():
            self._status.set_text("Working")
        elif not running:
            self._status.set_text("")

    def _show_status(self, text):
        if self._status_source:
            GLib.source_remove(self._status_source)
            self._status_source = 0
        self._status.set_text(text)
        wait = re.search(r"retrying in (\d+)s", text)
        if wait and int(wait[1]) > 1:
            def tick():
                self._status_source = 0
                self._show_status(text.replace(wait[0], f"retrying in {int(wait[1]) - 1}s"))
            self._status_source = GLib.timeout_add_seconds(1, tick)

    def try_again(self):
        """Sends the last message again after an error."""
        items_ = self.chat.items
        index = next((i for i in reversed(range(len(items_))) if items_[i]["type"] == "user"), None)
        if index is None or self._running:
            return

        def ready(item, error):
            if error:
                self.toast(error)
            else:
                self._send(item.get("content") or "", item.get("attachments") or [])
        self.call("conversation.rollback", ready, conversation=self.current, index=index)

    def _set_usage(self, used, size):
        self._used, self._window_size = used, size
        self._ring.set_fraction(used / size if size else 0)

    def _toggle_mode(self):
        free = self._mode != "free"
        self._mode = "free" if free else "ask"
        if self.current:
            self.call("conversation.update", conversation=self.current, mode=self._mode)
        self._update_header()
        if free and not self._settings["sandbox"]:
            self.toast("Tools now run without asking, and “Protect my files” is off")

    def show_files(self):
        """The folder button: opens the file panel, or closes it."""
        if self.panel.current == "files":
            self.panel.close()
        elif os.path.isdir(self._folder):
            self._files_panel().show(self._folder)
        else:
            self._choose_folder()

    def open_file(self, path, line=0):
        """Shows a file (or folder) from the chat in the file panel."""
        if os.path.exists(path):
            self._files_panel().show(self._folder, path, line)
        else:
            self.toast(f"Not found: {display(path)}")

    def _files_panel(self):
        if not self._files:
            from .files import Files
            self._files = Files(self)
        return self._files

    def _choose_folder(self):
        def chosen(folder):
            self._folder = folder
            if self.current:
                self.call("conversation.update", conversation=self.current, workDir=folder)
            self._update_header()
            if self.panel.current == "files":
                self._files_panel().show(folder)
        FolderDialog(self._folder, self._sidebar.recent_folders(), chosen).present(self)

    # ---------------------------------------------------------------- the rest

    def show_settings(self):
        if self._dialog or not self._settings:
            return
        self._dialog = SettingsDialog(self.call, self._settings, self.toast, self.event_handlers)
        self._dialog.connect("closed", lambda *_: setattr(self, "_dialog", None))
        self._dialog.present(self)

    def _toggle_sidebar(self):
        self._split.set_show_sidebar(not self._split.get_show_sidebar())

    def _update_toggle(self):
        self._toggle.set_visible(self._split.get_collapsed() or not self._split.get_show_sidebar())

    def _focus_search(self):
        self._split.set_show_sidebar(True)
        self._sidebar.search.grab_focus()

    def _recolor(self):
        self.chat.recolor()
        self._ring.queue_draw()
