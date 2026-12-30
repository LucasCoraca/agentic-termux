"""Pictures of the real window in different states, drawn off screen. Usage: screens.py FOLDER [light|dark]"""
import os
import signal
import subprocess
import sys
import time
from pathlib import Path

from harness import Client, Daemon


def offscreen():
    """A display that no one sees: GNOME's compositor with a virtual monitor, its own home and its own bus."""
    env = {k: v for k, v in os.environ.items() if k not in ("WAYLAND_DISPLAY", "DISPLAY", "DBUS_SESSION_BUS_ADDRESS", "XDG_SESSION_ID")}
    server = subprocess.Popen(["dbus-run-session", "--", "sh", "-c", 'echo "$DBUS_SESSION_BUS_ADDRESS" > "$XDG_RUNTIME_DIR/bus-address"; exec "$@"',
                               "sh", "gnome-shell", "--headless", "--no-x11", "--wayland-display=agent-test",
                               "--virtual-monitor=1600x1000"], env=env, start_new_session=True,
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    socket = Path(os.environ["XDG_RUNTIME_DIR"], "agent-test")
    end = time.monotonic() + 20
    while not socket.exists():
        if time.monotonic() > end or server.poll() is not None:
            stop(server)
            raise RuntimeError("no display")
        time.sleep(0.05)
    os.environ.update(GDK_BACKEND="wayland", WAYLAND_DISPLAY="agent-test", GSETTINGS_BACKEND="memory",
                      ADW_DISABLE_PORTAL="1", GTK_A11Y="none")
    os.environ.pop("DBUS_SESSION_BUS_ADDRESS", None)
    return server


class Keyboard:
    """Real key presses, from the compositor itself."""

    def __init__(self):
        from gi.repository import Gio
        address = Path(os.environ["XDG_RUNTIME_DIR"], "bus-address").read_text().strip()
        self.bus = Gio.DBusConnection.new_for_address_sync(
            address, Gio.DBusConnectionFlags.AUTHENTICATION_CLIENT | Gio.DBusConnectionFlags.MESSAGE_BUS_CONNECTION, None, None)
        self.path = self._call("/org/gnome/Mutter/RemoteDesktop", "", "CreateSession")[0]
        self._call(self.path, ".Session", "Start")

    def _call(self, path, interface, method, args=None):
        name = "org.gnome.Mutter.RemoteDesktop"
        return self.bus.call_sync(name, path, name + interface, method, args, None, 0, 5000, None).unpack()

    def press(self, *keys):
        """Names such as "Shift_L", "Return" or "a": held in this order, then let go."""
        from gi.repository import Gdk, GLib
        for down, names in ((True, keys), (False, reversed(keys))):
            for name in names:
                self._call(self.path, ".Session", "NotifyKeyboardKeysym", GLib.Variant("(ub)", (Gdk.keyval_from_name(name), down)))


def stop(server):
    try:
        os.killpg(server.pid, signal.SIGTERM)  # Its own group, made above.
    except ProcessLookupError:
        pass
    server.wait()


class Screen:
    def __init__(self):
        from agentic.app import App
        from gi.repository import Gio, GLib
        self.GLib = GLib
        self.app = App()
        self.app.set_flags(self.app.get_flags() | Gio.ApplicationFlags.NON_UNIQUE)
        self.app.register()
        self.app.activate()
        self.window = self.app.window
        self.until(lambda: self.window._settings)

    def until(self, done, timeout=15):
        end = time.monotonic() + timeout
        context = self.GLib.MainContext.default()
        while not done():
            if time.monotonic() > end:
                raise TimeoutError
            if not context.iteration(False):
                time.sleep(0.002)

    def wait(self, seconds):
        end = time.monotonic() + seconds
        self.until(lambda: time.monotonic() > end, seconds + 1)

    def save(self, path):
        from gi.repository import Graphene, Gtk
        self.wait(0.5)
        paintable = Gtk.WidgetPaintable.new(self.window)
        w, h = paintable.get_intrinsic_width(), paintable.get_intrinsic_height()
        snapshot = Gtk.Snapshot()
        snapshot.scale(1.5, 1.5)
        paintable.snapshot(snapshot, w, h)
        node = snapshot.to_node()
        texture = self.window.get_native().get_renderer().render_texture(node, Graphene.Rect().init(0, 0, w * 1.5, h * 1.5))
        texture.save_to_png(str(path))


def main():
    out = Path(sys.argv[1])
    out.mkdir(parents=True, exist_ok=True)
    dark = sys.argv[2:] == ["dark"]
    d = Daemon(delay=0.004)
    server = offscreen()  # After the daemon: it looks for its socket in the runtime folder set there.
    try:
        c = Client()
        d.configure(c)
        c.ask("provider.models", provider=c.ask("hello")["settings"]["active"])
        for text in ("Rename the photos by date", "Previsão do tempo"):
            c.run(c.new(d.work), text)
        s = Screen()
        from gi.repository import Adw
        Adw.StyleManager.get_default().set_color_scheme(Adw.ColorScheme.FORCE_DARK if dark else Adw.ColorScheme.FORCE_LIGHT)
        w = s.window
        name = "dark" if dark else "light"
        s.save(out / f"{name}-1-empty.png")
        w._folder = str(d.work)
        w._mode = "free"
        d.llm.RequestHandlerClass.delay = 0.05
        w.composer.set("Check this computer: distribution, free storage and uptime. Put it in a short table.")
        w.composer._pressed()
        s.until(lambda: w.chat.items and w.chat.items[-1].get("reasoning"))
        s.wait(0.3)
        s.save(out / f"{name}-2-thinking.png")
        d.llm.RequestHandlerClass.delay = 0.004
        s.until(lambda: w._running is False and w.chat.items[-1].get("content"))
        s.save(out / f"{name}-3-answer.png")
        w.chat._views[2].toggle()
        w.chat._views[1]._thought.toggle()
        s.wait(0.3)
        w.chat._follow = False
        w.chat._adjustment.set_value(0)
        s.save(out / f"{name}-4-open.png")
        w._toggle_mode()
        w.composer.set("RUN chmod +x backup_home.sh && bash -n backup_home.sh && echo \"syntax OK\"")
        w.composer._pressed()
        s.until(lambda: w.composer._question)
        s.save(out / f"{name}-5-permission.png")
        w.composer._answer("deny")
        s.until(lambda: not w._running)
        w.show_settings()
        s.save(out / f"{name}-6-settings.png")
        w._dialog.force_close()
        w.set_default_size(400, 760)
        s.save(out / f"{name}-7-narrow.png")
    finally:
        d.close()
        stop(server)


if __name__ == "__main__":
    main()
