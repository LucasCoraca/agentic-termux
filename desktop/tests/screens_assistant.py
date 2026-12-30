"""Pictures of routines, passwords and what the agent may see. Usage: screens_assistant.py FOLDER [dark]"""
import json
import os
import sys
from pathlib import Path

from harness import Client, Daemon
from screens import Screen, offscreen, stop
from session import Session


def pam(folder, password):
    """Sign-in rules that take this password."""
    folder.mkdir()
    (folder / "right").write_text(f'#!/bin/sh\nread -r given\n[ "$given" = "{password}" ]\n')
    (folder / "right").chmod(0o755)
    (folder / "polkit-1").write_text(f"auth sufficient pam_exec.so quiet expose_authtok {folder}/right\nauth required pam_deny.so\n")
    os.environ["AGENTIC_PAM_DIR"] = str(folder)


def find(widget, kind, text=""):
    """Every widget of a kind that is on screen, with this in its label or title."""
    label = next((getattr(widget, m)() or "" for m in ("get_label", "get_title") if hasattr(widget, m)), "")
    if isinstance(widget, kind) and widget.get_mapped() and text in label:
        yield widget
    child = widget.get_first_child()
    while child:
        yield from find(child, kind, text)
        child = child.get_next_sibling()


def main():
    out = Path(sys.argv[1])
    out.mkdir(parents=True, exist_ok=True)
    d = Daemon()
    session = Session(d, keyring=True)
    server = None
    try:
        pam(d.home / "pam", "open sesame")
        c = Client()
        d.configure(c)
        c.ask("routines.save", name="Morning briefing", prompt="Look up today's weather in Lisbon, read my calendar and tell me what to "
              "prepare for.", schedule="weekdays at 7:30")
        c.ask("routines.save", name="Disk check", prompt="Tell me when less than 20 GB are free.", schedule="every 6h", allTools=True)
        c.ask("routines.save", name="Backup reminder", prompt="Remind me to plug in the backup disk.", schedule="every friday at 18:00", enabled=False)
        briefing = c.ask("routines.list")[0]["id"]
        c.ask("routines.run", id=briefing)
        session.until(lambda: next(r for r in c.ask("routines.list") if r["id"] == briefing)["lastStatus"] == "ok")
        c.ask("secrets.save", name="GITHUB_TOKEN", value="abcdef", note="GitHub, github.com", login="lucas", new=True)
        c.ask("secrets.save", name="SERVER", value="abcdef", note="Home server, ssh", login="", new=True)
        c.ask("desktop.access", calendar=True)
        server = offscreen()
        s = Screen()
        from agentic import assistant
        from gi.repository import Adw, Gtk
        Adw.StyleManager.get_default().set_color_scheme(Adw.ColorScheme.FORCE_DARK if "dark" in sys.argv else Adw.ColorScheme.FORCE_LIGHT)
        w = s.window
        w._folder, w._mode = str(d.work), "free"

        def question(name, tool, /, **args):
            w.composer.set(f"TOOL {tool} {json.dumps(args)}")
            w.composer._pressed()
            s.until(lambda: w.composer._question)
            s.save(out / f"{name}.png")

        def over():
            s.until(lambda: not w._running and not w.composer._question)
        question("ask-secret", "secrets", action="request", name="mail password", description="E-mail account, mail.example.com",
                 reason="To send the invoice you asked for", login=True)
        w.composer._answer("deny")
        over()
        question("use-secret", "shell", command='curl -H "Authorization: token {{secret:GITHUB_TOKEN}}" https://api.github.com/user/repos')
        next(find(w, Gtk.Button, "Allow once")).emit("clicked")
        s.until(lambda: list(find(w.composer, Gtk.PasswordEntry)))
        s.save(out / "use-secret-password.png")
        entry = next(find(w.composer, Gtk.PasswordEntry))
        entry.set_text("wrong")
        entry.emit("activate")
        s.until(lambda: list(find(w.composer, Gtk.Label, "not right")) and entry.get_sensitive(), 20)
        s.save(out / "use-secret-wrong.png")
        w.composer._answer("deny")
        over()
        question("ask-routine", "routines", action="create", name="Umbrella", schedule="daily at 7am",
                 prompt="Look up today's weather in Lisbon and tell me if an umbrella is needed.")
        w.composer._answer("deny")
        over()
        w.show_settings()
        dialog = w._dialog
        s.wait(0.5)
        for scroll in find(dialog, Gtk.ScrolledWindow):
            scroll.get_vadjustment().set_value(620)
        s.save(out / "settings.png")
        page = assistant.RoutinesPage(dialog)
        s.wait(0.6)
        s.save(out / "routines.png")
        page._edit(next(r for r in c.ask("routines.list") if r["id"] == briefing))
        s.save(out / "routine.png")
        dialog.pop_subpage()
        s.wait(0.5)
        page._edit(None)
        s.save(out / "routine-new.png")
        dialog.pop_subpage()
        dialog.pop_subpage()
        s.wait(0.5)
        page = assistant.SecretsPage(dialog)
        s.wait(0.6)
        s.save(out / "secrets.png")
        page._edit(None)
        s.save(out / "secret-new.png")
    finally:
        session.close()
        d.close()
        if server:
            stop(server)


if __name__ == "__main__":
    main()
