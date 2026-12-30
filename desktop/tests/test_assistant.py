"""Routines, secrets, calendar, notifications and alarms, in a session of their own."""
import datetime
import json
import os
import subprocess
import sys
import time
import unittest

import mock_llm
from harness import ROOT, Client, Daemon
from session import Session

VALUE = "s3cr3t'$HOME \"x\" ü"


class SessionCase(unittest.TestCase):
    keyring = False

    @classmethod
    def setUpClass(cls):
        cls.d = Daemon()
        cls.s = Session(cls.d, cls.keyring)
        try:
            cls.c = Client()
            cls.d.configure(cls.c)
        except BaseException:
            cls.tearDownClass()
            raise

    @classmethod
    def tearDownClass(cls):
        cls.s.close()
        cls.d.close()

    def tool(self, name, mode="free", **args):
        """The result of one tool call."""
        items = self.c.run(self.c.new(self.d.work, mode), f"TOOL {name} {json.dumps(args)}")
        return next(i for i in items if i["type"] == "tool")["result"]

    def restart(self):
        self.d.kill()
        self.c.client.close()
        type(self).c = Client()
        for header in self.c.ask("hello")["conversations"]:
            self.c.items[header["id"]] = self.c.ask("conversation.open", conversation=header["id"])["items"]

    def titles(self):
        return [n["title"] for n in self.s.shown() if "title" in n]


class RoutinesTest(SessionCase):
    def routine(self, name, prompt="Look outside", schedule="daily at 7am", **more):
        return self.c.ask("routines.save", name=name, prompt=prompt, schedule=schedule, **more)

    def get(self, routine):
        return next((r for r in self.c.ask("routines.list") if r["id"] == routine), None)

    def run_now(self, routine):
        before = self.get(routine)["lastRunAt"]
        self.c.ask("routines.run", id=routine)
        self.s.until(lambda: self.get(routine)["lastRunAt"] > before and self.get(routine)["lastStatus"] != "running")
        return self.get(routine)

    def test_wakes_through_systemd(self):
        for other in self.c.ask("routines.list"):
            self.c.ask("routines.delete", id=other["id"])
        r = self.routine("Clock", schedule="2099-01-02 03:04")
        early = self.routine("Earlier", schedule="2098-01-02 03:04")
        timer = self.s.units / "agentic-routines.timer"
        self.s.until(lambda: timer.exists() and "OnCalendar=2098-01-02 03:04:00" in timer.read_text())
        self.assertIn("Persistent=true", timer.read_text())
        service = (self.s.units / "agentic-routines.service").read_text()
        self.assertIn(f'ExecStart="{ROOT}/bin/agentic-daemon"', service)
        self.s.until(lambda: any("enable agentic-routines.timer" in line for line in self.s.systemctl()))
        self.c.ask("routines.delete", id=early)
        self.s.until(lambda: "2099" in timer.read_text())
        self.c.ask("routines.save", id=r, name="Clock", prompt="x", schedule="2099-01-02 03:04", enabled=False)
        for other in self.c.ask("routines.list"):
            self.c.ask("routines.delete", id=other["id"])
        self.s.until(lambda: not timer.exists())
        self.assertFalse((self.s.units / "agentic-routines.service").exists())

    def test_result_is_a_notification(self):
        r = self.run_now(self.routine("Umbrella"))
        self.assertEqual(r["lastStatus"], "ok")
        self.s.until(lambda: "Umbrella" in self.titles())
        self.assertIn("no umbrella", next(n for n in self.s.shown() if n.get("title") == "Umbrella")["text"])
        opened = self.c.ask("conversation.open", conversation=r["conversations"][-1])
        self.assertEqual((opened["title"], opened["items"][0]["content"]), ("Umbrella", "Look outside"))
        sent = mock_llm.Handler.requests[-1]
        self.assertIn('This is your routine "Umbrella"', sent["messages"][0]["content"])
        names = {t["function"]["name"] for t in sent["tools"]}
        self.assertFalse(names & {"alarm", "secrets", "memory", "routines", "skill_manage"})
        for _ in range(3):
            r = self.run_now(r["id"])
        self.assertEqual(len(r["conversations"]), 3)
        self.assertEqual(sum(h["title"] == "Umbrella" for h in self.c.ask("hello")["conversations"]), 3)

    def test_silent_leaves_nothing(self):
        r = self.run_now(self.routine("Quiet one", "NOTHING to say"))
        self.assertEqual(r["lastStatus"], "silent")
        self.s.until(lambda: not self.get(r["id"])["conversations"])
        self.assertNotIn("Quiet one", [h["title"] for h in self.c.ask("hello")["conversations"]])
        self.assertNotIn("Quiet one", self.titles())

    def test_paused_after_three_failures(self):
        r = self.routine("Broken", "FAIL")
        for _ in range(3):
            self.assertEqual(self.run_now(r)["lastStatus"], "error")
        self.assertFalse(self.get(r)["enabled"])
        self.assertTrue(self.get(r)["pausedByFailures"])
        self.s.until(lambda: self.titles().count("Broken failed") == 2 and "Broken failed three times and is paused" in self.titles())

    def result(self, routine):
        opened = self.c.ask("conversation.open", conversation=self.run_now(routine)["conversations"][-1])
        return next(i for i in opened["items"] if i["type"] == "tool")["result"]

    def test_limits(self):
        shell = 'TOOL shell {"command": "echo ran"}'
        self.assertIn("this is a scheduled run and the user is not here to allow shell", self.result(self.routine("Limited", shell)))
        self.assertIn("ran", self.result(self.routine("Trusted", shell, allTools=True)))
        secret = 'TOOL shell {"command": "echo {{secret:X}}"}'
        self.assertIn("saved passwords cannot be used", self.result(self.routine("Nosy", secret, allTools=True)))
        self.assertIn("not allowed to use the calendar", self.result(self.routine("Agenda", 'TOOL calendar {"action": "list"}')))

    def test_agent_always_asks(self):
        c = self.c.new(self.d.work, "free")
        args = {"action": "create", "name": "By the agent", "prompt": "Say hello", "schedule": "every 2h"}
        self.c.ask("run.send", conversation=c, text="TOOL routines " + json.dumps(args))
        q = self.c.wait("question", c)["question"]
        self.assertEqual((q["kind"], q["name"], q["schedule"]), ("routine", "By the agent", "every 2h"))
        self.c.ask("run.answer", conversation=c, request=q["request"], decision="deny")
        self.c.wait("finished", c)
        self.assertNotIn("By the agent", [r["name"] for r in self.c.ask("routines.list")])
        self.c.ask("run.send", conversation=c, text="TOOL routines " + json.dumps(args))
        q = self.c.wait("question", c)["question"]
        self.c.ask("run.answer", conversation=c, request=q["request"], decision="allow")
        self.c.wait("finished", c)
        self.assertIn("By the agent", [r["name"] for r in self.c.ask("routines.list")])
        self.tool("routines", action="list")  # Asks nothing.

    def test_wrong_schedules(self):
        for schedule, problem in (("someday", "schedule"), ("every 5m", "15 minutes")):
            with self.assertRaisesRegex(RuntimeError, problem):
                self.routine("Bad", schedule=schedule)
        self.assertGreater(self.c.ask("routines.check", schedule="in 30m")["next"], time.time() * 1000)


class CatchUpTest(SessionCase):
    def test_after_the_computer_was_off(self):
        soon = self.c.ask("routines.save", name="Missed", prompt="Look outside", schedule="daily at 7am")
        old = self.c.ask("routines.save", name="Long ago", prompt="Look outside", schedule="daily at 7am")
        self.d.kill()
        self.c.client.close()
        file = self.d.home / ".agent/routines.json"
        saved = json.loads(file.read_text())
        now = int(time.time() * 1000)
        for r in saved if isinstance(saved, list) else saved["routines"]:
            r["nextRunAt"] = now - (3_600_000 if r["id"] == soon else 48 * 3_600_000)
        file.write_text(json.dumps(saved))
        # As systemd starts it: no window. It does its work and ends.
        opened = self.d.home / "opened"
        launcher = self.d.home / "launcher"
        launcher.write_text(f'#!/bin/sh\necho "$@" > "{opened}"\n')
        launcher.chmod(0o755)
        os.environ["AGENTIC_LAUNCHER"] = str(launcher)
        p = subprocess.Popen([str(ROOT / "bin/agentic-daemon"), "-Dagentic.idleSeconds=1"], stderr=subprocess.DEVNULL)
        self.s.until(lambda: "Missed" in self.titles())
        p.wait(20)
        # The click still opens the app after the daemon ended.
        shown = next(n for n in self.s.shown() if n.get("title") == "Missed")
        self.assertEqual(shown["actions"], ["default", "Open"])
        self.s.bus("org.freedesktop.Notifications", "/org/freedesktop/Notifications", "org.freedesktop.Notifications.Click", str(shown["id"]), "default")
        self.s.until(opened.exists)
        self.assertIn("--conversation", opened.read_text())
        type(self).c = Client()
        routines = {r["id"]: r for r in self.c.ask("routines.list")}
        self.assertEqual(routines[soon]["lastStatus"], "ok")
        self.assertEqual(routines[old]["lastRunAt"], 0)
        self.assertTrue(all(r["nextRunAt"] > now for r in routines.values()))
        self.assertNotIn("Long ago", self.titles())


class SecretsTest(SessionCase):
    keyring = True

    def answer(self, conversation, decision, value=None):
        q = self.c.wait("question", conversation)["question"]
        self.c.ask("run.answer", conversation=conversation, request=q["request"], decision=decision, value=value)
        return q

    def everywhere(self):
        """Every file the app writes, and everything the model and the windows were sent."""
        text = json.dumps(mock_llm.Handler.requests) + json.dumps(self.c.events)
        for folder in (".config/agentic-desktop", ".local/share/agentic-desktop", ".cache/agentic-desktop", ".agent"):
            for file in (self.d.home / folder).rglob("*"):
                if file.is_file():
                    text += file.read_bytes().decode(errors="replace")
        return text

    def test_asked_for_and_used(self):
        c = self.c.new(self.d.work, "free")
        ask = {"action": "request", "name": "github token", "description": "GitHub, github.com", "reason": "To push", "login": True}
        self.c.ask("run.send", conversation=c, text="TOOL secrets " + json.dumps(ask))
        q = self.answer(c, "allow", {"value": VALUE, "login": "someone"})
        self.assertEqual((q["kind"], q["name"], q["description"]), ("secret", "GITHUB_TOKEN", "GitHub, github.com"))
        self.c.wait("finished", c)
        self.assertEqual(self.c.ask("secrets.list")[0]["name"], "GITHUB_TOKEN")

        use = 'TOOL shell {"command": "printf %s \\"{{secret:GITHUB_TOKEN}}\\" | wc -m; echo \\"{{secret:GITHUB_TOKEN}}\\"; cat /proc/$$/cmdline"}'
        self.c.ask("run.send", conversation=c, text=use)
        q = self.answer(c, "deny")
        self.assertEqual((q["kind"], q["names"], q["use"]), ("use-secret", ["GITHUB_TOKEN"], "shell"))
        self.assertIn("{{secret:GITHUB_TOKEN}}", q["args"]["command"])
        self.c.wait("finished", c)
        self.c.ask("run.send", conversation=c, text=use)
        self.answer(c, "allow", "session")
        self.c.wait("finished", c)
        result = [i for i in self.c.items[c] if i["type"] == "tool"][-1]
        self.assertIn(str(len(VALUE)), result["result"].split())
        self.assertIn("{{secret:GITHUB_TOKEN}}", result["result"])
        self.c.run(c, use)  # "Always" for this conversation: asks nothing.
        time.sleep(2.2)  # Conversations are saved every two seconds.
        for part in (VALUE, json.dumps(VALUE)[1:-1], "s3cr3t"):
            self.assertNotIn(part, self.everywhere())

        self.restart()  # From the keyring, not from memory; and "always" is forgotten.
        self.c.ask("run.send", conversation=c, text=use)
        self.answer(c, "allow", "once")
        self.c.wait("finished", c)
        self.assertIn(str(len(VALUE)), [i for i in self.c.items[c] if i["type"] == "tool"][-1]["result"].split())
        # Printed by something that was never given it: hidden as well.
        (self.d.work / "leak.txt").write_text(VALUE)
        self.assertNotIn("s3cr3t", self.tool("read", path="leak.txt"))
        (self.d.work / "leak.txt").unlink()
        self.c.ask("secrets.delete", name="GITHUB_TOKEN")
        self.assertIn("there is no saved secret", self.tool("shell", command="echo {{secret:GITHUB_TOKEN}}"))

    def test_refusing_to_enter(self):
        c = self.c.new(self.d.work, "free")
        self.c.ask("run.send", conversation=c, text='TOOL secrets {"action": "request", "name": "bank", "description": "Bank"}')
        self.answer(c, "deny")
        self.c.wait("finished", c)
        self.assertNotIn("BANK", [s["name"] for s in self.c.ask("secrets.list")])

    def test_settings_page(self):
        self.assertEqual(self.c.ask("secrets.save", name="wi-fi", value="hunter22", note="Home", login="", new=True), "WI_FI")
        with self.assertRaisesRegex(RuntimeError, "already saved"):
            self.c.ask("secrets.save", name="Wi Fi", value="x", new=True)
        self.c.ask("secrets.save", name="WI_FI", value="", note="At home", login="me")
        self.assertIn({"name": "WI_FI", "note": "At home", "login": "me"}, self.c.ask("secrets.list"))
        self.assertIn("WI_FI", self.c.ask("hello")["settings"]["secrets"])
        self.c.ask("secrets.delete", name="WI_FI")

    def test_provider_keys_move_to_the_keyring(self):
        file = self.d.home / ".config/agentic-desktop/settings.json"
        before = self.c.ask("hello")["settings"]
        url = before["providers"][-1]["baseUrl"]
        new = self.c.ask("provider.save", name="Keyed", baseUrl=url, apiKey="key-12345")
        self.assertNotIn("key-12345", file.read_text())
        self.d.kill()
        self.c.client.close()
        saved = json.loads(file.read_text())
        next(p for p in saved["providers"] if p["id"] == new).update(apiKey="key-67890", inKeyring=False)  # As older versions did.
        file.write_text(json.dumps(saved))
        type(self).c = Client()
        self.c.ask("hello")
        self.s.until(lambda: "key-67890" not in file.read_text())
        provider = next(p for p in self.c.ask("hello")["settings"]["providers"] if p["id"] == new)
        self.assertTrue(provider["hasKey"])
        self.assertNotIn("inKeyring", provider)
        self.restart()
        mock_llm.Handler.keys.clear()
        self.c.ask("provider.models", provider=new)
        self.assertIn("Bearer key-67890", mock_llm.Handler.keys)
        self.c.ask("provider.delete", provider=new)
        self.c.ask("provider.use", provider=before["active"])


class NoKeyringTest(SessionCase):
    def test_clear_error_and_keys_in_the_file(self):
        self.d.kill()
        self.c.client.close()
        os.environ["DBUS_SESSION_BUS_ADDRESS"] = "unix:path=/nowhere"
        type(self).c = Client()
        with self.assertRaisesRegex(RuntimeError, "system keyring could not be used"):
            self.c.ask("secrets.save", name="x", value="y")
        self.assertEqual(self.c.ask("secrets.list"), [])
        self.c.ask("provider.save", name="Keyed", baseUrl="http://127.0.0.1:1/v1", apiKey="key-12345")
        file = self.d.home / ".config/agentic-desktop/settings.json"
        self.assertIn("key-12345", file.read_text())
        self.assertEqual(file.stat().st_mode & 0o777, 0o600)


class CalendarTest(SessionCase):
    def test_calendar(self):
        # In free mode too, the first use asks for access.
        c = self.c.new(self.d.work, "free")
        self.c.ask("run.send", conversation=c, text='TOOL calendar {"action": "calendars"}')
        q = self.c.wait("question", c, 40)["question"]
        self.assertEqual((q["kind"], q["what"]), ("access", "calendar"))
        self.c.ask("run.answer", conversation=c, request=q["request"], decision="deny")
        self.c.wait("finished", c)
        self.assertIn("Computer access", [i for i in self.c.items[c] if i["type"] == "tool"][0]["result"])
        self.c.ask("desktop.access", calendar=True)
        self.assertTrue(self.c.ask("hello")["settings"]["calendar"])
        self.assertIn("main", self.tool("calendar", action="calendars"))

        self.assertIn("No events from", self.tool("calendar", action="list"))
        added = self.tool("calendar", action="add", title="Dentist, Ana; \\ x", start="tomorrow 14:30", duration_minutes=45,
                          location="Rua 1", description="Two\nlines", reminder_minutes=10)
        self.assertRegex(added, r'Added "Dentist, Ana; \\ x" on .* 14:30 .*reminder 10 minutes before')
        day = datetime.date.today() + datetime.timedelta(days=2)
        self.assertIn("(all day)", self.tool("calendar", action="add", title="Holiday", start=str(day), end=str(day + datetime.timedelta(days=1))))
        listed = self.tool("calendar", action="list")
        self.assertRegex(listed, r"14:30-15:15: Dentist, Ana; \\ x @ Rua 1 \[.*, id .*\]\n  Two\n  lines")
        self.assertRegex(listed, f"{day} to .* all day: Holiday")
        self.assertNotIn("Holiday", self.tool("calendar", action="list", query="dentist rua"))
        self.assertNotIn("Holiday", self.tool("calendar", action="list", days=2))

        # One that repeats, with one of its days left out.
        start = datetime.datetime.now().replace(hour=9, minute=0) + datetime.timedelta(days=1)
        skip = (start + datetime.timedelta(days=1)).strftime("%Y%m%dT090000")
        event = (f"BEGIN:VEVENT\r\nUID:repeating\r\nDTSTAMP:20260101T000000Z\r\nSUMMARY:Standup\r\nDTSTART:{start:%Y%m%dT090000}\r\n"
                 f"DTEND:{start:%Y%m%dT091500}\r\nRRULE:FREQ=DAILY;COUNT=4\r\nEXDATE:{skip}\r\nEND:VEVENT\r\n")
        code = ("import sys; sys.path.insert(0, sys.argv[1]); import events; from gi.repository import GLib\n"
                "events.open_calendars(events.Bus())[0].call('CreateObjects', GLib.Variant('(asu)', ([sys.argv[2]], 0)))")
        subprocess.run([sys.executable, "-c", code, str(ROOT / "daemon/helpers"), event], check=True)
        listed = self.tool("calendar", action="list", query="standup")
        self.assertEqual(listed.count("09:00-09:15: Standup"), 3, listed)
        self.assertNotIn(str((start + datetime.timedelta(days=1)).date()) + " 09:00", listed)

        self.assertIn('Deleted "Standup"', self.tool("calendar", action="delete", id="repeating"))
        self.assertIn("No events", self.tool("calendar", action="list", query="standup"))
        self.assertIn("no event with id", self.tool("calendar", action="delete", id="nothing"))
        self.assertIn("is not a date", self.tool("calendar", action="add", title="x", start="someday"))
        self.assertIn("is not a real date", self.tool("calendar", action="add", title="x", start="2026-02-31"))
        self.assertIn("no calendar named", self.tool("calendar", action="add", title="x", start="today", calendar="Work"))


class DesktopTest(SessionCase):
    def test_photo_and_location(self):
        """Both ask first, in free mode too. The real camera and location are never used here."""
        for action, what in (("photo", "camera"), ("location", "location")):
            c = self.c.new(self.d.work, "free")
            self.c.ask("run.send", conversation=c, text="TOOL desktop " + json.dumps({"action": action}))
            q = self.c.wait("question", c)["question"]
            self.assertEqual((q["kind"], q["what"]), ("access", what))
            self.c.ask("run.answer", conversation=c, request=q["request"], decision="deny")
            self.c.wait("finished", c)
            self.assertIn("not allowed", next(i for i in self.c.items[c] if i["type"] == "tool")["result"])
        self.c.ask("desktop.access", camera=True)
        self.assertRegex(self.tool("desktop", action="photo"), r"Photo saved as .*/photo-[-\d]+\.jpg")
        self.assertTrue(next(self.d.work.glob("photo-*.jpg")).read_bytes().startswith(b"\xff\xd8"))
        self.c.ask("desktop.access", camera=False)

    def test_notifications(self):
        self.assertIn("not allowed to read notifications", self.tool("notifications", action="list"))
        (self.d.home / "no-systemd").touch()  # Then the daemon watches itself.
        self.c.ask("desktop.access", notifications=True)
        file = self.d.runtime / "agentic-desktop/notifications.json"
        self.s.until(file.exists)
        time.sleep(0.7)
        self.assertIn("no notifications showing", self.tool("notifications", action="list"))

        def notify(app, title, text, *more):
            return subprocess.run(["notify-send", "--print-id", "--app-name=" + app, *more, title, text], capture_output=True, text=True).stdout.strip()
        first = notify("Telegram", "Ana", "Dinner at eight?")
        notify("Post", "Parcel", "It arrived")
        notify("Agent", "Own", "Not news", "--hint=string:desktop-entry:com.agentic.Desktop")
        notify("Telegram", "Ana", "Dinner at nine?", "--replace-id=" + first)
        self.s.until(lambda: "nine" in file.read_text())
        listed = self.tool("notifications", action="list")
        self.assertRegex(listed, r"(?s)Telegram: Ana — Dinner at nine\?.*Post: Parcel — It arrived")
        self.assertNotIn("eight", listed)
        self.assertNotIn("Not news", listed)
        self.assertNotIn("Parcel", self.tool("notifications", action="list", app="telegram"))
        self.s.bus("org.freedesktop.Notifications", "/org/freedesktop/Notifications", "org.freedesktop.Notifications.CloseNotification", first)
        self.s.until(lambda: '"showing": false' in file.read_text())
        self.assertNotIn("Ana", self.tool("notifications", action="list"))
        self.assertIn("Ana", self.tool("notifications", action="recent"))
        self.assertEqual(file.stat().st_mode & 0o777, 0o600)
        self.c.ask("desktop.access", notifications=False)
        self.s.until(lambda: not file.exists())

        (self.d.home / "no-systemd").unlink()
        self.c.ask("desktop.access", notifications=True)
        self.assertIn("WantedBy=graphical-session.target", (self.s.units / "agentic-notifications.service").read_text())
        self.c.ask("desktop.access", notifications=False)
        self.assertFalse((self.s.units / "agentic-notifications.service").exists())

    def test_alarms(self):
        self.assertIn("No alarms", self.tool("alarm", action="show"))
        self.assertRegex(self.tool("alarm", action="set_alarm", hour=7, minute=5, days=["monday", "wed"], label="Up 100%"),
                         r'^Alarm set for 07:05 every mon, wed \("Up 100%"\), id \w+\.$')
        self.assertRegex(self.tool("alarm", action="set_timer", seconds=90), r"^Timer started for 1 min 30 s, id \w+\.$")
        listed = self.c.ask("alarms.list")
        weekly = next(a for a in listed if "Alarm" in a["title"])
        self.assertEqual((weekly["title"], weekly["when"]), ("Alarm 07:05: Up 100%", "Mon,Wed 07:05"))
        timer = self.s.units / f"agentic-alarm-{weekly['id']}.timer"
        check = subprocess.run(["systemd-analyze", "verify", "--user", str(timer)], capture_output=True, text=True)
        self.assertNotIn("agentic", check.stderr)
        self.assertIn(weekly["id"], self.tool("alarm", action="show"))
        for a in listed:
            self.assertEqual(self.tool("alarm", action="cancel", id=a["id"]), "Removed.")
        self.assertFalse(list(self.s.units.glob("agentic-alarm-*")))
        self.assertIn("Error: give the hour", self.tool("alarm", action="set_alarm", hour=25))

    def test_ringing(self):
        self.s.units.mkdir(parents=True, exist_ok=True)
        for kind in ("timer", "service"):
            (self.s.units / f"agentic-alarm-abc.{kind}").write_text("")
        env = {**os.environ, "PATH": f"{self.d.home}/players:{os.environ['PATH']}"}
        players = self.d.home / "players"  # No sound in tests.
        players.mkdir()
        (players / "pw-play").write_text(f'#!/bin/sh\necho played >> "{self.d.home}/played"\nsleep 0.2\n')
        (players / "pw-play").chmod(0o755)
        p = subprocess.Popen([sys.executable, str(ROOT / "daemon/helpers/ring.py"), "agentic-alarm-abc", "yes", "Timer 1 min", "Tea"], env=env)
        self.s.until(lambda: "Timer 1 min" in self.titles() and (self.d.home / "played").exists())
        shown = next(n for n in self.s.shown() if n.get("title") == "Timer 1 min")
        self.assertIn("snooze", shown["actions"])
        self.s.bus("org.freedesktop.Notifications", "/org/freedesktop/Notifications", "org.freedesktop.Notifications.Click", str(shown["id"]), "stop")
        p.wait(10)
        self.assertFalse(list(self.s.units.glob("agentic-alarm-abc*")))

    def test_desktop(self):
        self.assertIn("Permission denied", self.denied("desktop", action="battery"))
        self.assertEqual(self.tool("desktop", action="notify", title="Hi", text="a < b"), "Shown.")
        self.assertIn(("Hi", "a &lt; b"), [(n.get("title"), n.get("text")) for n in self.s.shown()])
        self.assertRegex(self.tool("desktop", action="battery"), "%|no battery")
        self.assertIn("Nothing that plays", self.tool("desktop", action="media"))
        self.assertIn("there is no file", self.tool("desktop", action="open", target="missing.pdf"))
        self.assertIn("must be one of", self.tool("desktop", action="fly"))

    def denied(self, tool, **args):
        c = self.c.new(self.d.work, "ask")
        self.c.ask("run.send", conversation=c, text=f"TOOL {tool} {json.dumps(args)}")
        q = self.c.wait("question", c)["question"]
        self.c.ask("run.answer", conversation=c, request=q["request"], decision="deny")
        self.c.wait("finished", c)
        return next(i for i in self.c.items[c] if i["type"] == "tool")["result"]

    def test_earlier_conversations(self):
        c = self.c.new(self.d.work)
        self.c.run(c, "Plan the café trip to Évora")
        found = self.tool("conversations", "ask", action="search", query="evora cafe")  # Asks nothing.
        self.assertIn(c, found)
        self.assertIn("newest first", found)
        self.assertIn("Try fewer", self.tool("conversations", action="search", query="evora zeppelin"))
        read = self.tool("conversations", action="read", id=c)
        self.assertIn("USER: Plan the café trip to Évora", read)
        self.assertIn("YOU: All finished", read)
        self.assertIn("no conversation has the id", self.tool("conversations", action="read", id="x"))

    def test_notification_goes_when_opened(self):
        c = self.c.new(self.d.work)
        self.c.run(c, "Finish in the background")
        self.s.until(lambda: "Finish in the background" in self.titles())
        shown = next(n for n in self.s.shown() if n.get("title") == "Finish in the background")
        self.c.ask("watch", conversation=c)
        self.s.until(lambda: {"closed": shown["id"]} in self.s.shown())
        self.c.ask("watch", conversation=None)

    def test_prompt(self):
        self.c.run(self.c.new(self.d.work), "hello")
        prompt = mock_llm.Handler.requests[-1]["messages"][0]["content"]
        for tool in ("calendar", "alarm", "{{secret:NAME}}", "routines tool", "conversations tool", "memory tool"):
            self.assertIn(tool, prompt)
        self.c.ask("settings.set", memory=False)
        self.c.run(self.c.new(self.d.work), "hello")
        prompt = mock_llm.Handler.requests[-1]["messages"][0]["content"]
        self.assertNotIn("memory tool", prompt)
        self.assertIn("conversations tool", prompt)
        self.c.ask("settings.set", memory=True)


class QuestionsTest(unittest.TestCase):
    """The forms in the window, from the question to the result."""

    def test_enter_and_use_a_secret(self):
        from screens import Screen, offscreen, stop
        from screens_assistant import find, pam
        os.environ["G_DEBUG"] = "fatal-criticals"
        d = Daemon()
        session, server = Session(d, keyring=True), None
        try:
            pam(d.home / "pam", "open sesame")
            c = Client()
            d.configure(c)
            server = offscreen()
            s = Screen()
            from gi.repository import Gtk
            w = s.window
            w._folder, w._mode = str(d.work), "free"

            def send(tool, **args):
                w.composer.set(f"TOOL {tool} {json.dumps(args)}")
                w.composer._pressed()
                s.until(lambda: w.composer._question and list(find(w.composer, Gtk.Button, "Deny")) + list(find(w.composer, Gtk.Button, "give it")))

            def click(text):
                next(find(w.composer, Gtk.Button, text)).emit("clicked")

            def over():
                s.until(lambda: not w._running and not w.composer._question)
                return [i for i in w.chat.items if i["type"] == "tool"][-1]["result"]

            def password(text):
                s.until(lambda: any(e.get_sensitive() for e in find(w.composer, Gtk.PasswordEntry)))
                next(find(w.composer, Gtk.PasswordEntry)).set_text(text)
            send("secrets", action="request", name="pin", description="The door")
            password("hunter22")
            click("Save")
            self.assertNotIn("hunter22", over())
            send("shell", command='printf %s "{{secret:PIN}}" | wc -c')
            click("Allow once")
            password("wrong")
            click("Confirm")
            s.until(lambda: list(find(w.composer, Gtk.Label, "not right")))
            password("open sesame")
            click("Confirm")
            self.assertIn("8", over().split())
            send("shell", command="echo {{secret:PIN}}")
            click("Deny")
            self.assertIn("denied", over())
            send("routines", action="create", name="Hello", prompt="Say hello", schedule="daily at 7am")
            click("Allow")
            over()
            self.assertEqual([r["name"] for r in c.ask("routines.list")], ["Hello"])
        finally:
            os.environ.pop("AGENTIC_PAM_DIR", None)
            session.close()
            d.close()
            if server:
                stop(server)


class IdentityTest(unittest.TestCase):
    """The sign-in check, against rules of its own: never the real password."""

    def check(self, rules, *answers):
        import tempfile
        with tempfile.TemporaryDirectory() as folder:
            with open(folder + "/polkit-1", "w") as out:
                out.write(rules.replace("DIR", folder))
            with open(folder + "/right", "w") as out:
                out.write('#!/bin/sh\nread -r given\n[ "$given" = "open sesame" ]\n')
            os.chmod(folder + "/right", 0o755)
            p = subprocess.run([sys.executable, "-I", str(ROOT / "daemon/helpers/identity.py")], text=True, capture_output=True,
                               input="".join(json.dumps({"answer": a}) + "\n" for a in answers), env={**os.environ, "AGENTIC_PAM_DIR": folder})
            return [json.loads(line) for line in p.stdout.splitlines()]

    def test_password(self):
        rules = "auth sufficient pam_exec.so quiet expose_authtok DIR/right\nauth required pam_deny.so\n"
        asked, result = self.check(rules, "open sesame")
        self.assertTrue(asked["hidden"])
        self.assertIn("assword", asked["prompt"])
        self.assertEqual(result, {"result": "ok"})
        self.assertEqual(self.check(rules, "wrong")[-1], {"result": "wrong"})
        self.assertEqual(self.check(rules)[-1], {"result": "wrong"})  # Closed.

    def test_nothing_to_ask(self):
        self.assertEqual(self.check("auth required pam_permit.so\n"), [{"result": "ok"}])
        self.assertEqual(self.check("auth required pam_deny.so\n"), [{"result": "wrong"}])


if __name__ == "__main__":
    unittest.main()
