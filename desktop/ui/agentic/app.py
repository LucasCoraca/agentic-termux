"""Starts the app, or brings up the window of the one already open."""
import sys
import threading

from gi.repository import Adw, Gio, GLib, Gtk

from . import theme
from .client import Client, installed_build


class App(Adw.Application):
    def __init__(self):
        super().__init__(application_id="com.agentic.Desktop", flags=Gio.ApplicationFlags.HANDLES_COMMAND_LINE)
        self._replacing, self._waiting = False, None
        self.add_main_option("conversation", 0, GLib.OptionFlags.NONE, GLib.OptionArg.STRING, "Open this conversation", "ID")
        self.window = None
        self._client = None
        self._wanted = None
        self._ready = False

    def do_startup(self):
        Adw.Application.do_startup(self)
        theme.install()
        Gtk.Window.set_default_icon_name("com.agentic.Desktop")
        quit_action = Gio.SimpleAction.new("quit", None)
        quit_action.connect("activate", lambda *_: self.quit())
        self.add_action(quit_action)
        self.set_accels_for_action("app.quit", ["<Ctrl>q"])

    def do_command_line(self, command_line):
        value = command_line.get_options_dict().lookup_value("conversation", GLib.VariantType("s"))
        self._wanted = value.get_string() if value else None
        self.activate()
        return 0

    def do_activate(self):
        if not self.window:
            from .window import Window
            self._client = Client(lambda f, *a: GLib.idle_add(self._run, f, *a), lambda e: self.window and self.window.on_event(e), self._lost)
            self.window = Window(self, self._client)
            self.window.connect("close-request", self._closed)
            self._connect()
        self.window.present()
        if self._ready:
            self._open_wanted()

    @staticmethod
    def _run(function, *args):
        function(*args)
        return GLib.SOURCE_REMOVE

    def _closed(self, *_):
        # The daemon goes on with what it is doing.
        self.window = None
        self._client.close()
        return False

    def _connect(self):
        def work():
            try:
                self._client.connect()
                self._client.call("hello", self._hello)
            except (OSError, RuntimeError) as e:
                GLib.idle_add(self._run, self._no_daemon, str(e))
        threading.Thread(target=work, daemon=True).start()

    def _outdated(self, hello):
        """An update was built while the previous background process was still there: it is replaced."""
        if self._replacing or hello.get("build") == installed_build():
            return False

        def replace():
            self._replacing = True
            if self._waiting:
                self._waiting.force_close()
                self._waiting = None
            self._client.end_daemon()

        def look():
            if self.window and not self._replacing:
                self._client.call("hello", self._hello)
            return GLib.SOURCE_REMOVE
        if not any(c.get("running") for c in hello["conversations"]):
            replace()
            return True
        if not self._waiting:
            self._waiting = Adw.AlertDialog(heading="The agent was updated", body="It is still working on something with the previous "
                                            "version. The new one starts when that is finished. Restarting now stops it.")
            self._waiting.set_can_close(False)
            self._waiting.add_response("now", "Restart now")
            self._waiting.connect("response", lambda *_: self._replacing or replace())
            self._waiting.present(self.window)
        GLib.timeout_add_seconds(2, look)
        return True

    def _hello(self, hello, error):
        if self.window and hello and not self._outdated(hello):
            self._replacing, self._waiting = False, None
            self._ready = True
            self.window.connected(hello)
            self._open_wanted()

    def _open_wanted(self):
        if self._wanted:
            self.window.open(self._wanted)
            self._wanted = None

    def _no_daemon(self, text):
        if self.window:
            dialog = Adw.AlertDialog(heading="The agent could not start", body=text)
            dialog.add_response("close", "Close")
            dialog.present(self.window)

    def _lost(self):
        if self.window:
            if not self._replacing:
                self.window.toast("The background process ended; starting it again")
            self._connect()


def main():
    return App().run(sys.argv)
