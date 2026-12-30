"""Routines, saved passwords and what the agent may see of the computer: their settings, and their questions in the
message box."""
import json
import sys
from pathlib import Path

from gi.repository import Adw, Gio, GLib, Gtk, Pango

from . import items
from .extensions import ask
from .items import VERTICAL
from .markdown import text_label

esc = GLib.markup_escape_text
IDENTITY = Path(__file__).resolve().parents[2] / "daemon" / "helpers" / "identity.py"
SCHEDULES = "daily at 7am · weekdays at 8:30 · every monday at 9am · every 2h · in 30m · tomorrow at 18:00 · 2026-12-25 09:00"


def _label(text, *css, **options):
    return Gtk.Label(label=text, xalign=0, wrap=True, wrap_mode=Pango.WrapMode.WORD_CHAR, css_classes=list(css), **options)


def _moment(millis):
    return GLib.DateTime.new_from_unix_local(millis // 1000).format("%a %-d %b, %H:%M")


def _name(text):
    """As the daemon writes the names of secrets."""
    return "_".join("".join(c if c.isascii() and c.isalnum() else " " for c in text.upper()).split())


# ---------------------------------------------------------------- questions

class Form(Gtk.Box):
    """A question in the message box, with its buttons."""

    def __init__(self, title, answer):
        super().__init__(orientation=VERTICAL, margin_start=14, margin_end=14, margin_top=12, spacing=8)
        self.answer = answer
        self.append(_label(title, "medium"))
        self.buttons = Gtk.Box(spacing=8, homogeneous=True, margin_top=2)

    def button(self, text, action, css="neutral"):
        button = Gtk.Button(label=text, css_classes=[css])
        button.connect("clicked", lambda *_: action())
        self.buttons.append(button)
        return button

    def end(self):
        self.append(self.buttons)
        self.append(Gtk.Box(css_classes=["rule"], margin_top=4))
        return self

    def focus(self, widget):
        # Not there yet: the box is still opening.
        self.connect("map", lambda *_: GLib.idle_add(lambda: widget.grab_focus() and False))


def secret_form(q, answer):
    form = Form(f"The agent asks for {q['name']}", answer)
    for text in dict.fromkeys(filter(None, (q.get("description") and "For: " + q["description"], q.get("reason")))):
        form.append(_label(text, "small", "secondary"))
    login = Gtk.Entry(placeholder_text="User name or e-mail", text=q.get("login") or "", css_classes=["ui-input"])
    login.update_property([Gtk.AccessibleProperty.LABEL], ["User name or e-mail"])
    value = Gtk.PasswordEntry(placeholder_text="Password or value", show_peek_icon=True, css_classes=["ui-input"])
    value.update_property([Gtk.AccessibleProperty.LABEL], ["Password or value"])
    if q.get("withLogin"):
        form.append(login)
    form.append(value)
    form.append(_label("The agent can use the password or value but is never shown it; a login name is not hidden from it. "
                       "It is saved in your system keyring; see Settings → Passwords and keys. Each use is shown to you first.",
                       "tiny", "tertiary"))

    def save():
        if value.get_text():
            answer("allow", {"value": value.get_text(), "login": login.get_text()})
    form.button("Don't give it", lambda: answer("deny"))
    button = form.button("Save", save, "primary")
    button.set_sensitive(False)
    value.connect("changed", lambda *_: button.set_sensitive(bool(value.get_text())))
    value.connect("activate", lambda *_: save())
    login.connect("activate", lambda *_: value.grab_focus())
    form.focus(login if q.get("withLogin") and not login.get_text() else value)
    return form.end()


class Identity:
    """Has the computer check that the user is here, by password or fingerprint, as when they unlock it."""

    def __init__(self, on_prompt, on_info, on_result):
        self._on = {"prompt": on_prompt, "info": on_info, "result": on_result}
        self._process = Gio.Subprocess.new([sys.executable, "-I", str(IDENTITY)],
                                           Gio.SubprocessFlags.STDIN_PIPE | Gio.SubprocessFlags.STDOUT_PIPE | Gio.SubprocessFlags.STDERR_SILENCE)
        self._lines = Gio.DataInputStream.new(self._process.get_stdout_pipe())
        self._next()

    def _next(self):
        self._lines.read_line_async(GLib.PRIORITY_DEFAULT, None, self._read)

    def _read(self, lines, result):
        line = lines.read_line_finish_utf8(result)[0]
        if not self._process:
            return
        message = json.loads(line) if line else {"result": "wrong"}
        for kind, handler in self._on.items():
            if kind in message:
                handler(message[kind])
        if "result" not in message:
            self._next()

    def reply(self, text):
        self._process.get_stdin_pipe().write_all((json.dumps({"answer": text}) + "\n").encode(), None)

    def stop(self):
        process, self._process = self._process, None
        if process:
            process.force_exit()


def use_secret_form(q, answer):
    names = ", ".join(q["names"])
    form = Form(f"Let the agent use {names}?", answer)
    args = q.get("args") or {}
    text = args["command"] if isinstance(args.get("command"), str) and len(args) == 1 else json.dumps(args, indent=2, ensure_ascii=False)
    form.append(_label(f"With {items.tool_label(q['use'])}" + (f" · {q['subAgent']}" if q.get("subAgent") else "")
                       + ". The agent uses it without seeing it.", "small", "secondary"))
    command = text_label(["mono", "ask-command"])
    command.set_text(text)
    form.append(Gtk.ScrolledWindow(child=command, propagate_natural_height=True, max_content_height=220,
                                   hscrollbar_policy=Gtk.PolicyType.NEVER))
    note = _label("", "small", "secondary", visible=False)
    entry = Gtk.PasswordEntry(show_peek_icon=True, css_classes=["ui-input"], visible=False)
    form.append(note)
    form.append(entry)
    state = {"check": None, "choice": None}

    def say(text, *css):
        note.set_text(text)
        note.set_css_classes(["small", *(css or ("secondary",))])
        note.set_visible(bool(text))

    def prompt(text):
        entry.set_text("")
        entry.set_visible(True)
        entry.set_sensitive(True)
        entry.set_property("placeholder-text", "Your password" if "assword" in text else text.strip(" :"))
        if not note.get_visible():
            say("Confirm it is you, with the password of this computer.")
        entry.grab_focus()
        # One button is left, to go on with what was chosen.
        for choice, button in chosen.items():
            button.set_visible(choice == state["choice"])
            button.set_label("Confirm")
            button.set_sensitive(True)

    def result(how):
        state["check"] = None
        if how == "wrong":
            say("That was not right. Try again.", "error-text")
            check()
        else:  # Also when the computer has nothing to check with, as a phone without a screen lock.
            answer("allow", state["choice"])

    def check():
        state["check"] = Identity(prompt, lambda text: say(text), result)

    def choose(choice):
        if state["choice"]:
            enter()
            return
        state["choice"] = choice
        for button in chosen.values():
            button.set_sensitive(False)
        check()

    def enter(*_):
        if state["check"] and entry.get_text():
            entry.set_sensitive(False)
            chosen[state["choice"]].set_sensitive(False)
            state["check"].reply(entry.get_text())
    entry.connect("activate", enter)
    form.connect("unrealize", lambda *_: state["check"] and state["check"].stop())
    form.button("Deny", lambda: answer("deny"))
    chosen = {"once": form.button("Allow once", lambda: choose("once")),
              "session": form.button("Always allow", lambda: choose("session"), "primary")}
    chosen["session"].set_tooltip_text(f"Let it use {names} for the rest of this conversation")
    return form.end()


def routine_form(q, answer):
    name = q.get("known") or q.get("name") or "a routine"
    title = {"create": f"Set up the routine “{name}”?", "update": f"Change the routine “{name}”?", "delete": f"Delete the routine “{name}”?",
             "pause": f"Pause the routine “{name}”?", "resume": f"Resume the routine “{name}”?",
             "run": f"Run the routine “{name}” now?"}.get(q["action"], f"{items.tool_label(q['action'])}: “{name}”?")
    form = Form(title, answer)
    if q.get("schedule"):
        form.append(_label("When: " + q["schedule"], "small", "secondary"))
    if q.get("prompt"):
        form.append(Gtk.ScrolledWindow(child=_label(q["prompt"], "small"), propagate_natural_height=True, max_content_height=160,
                                       hscrollbar_policy=Gtk.PolicyType.NEVER))
    if q["action"] == "create":
        form.append(_label("It runs without you: it can read and look things up, but not run commands or change files.", "tiny", "tertiary"))
    form.button("Deny", lambda: answer("deny"))
    form.button("Allow", lambda: answer("allow"), "primary")
    return form.end()


def access_form(q, answer):
    form = Form(f"Let the agent use your {q['what']}?", answer)
    what = {"calendar": "It can read your events, and add or remove them when you allow it.",
            "camera": "It can take photos, saved in this conversation's folder.",
            "location": "It can see roughly where this computer is. The system finds that out from nearby networks."}.get(q["what"], "")
    form.append(_label(what + " To change this later: Settings → Computer access.", "small", "secondary"))
    form.button("Not now", lambda: answer("deny"))
    form.button("Allow", lambda: answer("allow"), "primary")
    return form.end()


FORMS = {"secret": secret_form, "use-secret": use_secret_form, "routine": routine_form, "access": access_form}


# ---------------------------------------------------------------- settings

def part(dialog, page):
    group = Adw.PreferencesGroup(title="Routines and passwords")
    routines = dialog.link("Routines", "Things the agent does on a schedule without being asked", lambda: RoutinesPage(dialog))
    secrets = dialog.link("Passwords and keys", "", lambda: SecretsPage(dialog))
    group.add(routines)
    group.add(secrets)
    page.add(group)

    access = Adw.PreferencesGroup(title="Computer access")
    filling = [False]

    def switch(title, key):
        row = Adw.SwitchRow(title=title)
        row.connect("notify::active", lambda r, _: filling[0] or dialog.call(
            "desktop.access", lambda _, e: e and dialog.on_error(e), **{key: r.get_active()}))
        access.add(row)
        return row
    calendar = switch("Calendar", "calendar")
    notifications = switch("Notifications from other apps", "notifications")
    camera = switch("Camera", "camera")
    location = switch("Location", "location")
    access.add(dialog.link("Alarms and timers", "What the agent has set", lambda: AlarmsPage(dialog)))
    page.add(access)

    def update(s):
        filling[0] = True
        names = s.get("secrets") or []
        secrets.set_subtitle(esc(", ".join(names[:4]) + (f" and {len(names) - 4} more" if len(names) > 4 else "")) if names
                             else "None saved. The agent asks when it needs one.")
        calendar.set_active(s["calendar"])
        calendar.set_subtitle("Allowed: the agent can read your calendar and add events" if s["calendar"]
                              else "Not allowed. The agent asks the first time it needs it.")
        for row, key, what in ((camera, "camera", "take photos"), (location, "location", "see roughly where this computer is")):
            row.set_active(s[key])
            row.set_subtitle(f"Allowed: the agent can {what}" if s[key] else "Not allowed. The agent asks the first time it needs it.")
        notifications.set_active(s["notifications"])
        notifications.set_subtitle("Allowed: the agent can read what other apps notify you of. They are kept in memory until you log out."
                                   if s["notifications"] else "Not allowed. Turn this on to let it tell you what came in.")
        filling[0] = False
    return update


class ListPage:
    """A page with a list from the daemon and what can be added to it."""

    title = method = about = empty = footer = ""
    event = None

    def __init__(self, dialog):
        self.dialog = dialog
        page, view = dialog.subpage(self.title)
        self._content = Adw.PreferencesPage()
        self._groups = []
        view.set_content(self._content)
        if self.event:
            handlers = dialog.event_handlers.setdefault(self.event, [])
            again = lambda _: self.load()  # noqa: E731
            handlers.append(again)
            page.connect("hidden", lambda *_: again in handlers and page.get_parent() is None and handlers.remove(again))
        dialog.push_subpage(page)
        self.load()

    def load(self, *_):
        self.dialog.call(self.method, self.show)

    def show(self, entries, error):
        if error:
            self.dialog.on_error(error)
            return
        for group in self._groups:
            self._content.remove(group)
        listed = Adw.PreferencesGroup(description=self.about)
        for entry in entries:
            listed.add(self.row(entry))
        if not entries:
            listed.add(Adw.ActionRow(title=self.empty, css_classes=["dim-label"]))
        self._groups = [listed]
        extra = self.actions()
        if extra or self.footer:
            group = Adw.PreferencesGroup()
            if extra:
                group.add(extra)
            if self.footer:
                group.add(_label(self.footer, "caption", "dim-label", margin_top=12, margin_start=6, margin_end=6))
            self._groups.append(group)
        for group in self._groups:
            self._content.add(group)

    def actions(self):
        return None

    def done(self, _, error):
        """After a page of its own changed something."""
        if error:
            self.dialog.on_error(error)
        else:
            self.dialog.pop_subpage()
            self.load()


class RoutinesPage(ListPage):
    title = "Routines"
    method = "routines.list"
    event = "routines"
    about = ("Things the agent does on a schedule without being asked: a reminder, a morning briefing, a regular check. Each run is "
             "a new conversation, and you get its result as a notification. Ask the agent to set one up, or add one here.")
    empty = "No routines yet"
    footer = ("A routine can read files, use the browser, its skills and what it remembers, but cannot run commands, write files or "
              "use saved passwords, because nobody is there to approve them. You can allow one routine every tool; saved passwords "
              "stay unavailable. A routine that finds nothing worth telling sends no notification. One that fails three times in a "
              "row is paused. The computer has to be on and awake.")

    @staticmethod
    def state(r):
        if r["enabled"]:
            return "Next: " + _moment(r["nextRunAt"]) if r.get("nextRunAt") else "Done"
        return "Done" if r["once"] and r.get("lastRunAt") else "Paused after failing three times" if r["pausedByFailures"] else "Paused"

    def row(self, r):
        lines = [r["schedule"] + " · " + self.state(r)]
        if r.get("lastRunAt"):
            how = {"ok": "done", "silent": "nothing to report", "error": "failed", "running": "running"}.get(r["lastStatus"], "")
            lines.append(f"Last: {_moment(r['lastRunAt'])}" + (f" ({how})" if how else ""))
        if r["tools"] == "all":
            lines.append("May use every tool")
        return self.dialog.link(r["name"], "\n".join(lines), lambda: self._edit(r))

    def actions(self):
        return self.dialog.link("Add a routine", "Say what to do and when", lambda: self._edit(None))

    def _edit(self, r):
        dialog = self.dialog

        def save():
            text = prompt.get_buffer()
            dialog.call("routines.save", self.done, id=r["id"] if r else "", name=name.get_text(), schedule=when.get_text(),
                        prompt=text.get_text(*text.get_bounds(), False), allTools=every.get_active(), enabled=on.get_active())
        page, view = dialog.subpage(r["name"] if r else "Add a routine", save)
        content = Adw.PreferencesPage()
        first = Adw.PreferencesGroup()
        name = Adw.EntryRow(title="Name, e.g. Morning briefing", text=r["name"] if r else "")
        when = Adw.EntryRow(title="When, e.g. daily at 7am", text=r["schedule"] if r else "")
        first.add(name)
        first.add(when)
        help_text = _label(SCHEDULES, "caption", "dim-label", margin_top=8, margin_start=6, margin_end=6)
        first.add(help_text)
        content.add(first)

        def check(*_):
            asked = when.get_text().strip()

            def checked(result, error):
                if asked != when.get_text().strip():
                    return
                known = result and result["next"]
                help_text.set_text(f"Next: {_moment(known)}" if known else "That time has already passed" if result else SCHEDULES)
            if asked:
                dialog.call("routines.check", checked, schedule=asked)
            else:
                help_text.set_text(SCHEDULES)
        when.connect("changed", check)
        check()

        task = Adw.PreferencesGroup(title="What to do")
        prompt = Gtk.TextView(wrap_mode=Gtk.WrapMode.WORD_CHAR, top_margin=12, bottom_margin=12, left_margin=12, right_margin=12,
                              accepts_tab=False, css_classes=["routine-task"])
        prompt.update_property([Gtk.AccessibleProperty.LABEL], ["What to do"])
        prompt.get_buffer().set_text(r["prompt"] if r else "")
        hint = _label("Look up today's weather in Lisbon and tell me if I need an umbrella", "dim-label", can_target=False,
                      margin_start=12, margin_end=12, margin_top=12, valign=Gtk.Align.START, visible=not r)
        prompt.get_buffer().connect("changed", lambda b: hint.set_visible(b.get_char_count() == 0))
        box = Gtk.Overlay(child=Gtk.ScrolledWindow(child=prompt, min_content_height=110, max_content_height=260, propagate_natural_height=True),
                          css_classes=["card"], overflow=Gtk.Overflow.HIDDEN)
        box.add_overlay(hint)
        task.add(box)
        content.add(task)

        choices = Adw.PreferencesGroup()
        every = Adw.SwitchRow(title="Allow every tool", active=bool(r) and r["tools"] == "all",
                              subtitle="Off: it can only read and look things up. On: it can also run commands and write files, with "
                                       "nobody approving each step.")
        on = Adw.SwitchRow(title="On", active=not r or r["enabled"])
        choices.add(every)
        if r:
            choices.add(on)
        content.add(choices)
        if r:
            if r.get("lastResult"):
                last = Adw.PreferencesGroup(title="Last result")
                last.add(Adw.ActionRow(title=esc(r["lastResult"]), subtitle=_moment(r["lastRunAt"]), title_selectable=True))
                content.add(last)
            actions = Adw.PreferencesGroup()
            run = Adw.ButtonRow(title="Run now")
            run.connect("activated", lambda *_: dialog.call("routines.run", lambda _, e: dialog.on_error(e or f"{r['name']} started"), id=r["id"]))
            remove = Adw.ButtonRow(title="Delete…", css_classes=["destructive-action"])
            remove.connect("activated", lambda *_: ask(
                dialog, f"Delete “{r['name']}”?", "It will not run again. The conversations of its earlier runs stay.", "Delete",
                lambda: dialog.call("routines.delete", self.done, id=r["id"]), destructive=True))
            actions.add(run)
            actions.add(remove)
            content.add(actions)
        view.set_content(content)
        dialog.push_subpage(page)


class SecretsPage(ListPage):
    title = "Passwords and keys"
    method = "secrets.list"
    about = ("Passwords, tokens and keys the agent can use by name without ever seeing them. It asks you for one when a task needs "
             "it, or you can add one here.")
    empty = "Nothing saved yet"
    footer = ("Values are stored in your system keyring and never shown, here or to the agent. The description and login name are what "
              "the agent searches by, and it can read them. Each use is shown to you first, and confirmed with this computer's "
              "password, or fingerprint if you use one.")

    def show(self, entries, error):
        self._names = {e["name"] for e in entries or ()}
        super().show(entries, error)

    def row(self, s):
        details = s["note"] or "No description"
        return self.dialog.link(s["name"], details + (f"\nLogin: {s['login']}" if s["login"] else ""), lambda: self._edit(s))

    def actions(self):
        return self.dialog.link("Add a secret", "Save one yourself before the agent needs it", lambda: self._edit(None))

    def _edit(self, s):
        dialog = self.dialog

        def save():
            dialog.call("secrets.save", self.done, name=s["name"] if s else name.get_text(), new=not s, value=value.get_text(),
                        note=note.get_text(), login=login.get_text())
        page, view = dialog.subpage(s["name"] if s else "Add a secret", save)
        content = Adw.PreferencesPage()
        group = Adw.PreferencesGroup()
        name = Adw.EntryRow(title="Name, e.g. GitHub token")
        note = Adw.EntryRow(title="What it is for, e.g. GitHub account, github.com", text=s["note"] if s else "")
        login = Adw.EntryRow(title="Login name (optional)", text=s["login"] if s else "")
        value = Adw.PasswordEntryRow(title="New password or value" if s else "Password or value")
        for row in ((name,) if not s else ()) + (note, login, value):
            group.add(row)
        help_text = _label("Leave the value empty to keep the current one." if s else "", "caption", "dim-label", margin_top=8,
                           margin_start=6, margin_end=6)
        group.add(help_text)

        def named(*_):
            known = _name(name.get_text())
            help_text.set_text(f"{known} is already saved. Open it to change it." if known in self._names else
                               f"The agent will know it as {known}" if known else "")
        name.connect("changed", named)
        content.add(group)
        if s:
            actions = Adw.PreferencesGroup()
            remove = Adw.ButtonRow(title="Delete…", css_classes=["destructive-action"])
            remove.connect("activated", lambda *_: ask(
                dialog, f"Delete {s['name']}?", "The agent can no longer use it. If a task needs it again, it will ask you.", "Delete",
                lambda: dialog.call("secrets.delete", self.done, name=s["name"]), destructive=True))
            actions.add(remove)
            content.add(actions)
        view.set_content(content)
        dialog.push_subpage(page)


class AlarmsPage(ListPage):
    title = "Alarms and timers"
    method = "alarms.list"
    about = "They ring also when the app is closed, as long as the computer is on and awake. Ask the agent to set one."
    empty = "None set"

    def row(self, a):
        row = Adw.ActionRow(title=esc(a["title"]), subtitle=esc(a["when"]))
        button = items.icon_button("delete", "Remove", lambda: self.dialog.call("alarms.cancel", self.show, id=a["id"]))
        row.add_suffix(button)
        return row
