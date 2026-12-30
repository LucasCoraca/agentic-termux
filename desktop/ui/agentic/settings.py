"""Settings, in the grouped cards the phone has."""
from gi.repository import Adw, Gio, GLib, Gtk

from . import assistant, extensions, voice
from .theme import DATA
from .widgets import tokens

VISION = ("auto", "on", "off")

CLAUDE_CODE = ("Experimental. Messages are answered by Claude Code, signed in with your own Claude account. Your first message "
               "installs it if it is missing, and opens its sign-in in a terminal. It has its own tools for files and commands, and "
               "the app's as well. It asks before running a tool, as set with the lock. Whether your Claude plan permits this use "
               "is between you and Anthropic's terms.")


def is_claude(url):
    return url.startswith("claude-code://")


class SettingsDialog(Adw.PreferencesDialog):
    # Parts from other files: function(dialog, page) that adds its groups and returns a function to
    # call with the settings whenever they change. Rows come from `dialog.switch` and `dialog.link`,
    # pages from `dialog.subpage`, requests go through `dialog.call`.
    parts = [assistant.part, voice.part, extensions.part]

    def __init__(self, call, settings, on_error, event_handlers):
        super().__init__(title="Settings", content_width=560, content_height=680)
        self.call = call
        self.on_error = on_error
        self.event_handlers = event_handlers  # As in the window.
        self.settings = settings
        self._filling = False
        page = Adw.PreferencesPage()
        self.add(page)

        self._providers = Adw.PreferencesGroup(title="API providers")
        self._provider_rows = []
        page.add(self._providers)

        model = Adw.PreferencesGroup(title="Model")
        self._window = Adw.SpinRow.new_with_range(0, 4_000_000, 1024)
        self._window.set_title("Context window")
        self._window.connect("notify::value", lambda row, _: self._set(contextWindow=int(row.get_value())))
        model.add(self._window)
        self._vision = Adw.ComboRow(title="Image input (vision)", model=Gtk.StringList.new(["Auto", "Always send images", "Never send images"]))
        self._vision.connect("notify::selected", lambda row, _: self._set(vision=VISION[row.get_selected()]))
        model.add(self._vision)
        self._again = self.link("Detect again", "Ask the server again about the context window and image input", self._detect_again)
        model.add(self._again)
        self._test = self.link("Test connection", "", self._test_connection)
        model.add(self._test)
        self._compact = self.switch(model, "Auto-compact", "Summarize older messages when the context is 95% full", "autoCompact")
        page.add(model)

        safety = Adw.PreferencesGroup(title="Protection")
        self._sandbox = self.switch(safety, "Protect my files", "", "sandbox")
        self._free = self.switch(safety, "Run tools without asking", "Default for new conversations", "defaultFree")
        page.add(safety)

        assistant = Adw.PreferencesGroup(title="Assistant")
        self._memory = self.switch(assistant, "Remember between conversations",
                                    "The agent keeps short notes about you and this computer", "memory")
        assistant.add(self.link("Memory", "See and correct what it remembers", self._open_memory))
        assistant.add(self.link("System prompt", "What the agent is told before every conversation", self._open_prompt))
        page.add(assistant)
        self._updates = [part(self, page) for part in self.parts]
        about = Adw.PreferencesGroup()
        about.add(self.link("Licenses", "", self._open_licenses))
        page.add(about)
        self.set_settings(settings)

    def get_visible_page_is(self, page):
        """Whether this is the page on top."""
        return page.get_mapped()

    def _detect_again(self):
        def done(_, error):
            self._again.set_sensitive(True)
            self._again.set_subtitle(GLib.markup_escape_text(error) if error else "Asked just now")
        self._again.set_sensitive(False)
        self._again.set_subtitle("Asking…")
        self.call("model.detect", done, again=True)

    def _test_connection(self):
        active = next(p for p in self.settings["providers"] if p["id"] == self.settings["active"])
        self._test.set_subtitle("Testing…")

        def models(found, error):
            if error or not found:
                self._test.set_subtitle("No answer: check the address and the key" if not error else GLib.markup_escape_text(error))
                return

            def detected(*_):
                text = f"Connected · {len(found)} model" + ("s" if len(found) != 1 else "")
                if active["model"] and active["model"] not in found:
                    text += " · the current model is not listed"
                if self.settings["window"]:
                    text += f" · context {self.settings['window']:,}"
                self._test.set_subtitle(GLib.markup_escape_text(text))
            self.call("model.detect", detected, again=True)
        self.call("provider.models", models, provider=active["id"])

    def _open_licenses(self):
        page, view = self.subpage("Licenses")
        text = "\n\n".join(f.read_text() for f in sorted((DATA / "licenses").glob("*.txt")))
        label = Gtk.Label(label=text, xalign=0, wrap=True, selectable=True, css_classes=["small"], margin_start=16, margin_end=16,
                          margin_top=8, margin_bottom=16)
        view.set_content(Gtk.ScrolledWindow(child=label))
        self.push_subpage(page)

    # ---------------------------------------------------------------- rows

    def switch(self, group, title, subtitle, key):
        row = Adw.SwitchRow(title=title, subtitle=subtitle)
        row.connect("notify::active", lambda r, _: self._set(**{key: r.get_active()}))
        group.add(row)
        return row

    @staticmethod
    def link(title, subtitle, action):
        row = Adw.ActionRow(title=GLib.markup_escape_text(title), subtitle=GLib.markup_escape_text(subtitle), activatable=True)
        row.add_suffix(Gtk.Image(icon_name="go-next-symbolic", css_classes=["dim-label"]))
        row.connect("activated", lambda *_: action())
        return row

    def _set(self, **values):
        if not self._filling:
            self.call("settings.set", self._failed, **values)

    def _failed(self, _, error):
        if error:
            self.on_error(error)

    def set_settings(self, s):
        self.settings = s
        self._filling = True
        for row in self._provider_rows:
            self._providers.remove(row)
        self._provider_rows = []
        for p in s["providers"]:
            active = p["id"] == s["active"]
            details = ("Your own Claude account" if is_claude(p["baseUrl"]) else p["baseUrl"] + "\n" + ("API key saved" if p["hasKey"] else "no API key")) + (" · in use" if active else "")
            row = self.link(p["name"], details, lambda p=p: self._open_provider(p))
            row.add_prefix(Gtk.Image(icon_name="object-select-symbolic", opacity=1 if active else 0))
            self._provider_rows.append(row)
        self._provider_rows.append(self.link("Add provider", "Claude Code, OpenRouter, OpenAI, Groq, a local server…", lambda: self._open_provider(None)))
        for row in self._provider_rows:
            self._providers.add(row)
        detected = s["detectedWindow"]
        self._window.set_subtitle("Tokens. 0 asks the server" + (f", which says {tokens(detected)}" if detected else ""))
        if int(self._window.get_value()) != s["contextWindow"]:
            self._window.set_value(s["contextWindow"])
        self._compact.set_active(s["autoCompact"])
        self._vision.set_selected(VISION.index(s["vision"]))
        can_see = s.get("detectedVision")
        self._vision.set_subtitle("" if s["vision"] != "auto" else "The server does not say; images are sent" if can_see is None
                                  else "This model can see images" if can_see else "This model cannot see images")
        self._sandbox.set_active(s["sandbox"])
        problem = s.get("sandboxProblem")
        self._sandbox.set_subtitle(
            GLib.markup_escape_text(f"Not possible yet: {problem}. Until then commands are refused.") if problem else
            "Commands can only change files in the conversation's folder, and cannot see keys, passwords or browser "
            "profiles. When off, they can do everything you can.")
        self._free.set_active(s["defaultFree"])
        self._memory.set_active(s["memory"])
        for update in self._updates:
            update(s)
        self._filling = False

    # ---------------------------------------------------------------- pages

    def subpage(self, title, save=None):
        page = Adw.NavigationPage(title=title)
        view = Adw.ToolbarView()
        bar = Adw.HeaderBar()
        if save:
            button = Gtk.Button(label="Save", css_classes=["suggested-action"])
            button.connect("clicked", lambda *_: save())
            bar.pack_end(button)
        view.add_top_bar(bar)
        page.set_child(view)
        return page, view

    def _open_provider(self, provider):
        def save():
            values = {"name": name.get_text(), "baseUrl": url.get_text()}
            if provider:
                values["id"] = provider["id"]
            if key.get_text():
                values["apiKey"] = key.get_text()

            def saved(result, error):
                if error:
                    self.on_error(error)
                    return
                self.pop_subpage()
                self.call("provider.models", lambda models, e: self.on_error(
                    e or ("Added. Your next message uses Claude Code" if is_claude(values["baseUrl"]) else f"Connected: {len(models)} models" if models
                          else "Saved, but its server does not answer or lists no models")),
                    provider=result)
            self.call("provider.save", saved, **values)

        page, view = self.subpage(provider["name"] if provider else "Add provider", save)
        content = Adw.PreferencesPage()
        group = Adw.PreferencesGroup()
        name = Adw.EntryRow(title="Name")
        url = Adw.EntryRow(title="Base URL")
        key = Adw.PasswordEntryRow(title="API key (saved: leave empty to keep it)" if provider and provider["hasKey"] else "API key, if it needs one")
        if provider:
            name.set_text(provider["name"])
            url.set_text(provider["baseUrl"])
        else:
            presets = self.settings["presets"]
            choice = Adw.ComboRow(title="Preset", model=Gtk.StringList.new([p[0] for p in presets] + ["Other…"]))

            def chosen(*_):
                i = choice.get_selected()
                name.set_text(presets[i][0] if i < len(presets) else "")
                url.set_text(presets[i][1] if i < len(presets) else "https://")
            choice.connect("notify::selected", chosen)
            chosen()
            group.add(choice)
        for row in (name, url, key):
            group.add(row)

        def dress(*_):
            claude = is_claude(url.get_text())
            url.set_visible(not claude)
            key.set_visible(not claude)
            group.set_description(CLAUDE_CODE if claude else "Any OpenAI-compatible server works. The model needs to support tool calling.")
        url.connect("changed", dress)
        dress()
        content.add(group)
        if provider:
            actions = Adw.PreferencesGroup()
            if provider["id"] != self.settings["active"]:
                use = Adw.ButtonRow(title="Use this provider")
                use.connect("activated", lambda *_: self.call("provider.use", self._done_with_page, provider=provider["id"]))
                actions.add(use)
            if len(self.settings["providers"]) > 1:
                remove = Adw.ButtonRow(title="Remove", css_classes=["destructive-action"])
                remove.connect("activated", lambda *_: self.call("provider.delete", self._done_with_page, provider=provider["id"]))
                actions.add(remove)
            content.add(actions)
        view.set_content(content)
        self.push_subpage(page)

    def _done_with_page(self, _, error):
        if error:
            self.on_error(error)
        else:
            self.pop_subpage()

    @staticmethod
    def _editor(text):
        editor = Gtk.TextView(wrap_mode=Gtk.WrapMode.WORD_CHAR, top_margin=12, bottom_margin=12, left_margin=12, right_margin=12,
                              css_classes=["card"], vexpand=True)
        editor.get_buffer().set_text(text)
        return editor

    @staticmethod
    def _text(editor):
        return editor.get_buffer().get_text(*editor.get_buffer().get_bounds(), False)

    def _open_prompt(self):
        def save():
            self._set(systemPrompt=self._text(editor))
            self.pop_subpage()
        page, view = self.subpage("System prompt", save)
        editor = self._editor(self.settings["systemPrompt"] or self.settings["defaultPrompt"])
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8, margin_start=16, margin_end=16, margin_top=8, margin_bottom=16)
        box.append(Gtk.ScrolledWindow(child=editor, vexpand=True))
        reset = Gtk.Button(label="Back to the original", halign=Gtk.Align.START, css_classes=["flat"])
        reset.connect("clicked", lambda *_: editor.get_buffer().set_text(self.settings["defaultPrompt"]))
        box.append(reset)
        view.set_content(box)
        self.push_subpage(page)

    def _open_memory(self):
        def show(memory, error):
            if error:
                self.on_error(error)
                return
            editors = {}

            def save():
                left = [len(editors)]

                def saved(_, problem):
                    if problem:
                        self.on_error(problem)
                        return
                    left[0] -= 1
                    if not left[0]:
                        self.pop_subpage()
                for target, editor in editors.items():
                    self.call("memory.set", saved, target=target, entries=self._text(editor).split("\n\n"))

            page, view = self.subpage("Memory", save)
            box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8, margin_start=16, margin_end=16, margin_top=8, margin_bottom=16)
            box.append(Gtk.Label(label="The agent writes these notes itself, and they are sent to the model with every message. "
                                       "Correct or remove any of them; an empty line separates notes.", wrap=True, xalign=0,
                                 css_classes=["dim-label"]))
            for target, title in (("user", "About you"), ("memory", "The agent's notes")):
                part = memory[target]
                box.append(Gtk.Label(label=f"{title} · {part['used']} of {part['limit']} characters", xalign=0, css_classes=["heading"], margin_top=8))
                editors[target] = self._editor("\n\n".join(part["entries"]))
                box.append(Gtk.ScrolledWindow(child=editors[target], vexpand=True))
            view.set_content(box)
            self.push_subpage(page)
        self.call("memory.get", show)
