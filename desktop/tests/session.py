"""A desktop session no one sees: its own bus, keyring, calendars, notifications and systemd, in the throwaway home
of `harness.Daemon`. Run as a program it is the part that shows notifications."""
import json
import os
import subprocess
import sys
import time
import warnings
from pathlib import Path

NOTIFICATIONS = """<node><interface name='org.freedesktop.Notifications'>
<method name='Notify'><arg type='s' direction='in'/><arg type='u' direction='in'/><arg type='s' direction='in'/><arg type='s' direction='in'/>
<arg type='s' direction='in'/><arg type='as' direction='in'/><arg type='a{sv}' direction='in'/><arg type='i' direction='in'/>
<arg type='u' direction='out'/></method>
<method name='CloseNotification'><arg type='u' direction='in'/></method>
<method name='GetCapabilities'><arg type='as' direction='out'/></method>
<method name='GetServerInformation'><arg type='s' direction='out'/><arg type='s' direction='out'/><arg type='s' direction='out'/>
<arg type='s' direction='out'/></method>
<method name='Click'><arg type='u' direction='in'/><arg type='s' direction='in'/></method>
<signal name='NotificationClosed'><arg type='u'/><arg type='u'/></signal>
<signal name='ActionInvoked'><arg type='u'/><arg type='s'/></signal>
</interface></node>"""


class Session:
    def __init__(self, d, keyring=True):
        self.d = d
        self.shown_file = d.home / "shown.jsonl"
        self.systemctl_log = d.home / "systemctl.log"
        self.units = d.home / ".config/systemd/user"
        fake = d.home / "systemctl"
        fake.write_text(f'#!/bin/sh\necho "$@" >> "{self.systemctl_log}"\n[ ! -e "{d.home}/no-systemd" ]\n')
        fake.chmod(0o755)
        os.environ["AGENTIC_SYSTEMCTL"] = str(fake)
        env = {k: v for k, v in os.environ.items() if k not in ("DISPLAY", "WAYLAND_DISPLAY")}
        quiet = {"stdout": subprocess.DEVNULL, "stderr": subprocess.DEVNULL}
        self.processes = [subprocess.Popen(["dbus-daemon", "--session", "--nofork", "--nopidfile", "--print-address", "--address=unix:tmpdir=/tmp"],
                                           env=env, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)]
        address = self.processes[0].stdout.readline().strip()  # In /tmp, where AppArmor lets notify-send go.
        env["DBUS_SESSION_BUS_ADDRESS"] = os.environ["DBUS_SESSION_BUS_ADDRESS"] = address
        if keyring:
            p = subprocess.Popen(["gnome-keyring-daemon", "--foreground", "--unlock", "--components=secrets"], env=env,
                                 stdin=subprocess.PIPE, **quiet)
            p.stdin.write(b"test")
            p.stdin.close()
            self.processes.append(p)
        self.processes.append(subprocess.Popen([sys.executable, __file__, str(self.shown_file)], env=env))
        self.until(self.shown_file.exists)
        if keyring:
            self.until(lambda: "org.freedesktop.secrets" in self.bus("org.freedesktop.DBus", "/", "org.freedesktop.DBus.ListNames"))

    @staticmethod
    def until(done, timeout=15):
        end = time.monotonic() + timeout
        while not done():
            if time.monotonic() > end:
                raise TimeoutError
            time.sleep(0.03)

    @staticmethod
    def bus(name, path, method, *args):
        return subprocess.run(["gdbus", "call", "--session", "--dest", name, "--object-path", path, "--method", method, *args],
                              capture_output=True, text=True).stdout

    def shown(self):
        return [json.loads(line) for line in self.shown_file.read_text().splitlines()]

    def systemctl(self):
        return self.systemctl_log.read_text().splitlines() if self.systemctl_log.exists() else []

    def close(self):
        for p in reversed(self.processes):
            p.terminate()
        for p in self.processes:
            p.wait()
        for name in ("DBUS_SESSION_BUS_ADDRESS", "AGENTIC_SYSTEMCTL"):
            os.environ.pop(name, None)


def main(path):
    warnings.simplefilter("ignore")
    from gi.repository import Gio, GLib
    bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
    last = [0]

    def write(entry):
        with open(path, "a") as out:
            out.write(json.dumps(entry) + "\n")

    def signal(name, *args):
        bus.emit_signal(None, "/org/freedesktop/Notifications", "org.freedesktop.Notifications", name,
                        GLib.Variant("(us)" if name == "ActionInvoked" else "(uu)", args))

    def call(connection, sender, _, interface, method, args, invocation):
        a = args.unpack()
        if method == "Notify":
            last[0] = a[1] or last[0] + 1
            write({"id": last[0], "app": a[0], "title": a[3], "text": a[4], "actions": a[5]})
            invocation.return_value(GLib.Variant("(u)", (last[0],)))
        elif method == "CloseNotification":
            write({"closed": a[0]})
            invocation.return_value(None)
            signal("NotificationClosed", a[0], 3)
        elif method == "Click":
            invocation.return_value(None)
            signal("ActionInvoked", *a)
            signal("NotificationClosed", a[0], 2)
        elif method == "GetCapabilities":
            invocation.return_value(GLib.Variant("(as)", (["actions", "body", "body-markup"],)))
        else:
            invocation.return_value(GLib.Variant("(ssss)", ("test", "test", "1", "1.2")))
    bus.register_object("/org/freedesktop/Notifications", Gio.DBusNodeInfo.new_for_xml(NOTIFICATIONS).interfaces[0], call, None, None)
    Gio.bus_own_name_on_connection(bus, "org.freedesktop.Notifications", Gio.BusNameOwnerFlags.NONE, lambda *_: open(path, "a").close(), None)
    GLib.MainLoop().run()


if __name__ == "__main__":
    main(sys.argv[1])
