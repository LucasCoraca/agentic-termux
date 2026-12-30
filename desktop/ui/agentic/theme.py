"""Fonts, icons and the light and dark colors, taken from the Android app."""
from pathlib import Path

from gi.repository import Adw, Gdk, Gtk, PangoCairo

DATA = Path(__file__).resolve().parents[1] / "data"

LIGHT = {
    "bg": "#FFFFFF", "bg-clear": "rgba(255,255,255,0)", "weak": "#FAFAFA", "code": "#FAFAFA", "bubble": "#F2F2F2",
    "strong": "#EEEEEE", "text": "#161616", "body": "#242424", "text2": "#5C5C5C", "text3": "#6E6E6E",
    "border": "#E6E6E6", "border-strong": "#CCCCCC", "accent": "#242424", "on-accent": "#FFFFFF", "link": "#3A5BF6",
    "error": "#B82D35", "success": "#17813E", "warning": "#FF9500", "floating": "#FFFFFF", "selected": "rgba(22,22,22,.07)",
    "hover": "rgba(0,0,0,.05)", "press": "rgba(0,0,0,.10)", "result": "rgba(242,242,242,.6)",
    "selection": "#3B5CF6", "focus": "#7698FD",
    "success": "#17813E", "series1": "#257DE0", "series2": "#F47230", "series3": "#00B894", "series4": "#F2A600",
    "series5": "#EE7FAC", "series6": "#008A17", "series7": "#6A4CE2", "series8": "#EC4647",
}
DARK = {
    "bg": "#161616", "bg-clear": "rgba(22,22,22,0)", "weak": "#101010", "code": "#1C1C1C", "bubble": "#2E2E2E",
    "strong": "#3A3A3A", "text": "#EDEDED", "body": "#DDDDDD", "text2": "#AEAEAE", "text3": "#8A8A8A",
    "border": "#2D2D2D", "border-strong": "#454545", "accent": "#DBDBDB", "on-accent": "#111114", "link": "#A2BCFF",
    "error": "#F17471", "success": "#6BD586", "warning": "#FF9F0A", "floating": "#222222", "selected": "rgba(237,237,237,.10)",
    "hover": "rgba(255,255,255,.07)", "press": "rgba(255,255,255,.12)", "result": "rgba(46,46,46,.6)",
    "selection": "#3B5CF6", "focus": "#7698FD",
    "success": "#6BD586", "series1": "#338CED", "series2": "#E76624", "series3": "#00A888", "series4": "#D28E05",
    "series5": "#E24D8B", "series6": "#0AAC23", "series7": "#9887EF", "series8": "#EB6263",
}
# libadwaita's own dialogs and menus in the same colors.
ADWAITA = {
    "window-bg-color": "bg", "window-fg-color": "text", "view-bg-color": "bg", "view-fg-color": "text",
    "dialog-bg-color": "weak", "dialog-fg-color": "text", "popover-bg-color": "floating", "popover-fg-color": "text",
    "card-bg-color": "floating", "card-fg-color": "text", "headerbar-bg-color": "weak", "headerbar-fg-color": "text",
    "accent-bg-color": "accent", "accent-fg-color": "on-accent", "accent-color": "link",
}

_colors = Gtk.CssProvider()


def colors():
    return DARK if Adw.StyleManager.get_default().get_dark() else LIGHT


def install():
    fonts = PangoCairo.FontMap.get_default()
    for file in (DATA / "fonts").glob("*.ttf"):
        fonts.add_font_file(str(file))
    display = Gdk.Display.get_default()
    Gtk.IconTheme.get_for_display(display).add_search_path(str(DATA / "icons"))
    style = Gtk.CssProvider()
    style.load_from_path(str(DATA / "style.css"))
    for provider in (_colors, style):
        Gtk.StyleContext.add_provider_for_display(display, provider, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)
    _apply()
    Adw.StyleManager.get_default().connect("notify::dark", lambda *_: _apply())


def _apply():
    palette = colors()
    values = [f"--{name}: {value};" for name, value in palette.items()]
    values += [f"--{name}: {palette[ours]};" for name, ours in ADWAITA.items()]
    _colors.load_from_string(":root { " + " ".join(values) + " }")
