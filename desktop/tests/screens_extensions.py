"""Pictures of the pages for plugins, MCP servers and skills. Usage: screens_extensions.py FOLDER [dark]"""
import sys
from pathlib import Path

from harness import Client, Daemon
from screens import Screen, offscreen, stop
from test_extensions import SERVER


def main():
    out = Path(sys.argv[1])
    out.mkdir(parents=True, exist_ok=True)
    d = Daemon()
    server = offscreen()
    try:
        c = Client()
        d.configure(c)
        (d.home / "server.py").write_text(SERVER)
        c.ask("mcp.add", name="greeter", target=f"python3 {d.home}/server.py")
        c.ask("mcp.add", name="broken", target="no-such-program --flag")
        c.ask("skill.create", name="Release notes", description="Writing release notes from the git history")
        s = Screen()
        from gi.repository import Adw, Gtk
        from agentic import extensions
        Adw.StyleManager.get_default().set_color_scheme(Adw.ColorScheme.FORCE_DARK if "dark" in sys.argv else Adw.ColorScheme.FORCE_LIGHT)
        s.window.show_settings()
        dialog = s.window._dialog
        s.wait(0.5)
        def scrolls(w):
            if isinstance(w, Gtk.ScrolledWindow):
                yield w
            child = w.get_first_child()
            while child:
                yield from scrolls(child)
                child = child.get_next_sibling()
        for w in scrolls(dialog):
            w.get_vadjustment().set_value(500)
        s.save(out / "settings.png")
        page = extensions.PluginsPage(dialog, lambda: None)
        s.until(lambda: page._data)
        s.wait(2)
        s.save(out / "plugins.png")
        if page._data["available"]:
            p = page._data["available"][0]
            page._confirm(p["repo"], p["id"], False)
            s.wait(2)
            s.save(out / "plugin-confirm.png")
            dialog.get_root().get_visible_dialog().force_close()
            s.wait(0.5)
        dialog.pop_subpage()
        s.wait(0.5)
        extensions.McpPage(dialog, lambda: None)
        s.wait(1)
        s.save(out / "mcp.png")
        dialog.pop_subpage()
        s.wait(0.5)
        extensions.SkillsPage(dialog, lambda: None)
        s.save(out / "skills.png")
    finally:
        d.close()
        stop(server)


if __name__ == "__main__":
    main()
