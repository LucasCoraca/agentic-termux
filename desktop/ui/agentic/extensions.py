"""Settings pages for plugins, MCP servers and skills."""
import base64

from gi.repository import Adw, Gdk, Gio, GLib, Gtk, Pango

from .items import VERTICAL, icon

GUIDE = "https://github.com/LucasCoraca/agentic-termux/blob/main/plugins/README.md"
esc = GLib.markup_escape_text


def _clear(box):
    while child := box.get_first_child():
        box.remove(child)


def _button(text, action, *css):
    button = Gtk.Button(label=text, css_classes=list(css) or ["neutral"], valign=Gtk.Align.CENTER)
    button.connect("clicked", lambda *_: action())
    return button


def ask(dialog, title, body, action, done, extra=None, destructive=False):
    """A question over the settings window."""
    box = Adw.AlertDialog(heading=title, body=body, extra_child=extra, close_response="cancel", default_response="ok")
    box.add_response("cancel", "Cancel")
    box.add_response("ok", action)
    box.set_response_appearance("ok", Adw.ResponseAppearance.DESTRUCTIVE if destructive else Adw.ResponseAppearance.SUGGESTED)
    box.connect("response", lambda _, answer: answer == "ok" and done())
    box.present(dialog)


def _editor_page(dialog, title, text, save, on_delete=None):
    """A page to edit a text file. It stays open when saving fails, so nothing is lost."""
    editor = Gtk.TextView(css_classes=["card", "mono"], top_margin=12, bottom_margin=12, left_margin=12, right_margin=12,
                          wrap_mode=Gtk.WrapMode.WORD_CHAR, monospace=True)
    editor.get_buffer().set_text(text)

    def saved(_, error):
        if error:
            dialog.on_error(error)
        else:
            dialog.pop_subpage()
    page, view = dialog.subpage(title, lambda: save(editor.get_buffer().get_text(*editor.get_buffer().get_bounds(), False), saved))
    box = Gtk.Box(orientation=VERTICAL, spacing=10, margin_start=16, margin_end=16, margin_top=8, margin_bottom=16)
    box.append(Gtk.ScrolledWindow(child=editor, vexpand=True))
    if on_delete:
        box.append(_button("Delete…", on_delete, "flat", "error-text"))
    view.set_content(box)
    dialog.push_subpage(page)


class McpPage:
    def __init__(self, dialog, refresh):
        self.dialog = dialog
        self._refresh = refresh
        self.page, view = dialog.subpage("MCP servers")
        self._content = Adw.PreferencesPage()
        self._groups = []
        view.set_content(self._content)
        dialog.push_subpage(self.page)
        dialog.call("ext.list", self._show)

    def _show(self, data, error):
        if error:
            self.dialog.on_error(error)
            if not data:
                return
        for group in self._groups:
            self._content.remove(group)
        group = Adw.PreferencesGroup(description="Programs or addresses that give the agent more tools. They run with everything "
                                     "you can do, outside “Protect my files”.")
        if data.get("mcpError"):
            group.add(Adw.ActionRow(title="mcp.json cannot be read", subtitle=esc(data.get("mcpError")), css_classes=["error"]))
        for server in data["servers"]:
            group.add(self._row(server))
        actions = Adw.PreferencesGroup()
        actions.add(self.dialog.link("Add server", "A command or an address", self._add))
        actions.add(self.dialog.link("Edit mcp.json", "For headers, tokens and environment variables", self._edit))
        again = Adw.ButtonRow(title="Reconnect all")
        again.connect("activated", lambda *_: self._call("mcp.reconnect"))
        actions.add(again)
        self._groups = [group, actions]
        for g in self._groups:
            self._content.add(g)
        self._refresh()

    def _call(self, method, **params):
        self.dialog.call(method, self._show, **params)

    def _row(self, s):
        state = {"connected": f"Connected · {len(s['tools'])} tool" + ("s" if len(s["tools"]) != 1 else ""), "failed": f"Failed · {s['detail']}",
                 "connecting": "Connecting…", "off": "Off"}.get(s["state"], "Connects when the agent starts")
        row = Adw.ExpanderRow(title=esc(s["name"]), subtitle=esc(state), subtitle_lines=3)
        if not s["plugin"]:
            switch = Gtk.Switch(active=s["enabled"], valign=Gtk.Align.CENTER)
            switch.connect("notify::active", lambda w, _: self._call("mcp.toggle", name=s["name"], enabled=w.get_active()))
            row.add_suffix(switch)
        kind = "Command" if s["type"] == "stdio" else "Address"
        row.add_row(Adw.ActionRow(title=kind, subtitle=esc(s["target"]), subtitle_selectable=True, css_classes=["property"]))
        if s["tools"]:
            row.add_row(Adw.ActionRow(title="Tools", subtitle=esc("\n".join(s["tools"])), subtitle_selectable=True, css_classes=["property"]))
        buttons = Gtk.Box(spacing=8, margin_start=12, margin_end=12, margin_top=10, margin_bottom=10, homogeneous=True)
        buttons.append(_button("Reconnect", lambda: self._call("mcp.reconnect", name=s["name"])))
        if not s["plugin"]:
            buttons.append(_button("Remove", lambda: ask(self.dialog, f"Remove “{s['name']}”?", "It is taken out of mcp.json.", "Remove",
                                                         lambda: self._call("mcp.remove", name=s["name"]), destructive=True)))
        row.add_row(Gtk.ListBoxRow(child=buttons, activatable=False, selectable=False))
        return row

    def _add(self):
        def save():
            def added(data, error):
                if error:
                    self.dialog.on_error(error)
                else:
                    self.dialog.pop_subpage()
                    self._show(data, None)
            self.dialog.call("mcp.add", added, name=name.get_text(), target=target.get_text())
        page, view = self.dialog.subpage("Add server", save)
        content = Adw.PreferencesPage()
        group = Adw.PreferencesGroup(description="A command such as npx -y @scope/server, or an address such as https://…/mcp. "
                                     "It starts right away.")
        name = Adw.EntryRow(title="Name")
        target = Adw.EntryRow(title="Command or address")
        group.add(name)
        group.add(target)
        content.add(group)
        view.set_content(content)
        self.dialog.push_subpage(page)

    def _edit(self):
        def show(text, error):
            if error:
                self.dialog.on_error(error)
                return

            def save(new, saved):
                self.dialog.call("mcp.write", lambda data, e: (saved(data, e), data and self._show(data, None)), text=new)
            _editor_page(self.dialog, "mcp.json", text, save)
        self.dialog.call("mcp.read", show)


class SkillsPage:
    def __init__(self, dialog, refresh):
        self.dialog = dialog
        self._refresh = refresh
        page, view = dialog.subpage("Skills")
        self._content = Adw.PreferencesPage()
        self._groups = []
        view.set_content(self._content)
        dialog.push_subpage(page)
        dialog.call("ext.list", self._show)

    def _show(self, data, error):
        if error:
            self.dialog.on_error(error)
            if not data:
                return
        for group in self._groups:
            self._content.remove(group)
        group = Adw.PreferencesGroup(description="Instructions the agent loads when a task needs them. Type /name in a message to use "
                                     "one yourself. The agent also writes its own.")
        for skill in data["skills"]:
            group.add(self.dialog.link("/" + skill["name"], skill["description"][:160], lambda s=skill: self._open(s)))
        actions = Adw.PreferencesGroup()
        actions.add(self.dialog.link("New skill", "", self._new))
        actions.add(self.dialog.link("Open folder", "~/.agent/skills", self._folder))
        self._groups = [group, actions]
        for g in self._groups:
            self._content.add(g)
        self._refresh()

    def _folder(self):
        path = self.dialog.settings["skillsDir"]
        GLib.mkdir_with_parents(path, 0o755)
        Gtk.FileLauncher.new(Gio.File.new_for_path(path)).launch(self.dialog.get_root(), None, None)

    def _open(self, skill):
        def show(text, error):
            if error:
                self.dialog.on_error(error)
                return

            def save(new, saved):
                self.dialog.call("skill.write", lambda data, e: (saved(data, e), data and self._show(data, None)), name=skill["name"], text=new)

            def delete():
                def deleted(data, e):
                    if not e:
                        self.dialog.pop_subpage()
                    self._show(data, e)
                ask(self.dialog, f"Delete “{skill['name']}”?", f"The whole folder {skill['dir']} is deleted.", "Delete",
                    lambda: self.dialog.call("skill.delete", deleted, name=skill["name"]), destructive=True)
            _editor_page(self.dialog, "/" + skill["name"], text, save, None if skill["plugin"] else delete)
        self.dialog.call("skill.read", show, name=skill["name"])

    def _new(self):
        form = Gtk.Box(orientation=VERTICAL, spacing=8)
        name = Gtk.Entry(placeholder_text="Name", activates_default=True)
        when = Gtk.Entry(placeholder_text="When should the agent use it?", activates_default=True)
        form.append(name)
        form.append(when)

        def create():
            def created(data, error):
                self._show(data, error)
                if data:
                    self._open(next(s for s in data["skills"] if s["name"] == data["created"]))
            self.dialog.call("skill.create", created, name=name.get_text(), description=when.get_text())
        ask(self.dialog, "New skill", "", "Create", create, extra=form)


class PluginsPage:
    def __init__(self, dialog, refresh):
        self.dialog = dialog
        self._refresh = refresh
        self._icons = {}
        self._data = None
        self._log = None  # (plugin, text buffer, page button)
        page, view = dialog.subpage("Plugins")
        self._box = Gtk.Box(orientation=VERTICAL, spacing=12, margin_start=16, margin_end=16, margin_top=8, margin_bottom=24)
        view.set_content(Gtk.ScrolledWindow(child=Adw.Clamp(child=self._box, maximum_size=600), hscrollbar_policy=Gtk.PolicyType.NEVER))
        self._box.append(Gtk.Label(label="Loading repositories…", css_classes=["secondary"], margin_top=24))
        handlers = dialog.event_handlers
        mine = (("plugins", lambda e: self.load()), ("plugin.log", self._on_log))
        for name, handler in mine:
            handlers.setdefault(name, []).append(handler)
        page.connect("hidden", lambda *_: dialog.get_visible_page_is(page) or [handlers[n].remove(h) for n, h in mine if h in handlers[n]])
        dialog.push_subpage(page)
        self.load()

    def load(self, **params):
        self.dialog.call("plugin.list", self._show, **params)

    def _show(self, data, error):
        if error:
            self.dialog.on_error(error)
        if not data:
            return
        self._data = data
        _clear(self._box)
        self._heading("Installed")
        if not data["installed"]:
            self._note("No plugins yet. Plugins set up services and give the agent new tools.")
        for p in data["installed"]:
            self._box.append(self._installed(p))
        self._heading("Available")
        if not data["available"] and not data["errors"]:
            self._note("Everything in your repositories is installed.")
        for p in data["available"]:
            self._box.append(self._available(p))
        for url, problem in data["errors"].items():
            self._note(f"Couldn't load {url}: {problem}", "error-text")
        actions = Gtk.Box(spacing=8, margin_top=8, homogeneous=True)
        actions.append(_button("Repositories", self._repos))
        actions.append(_button("Refresh", lambda: self.load(refresh=True)))
        actions.append(_button("How to make one", lambda: Gtk.UriLauncher.new(GUIDE).launch(self.dialog.get_root(), None, None)))
        self._box.append(actions)
        self._refresh()

    def _heading(self, text):
        self._box.append(Gtk.Label(label=text, xalign=0, css_classes=["heading"], margin_top=8))

    def _note(self, text, *css):
        self._box.append(Gtk.Label(label=text, xalign=0, wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR, css_classes=["small", *(css or ["secondary"])]))

    def _card(self, p, meta, suffix=None):
        card = Gtk.Box(orientation=VERTICAL, spacing=10, css_classes=["plugin"])
        head = Gtk.Box(spacing=12)
        picture = Gtk.Image(pixel_size=40, icon_name="oc-tool-api-symbolic", css_classes=["plugin-icon"], overflow=Gtk.Overflow.HIDDEN)
        self._load_icon(picture, p)
        head.append(picture)
        names = Gtk.Box(orientation=VERTICAL, valign=Gtk.Align.CENTER, hexpand=True)
        names.append(Gtk.Label(label=p.get("name") or p["id"], xalign=0, css_classes=["medium"], ellipsize=Pango.EllipsizeMode.END))
        names.append(Gtk.Label(label=" · ".join(filter(None, meta)), xalign=0, css_classes=["small", "secondary"], ellipsize=Pango.EllipsizeMode.END))
        head.append(names)
        if suffix:
            head.append(suffix)
        card.append(head)
        return card

    def _load_icon(self, picture, p):
        key = (p.get("repo"), p["id"])

        def show(data, _):
            self._icons[key] = data
            if data:
                try:
                    picture.set_from_paintable(Gdk.Texture.new_from_bytes(GLib.Bytes.new(base64.b64decode(data))))
                except GLib.Error:
                    pass  # Not a picture.
        if key in self._icons:
            show(self._icons[key], None)
        else:
            self.dialog.call("plugin.icon", show, repo=p.get("repo"), id=p["id"])

    def _text(self, card, text, *css):
        if text:
            card.append(Gtk.Label(label=text, xalign=0, wrap=True, css_classes=["small", *css]))

    def _available(self, p):
        repo = p["repoName"] if len(self._data["repos"]) > 1 else ""
        card = self._card(p, (p["version"] and "v" + p["version"], p["author"], repo))
        self._text(card, p["description"], "secondary")
        button = _button("Working…" if p["busy"] else "Install", lambda: self._confirm(p["repo"], p["id"], False), "primary")
        button.set_sensitive(not p["busy"])
        button.set_halign(Gtk.Align.START)
        card.append(button)
        return card

    def _installed(self, p):
        broken = p.get("error")
        switch = None
        if not broken:
            switch = Gtk.Switch(active=p["enabled"], valign=Gtk.Align.CENTER, sensitive=not p["busy"])
            switch.connect("notify::active", lambda w, _: self.dialog.call("plugin.enable", self._show, id=p["id"], enabled=w.get_active()))
        card = self._card(p, () if broken else ("v" + p["version"], p["author"]), switch)
        provides = "" if broken else "".join((
            f" · {len(p['tools'])} tool" + ("s" if len(p["tools"]) != 1 else "") if p["tools"] else "", " · MCP server" if p["servers"] else "",
            " · skills" if p["skills"] else "", " · shell setup" if p["shellEnv"] else ""))
        if p["busy"]:
            text, css = "Working…", "secondary"
        elif broken:
            text, css = f"Can't be read: {broken}", "error-text"
        elif p["setup"] != "ok":
            text, css = "Setup failed. Run it again to see why." if p["setup"] == "failed" else "Setup hasn't run yet.", "error-text"
        elif p["missing"]:
            text, css = "Needs settings: " + ", ".join(p["missing"]), "warning-text"
        elif not p["enabled"]:
            text, css = "Off", "secondary"
        else:
            text, css = "Ready" + provides, "success-text"
        if p.get("update") and not p["busy"]:
            text += f" · {p['update']} available"
        self._text(card, text, css)
        self._text(card, p.get("description"), "secondary")
        if not p["busy"]:
            buttons = Gtk.Box(spacing=8)
            if p.get("update"):
                buttons.append(_button("Update", lambda: self._confirm(p["updateRepo"], p["id"], True), "primary"))
            if not broken and p["setup"] != "ok":
                buttons.append(_button("Run setup", lambda: self._work("plugin.setup", p, "Setting up"), "primary"))
            if not broken and p["asks"]:
                buttons.append(_button("Settings", lambda: self._settings(p["id"]), "primary" if p["missing"] else "neutral"))
            buttons.append(_button("Remove", lambda: ask(
                self.dialog, f"Remove {p.get('name') or p['id']}?", "Its files and settings are deleted, and the agent loses its tools. "
                "Programs it installed stay.", "Remove", lambda: self.dialog.call("plugin.remove", self._failed, id=p["id"]), destructive=True)))
            card.append(buttons)
        return card

    def _failed(self, _, error):
        if error:
            self.dialog.on_error(error)

    def _confirm(self, repo, plugin, update):
        """Shows what it will do before anything is downloaded or run."""
        def show(m, error):
            if error:
                self.dialog.on_error(error)
                return
            parts = [m["description"]]
            if m["packages"]:
                parts.append("Installs, if missing: " + ", ".join(m["packages"]))
            if m["install"].strip():
                parts.append("Then runs:\n" + m["install"].strip())
            if m["tools"]:
                parts.append("Gives the agent these tools:\n" + "\n".join(
                    "• " + t["name"] + (" (runs without asking)" if t["auto"] else "") for t in m["tools"]))
            if m["servers"]:
                parts.append("Starts MCP servers: " + ", ".join(m["servers"]))
            if m["shellEnv"]:
                parts.append("Exports to the agent's shell: " + ", ".join(m["shellEnv"]))
            if m["asks"]:
                parts.append("Asks for: " + ", ".join(m["asks"]))
            if m["homepage"]:
                parts.append(m["homepage"])
            parts.append("Its setup runs with everything you can do. Only install plugins you trust.")
            text = Gtk.Label(label="\n\n".join(filter(None, parts)), xalign=0, wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR)
            scroll = Gtk.ScrolledWindow(child=text, propagate_natural_height=True, max_content_height=360, hscrollbar_policy=Gtk.PolicyType.NEVER)
            ask(self.dialog, f"{'Update' if update else 'Install'} {m['name']}?", "", f"Update to {m['version']}" if update else "Install",
                lambda: self._work("plugin.install", m, "Installing", repo=repo), extra=scroll)
        self.dialog.call("plugin.manifest", show, repo=repo, id=plugin)

    def _work(self, method, p, doing, **params):
        text = Gtk.TextView(editable=False, cursor_visible=False, monospace=True, wrap_mode=Gtk.WrapMode.WORD_CHAR, css_classes=["card", "mono"],
                            top_margin=12, bottom_margin=12, left_margin=12, right_margin=12)
        scroll = Gtk.ScrolledWindow(child=text, vexpand=True, margin_start=16, margin_end=16, margin_top=8, margin_bottom=16)
        adjustment = scroll.get_vadjustment()
        adjustment.connect("changed", lambda a: a.set_value(a.get_upper()))
        page, view = self.dialog.subpage(f"{doing} {p.get('name') or p['id']}")
        view.set_content(scroll)
        self._log = (p["id"], text.get_buffer(), page)
        self.dialog.push_subpage(page)
        self.dialog.call(method, self._failed, id=p["id"], **params)

    def _on_log(self, e):
        if not self._log or self._log[0] != e["plugin"]:
            return
        _, buffer, page = self._log
        buffer.insert(buffer.get_end_iter(), e["text"].replace("\r", ""))
        if "ok" in e:
            self._log = None

            def next_step(config, error):
                if config and any(f["required"] and not f["saved"] and not f["value"] for f in config["fields"]):
                    self.dialog.pop_subpage()
                    self._settings(e["plugin"])
            if e["ok"] and self.dialog.get_visible_page_is(page):
                self.dialog.call("plugin.config", next_step, id=e["plugin"])

    def _settings(self, plugin):
        def show(config, error):
            if error:
                self.dialog.on_error(error)
                return
            rows = {}

            def save():
                values = {}
                for f in config["fields"]:
                    row = rows[f["key"]]
                    if f["type"] == "boolean":
                        values[f["key"]] = "true" if row.get_active() else "false"
                    elif f["type"] == "choice" and f["options"]:
                        values[f["key"]] = f["options"][row.get_selected()]
                    elif f["type"] != "secret" or row.get_text():
                        values[f["key"]] = row.get_text().strip()

                def saved(data, e):
                    if e:
                        self.dialog.on_error(e)
                    else:
                        self.dialog.pop_subpage()
                        self._show(data, None)
                self.dialog.call("plugin.setConfig", saved, id=plugin, values=values)

            page, view = self.dialog.subpage(config["name"], save)
            content = Adw.PreferencesPage()
            for f in config["fields"]:
                group = Adw.PreferencesGroup()
                title = f["label"] + (" *" if f["required"] else "")
                if f["type"] == "boolean":
                    row = Adw.SwitchRow(title=title, active=f["value"].lower() in ("true", "1"))
                elif f["type"] == "choice" and f["options"]:
                    row = Adw.ComboRow(title=title, model=Gtk.StringList.new(f["options"]))
                    row.set_selected(f["options"].index(f["value"]) if f["value"] in f["options"] else 0)
                elif f["type"] == "secret":
                    row = Adw.PasswordEntryRow(title=title + (" (saved: leave empty to keep it)" if f["saved"] else ""))
                else:
                    row = Adw.EntryRow(title=title, text=f["value"])
                rows[f["key"]] = row
                group.add(row)
                if f["help"]:
                    group.add(Gtk.Label(label=f["help"], xalign=0, wrap=True, selectable=True, wrap_mode=Pango.WrapMode.WORD_CHAR,
                                        css_classes=["small", "secondary"], margin_top=8))
                content.add(group)
            note = Adw.PreferencesGroup(description="Saved in a file only you can read, and given to the plugin's commands as environment variables.")
            content.add(note)
            view.set_content(content)
            self.dialog.push_subpage(page)
        self.dialog.call("plugin.config", show, id=plugin)

    def _repos(self):
        page, view = self.dialog.subpage("Repositories", lambda: self.dialog.call("plugin.repos", saved, urls=[
            line for line in buffer.get_text(*buffer.get_bounds(), False).splitlines() if line.strip()]))

        def saved(_, error):
            if error:
                self.dialog.on_error(error)
            else:
                self.dialog.pop_subpage()
                self.load()
        box = Gtk.Box(orientation=VERTICAL, spacing=10, margin_start=16, margin_end=16, margin_top=8, margin_bottom=16)
        box.append(Gtk.Label(label="Addresses of plugin indexes (index.json), one per line. Plugins can do everything you can: "
                                   "only add repositories you trust.", xalign=0, wrap=True, css_classes=["secondary"]))
        text = Gtk.TextView(css_classes=["card"], top_margin=12, bottom_margin=12, left_margin=12, right_margin=12, wrap_mode=Gtk.WrapMode.CHAR)
        buffer = text.get_buffer()
        buffer.set_text("\n".join(self._data["repos"]))
        box.append(Gtk.ScrolledWindow(child=text, vexpand=True))
        view.set_content(box)
        self.dialog.push_subpage(page)


def part(dialog, page):
    """The "Extensions" section of the settings."""
    group = Adw.PreferencesGroup(title="Extensions")
    plugins = dialog.link("Plugins", "", lambda: PluginsPage(dialog, refresh))
    servers = dialog.link("MCP servers", "", lambda: McpPage(dialog, refresh))
    skills = dialog.link("Skills", "", lambda: SkillsPage(dialog, refresh))
    for row in (plugins, servers, skills):
        group.add(row)
    page.add(group)

    def show(data, _):
        if data:
            names = [s["name"] + (" (failed)" if s["state"] == "failed" else "" if s["enabled"] else " (off)") for s in data["servers"]]
            servers.set_subtitle(esc("mcp.json cannot be read" if data.get("mcpError") else ", ".join(names) or "None yet"))
            skills.set_subtitle(esc(", ".join("/" + s["name"] for s in data["skills"][:8]) or "None yet"))

    def installed(names, _):
        plugins.set_subtitle(esc(", ".join(names) if names else "None installed"))

    def refresh():
        dialog.call("ext.list", show)
        dialog.call("plugin.names", installed)
    refresh()
    return lambda settings: None
