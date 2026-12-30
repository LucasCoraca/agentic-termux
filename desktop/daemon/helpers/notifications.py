"""Watches the notifications programs show and keeps the latest in a file in the runtime folder, which is memory,
not disk, and which only the user can read. Runs from login on while the user has it turned on in Settings.
Usage: notifications.py FILE"""
import json
import os
import subprocess
import sys
import time

KEEP = 200
RULES = ("type='method_call',interface='org.freedesktop.Notifications',member='Notify'",
         "type='method_return',sender='org.freedesktop.Notifications'",
         "type='signal',interface='org.freedesktop.Notifications',member='NotificationClosed'",
         "type='method_call',interface='org.gtk.Notifications'")
OWN = "com.agentic.Desktop"


def value(variant):
    return variant.get("data") if isinstance(variant, dict) else variant


class Seen:
    def __init__(self, path):
        self.path = path
        self.entries = []
        self.waiting = {}  # (sender, serial) of a Notify whose number is not known yet.

    def add(self, entry, key):
        """`key` is what a program uses to say that this one replaces an earlier one."""
        if entry["title"] or entry["text"]:
            self.entries = [e for e in self.entries if key is None or e["key"] != key][-KEEP + 1:]
            self.entries.append({**entry, "key": key, "time": int(time.time() * 1000), "showing": True})
            self.write()
            return self.entries[-1]

    def closed(self, key):
        for entry in self.entries:
            if entry["key"] == key:
                entry["showing"] = False
        self.write()

    def message(self, m):
        data = m.get("payload", {}).get("data", [])
        member = m.get("member")
        if m.get("type") == "method_call" and member == "Notify" and len(data) >= 8:
            app, replaces, _, title, text, _, hints = data[:7]
            name = value(hints.get("desktop-entry")) or ""
            if name == OWN or value(hints.get("transient")):
                return
            entry = {"app": app or name, "program": name, "title": title.strip(), "text": text.strip(),
                     "ongoing": value(hints.get("urgency")) == 0 and "value" in hints}
            added = self.add(entry, str(replaces) if replaces else None)
            if added:
                self.waiting[(m.get("sender"), m.get("cookie"))] = added
        elif m.get("type") == "method_return" and data and isinstance(data[0], int):
            entry = self.waiting.pop((m.get("destination"), m.get("reply_cookie")), None)
            if entry:
                entry["key"] = str(data[0])
                self.write()
        elif member == "NotificationClosed" and data:
            self.closed(str(data[0]))
        elif member == "AddNotification" and len(data) >= 3 and data[0] != OWN:
            hints = data[2]
            self.add({"app": data[0], "program": data[0], "title": str(value(hints.get("title")) or "").strip(),
                      "text": str(value(hints.get("body")) or "").strip(), "ongoing": False}, f"{data[0]}/{data[1]}")
        elif member == "RemoveNotification" and len(data) >= 2:
            self.closed(f"{data[0]}/{data[1]}")

    def write(self):
        temporary = self.path + ".tmp"
        with open(os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as out:
            json.dump(self.entries, out)
        os.replace(temporary, self.path)


def main():
    path = sys.argv[1]
    os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
    seen = Seen(path)
    seen.write()
    command = ["busctl", "--user", "--json=short", *("--match=" + rule for rule in RULES), "monitor"]
    monitor = subprocess.Popen(command, stdout=subprocess.PIPE, text=True)
    try:
        for line in monitor.stdout:
            try:
                seen.message(json.loads(line))
            except (ValueError, KeyError, AttributeError, TypeError):
                pass  # Not one of the messages asked for.
    finally:
        monitor.terminate()
        os.unlink(path)
    return monitor.wait()


if __name__ == "__main__":
    sys.exit(main())
