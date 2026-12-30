"""Shows notifications, and stays while they do: the desktop takes them away when their sender ends, and a click has to
reach someone, also after the background process ended. One process for all of them; a second one hands its request
over. (Ubuntu does not let `notify-send` hear about clicks.)

One JSON request on standard input: {title, text, icon, conversation, launcher}, or {dismiss: conversation}. Prints a
line when it is done."""
import json
import os
import subprocess
import sys

import gi

gi.require_version("Gio", "2.0")
from gi.repository import Gio, GLib  # noqa: E402

NAME = "com.agentic.Desktop.Notifier"
PATH = "/com/agentic/Desktop/Notifier"
SERVER = ("org.freedesktop.Notifications", "/org/freedesktop/Notifications", "org.freedesktop.Notifications")
INTERFACE = f"<node><interface name='{NAME}'><method name='Handle'><arg type='s' direction='in'/></method></interface></node>"
APP = "com.agentic.Desktop"


class Shown:
    """Notifications of this process: id -> function(action) for a click, called with None when it goes away."""

    def __init__(self):
        self.bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
        self.waiting = {}
        for signal in ("ActionInvoked", "NotificationClosed"):
            self.bus.signal_subscribe(SERVER[0], SERVER[2], signal, SERVER[1], None, Gio.DBusSignalFlags.NONE, self._signal)

    def call(self, method, args):
        return self.bus.call_sync(*SERVER, method, args, None, Gio.DBusCallFlags.NONE, 10_000, None).unpack()

    def show(self, title, text, actions, done, icon="", replaces=0, urgent=False):
        """`actions` is a flat list: key, label, key, label. "default" is a click on the notification."""
        hints = {"desktop-entry": GLib.Variant("s", APP), "urgency": GLib.Variant("y", 2 if urgent else 1)}
        number = self.call("Notify", GLib.Variant("(susssasa{sv}i)", (
            "Agent", replaces, icon, title, GLib.markup_escape_text(text), actions, hints, -1)))[0]
        self.waiting[number] = done
        return number

    def close(self, number):
        self.call("CloseNotification", GLib.Variant("(u)", (number,)))

    def _signal(self, _, __, ___, ____, signal, parameters):
        number, what = parameters.unpack()
        if number in self.waiting:
            if signal == "ActionInvoked":
                self.waiting[number](what)
            else:
                self.waiting.pop(number)(None)


class Notifier:
    def __init__(self, loop):
        self.shown = Shown()
        self.loop = loop
        self.numbers = {}  # conversation -> its notification: a newer one takes its place.

    def handle(self, request):
        if "dismiss" in request:
            number = self.numbers.get(request["dismiss"])
            if number:
                self.shown.close(number)
            return
        conversation, launcher = request.get("conversation"), request.get("launcher")

        def done(action):
            if action == "default" and launcher:
                subprocess.Popen([launcher, "--conversation", conversation], start_new_session=True, stdin=subprocess.DEVNULL,
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            elif action is None:
                self.numbers.pop(conversation, None)
                self.end_if_idle()
        actions = ["default", "Open"] if conversation and launcher else []
        number = self.shown.show(request["title"], request.get("text", ""), actions, done, request.get("icon", ""),
                                 self.numbers.get(conversation, 0))
        if conversation:
            self.numbers[conversation] = number

    def end_if_idle(self):
        if not self.shown.waiting:
            self.loop.quit()


def main():
    request = json.load(sys.stdin)
    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)

    def dbus(method, args):
        return bus.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", method, args, None,
                             Gio.DBusCallFlags.NONE, 10_000, None).unpack()[0]
    loop = GLib.MainLoop()
    notifier = Notifier(loop)

    def call(_, __, ___, ____, _____, args, invocation):
        try:
            notifier.handle(json.loads(args.unpack()[0]))
            invocation.return_value(None)
        except GLib.Error as e:
            invocation.return_gerror(e)
    bus.register_object(PATH, Gio.DBusNodeInfo.new_for_xml(INTERFACE).interfaces[0], call, None, None)
    for _ in range(5):
        if dbus("RequestName", GLib.Variant("(su)", (NAME, 4))) == 1:  # 4: do not wait in line; 1: it is ours.
            notifier.handle(request)
            break
        try:
            bus.call_sync(NAME, PATH, NAME, "Handle", GLib.Variant("(s)", (json.dumps(request),)), None,
                          Gio.DBusCallFlags.NO_AUTO_START, 10_000, None)
            print("ok", flush=True)
            return
        except GLib.Error as e:
            if not (e.matches(Gio.dbus_error_quark(), Gio.DBusError.SERVICE_UNKNOWN) or e.matches(Gio.dbus_error_quark(), Gio.DBusError.NO_REPLY)
                    or e.matches(Gio.dbus_error_quark(), Gio.DBusError.NAME_HAS_NO_OWNER)):
                raise
            # It ended just now.
    print("ok", flush=True)
    os.dup2(os.open(os.devnull, os.O_WRONLY), 1)
    if notifier.shown.waiting:
        loop.run()


if __name__ == "__main__":
    main()
