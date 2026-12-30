import json
import fcntl
import threading
import os
import socket
import time
import unittest
from pathlib import Path

from harness import Client, Daemon, client_module, mock_llm


class DaemonCase(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.d = Daemon()
        cls.c = Client()
        cls.d.configure(cls.c)

    @classmethod
    def tearDownClass(cls):
        cls.d.close()

    def shell(self, command, work=None):
        items = self.c.run(self.c.new(work or self.d.work), "RUN " + command)
        return next(i for i in items if i["type"] == "tool")["result"]


class ConversationsTest(DaemonCase):
    def test_run_streams_and_is_saved(self):
        c = self.c.new(self.d.work)
        items = self.c.run(c, "Check this computer")
        self.assertEqual([i["type"] for i in items], ["user", "assistant", "tool", "tool", "tool", "assistant"])
        self.assertIn("collect the distribution", items[1]["reasoning"])
        self.assertGreater(items[1]["thoughtMs"], 0)
        self.assertEqual([i["status"] for i in items[2:5]], ["done"] * 3)
        self.assertIn("done", items[3]["output"])
        self.assertIn("exit_code: 0", items[3]["result"])
        self.assertTrue(items[5]["content"].startswith("Here's the summary"))
        self.assertEqual((self.d.work / "report.md").read_text(), "# Report\nAll good.\n")
        # What a window built from events is what one that opens it now gets.
        opened = self.c.ask("conversation.open", conversation=c)
        self.assertEqual(opened["items"], self.c.items[c])
        self.assertEqual(opened["title"], "Check this computer")
        self.assertFalse(opened["running"])

    def test_model_is_chosen_when_there_is_one(self):
        self.shell("true")
        settings = self.c.ask("hello")["settings"]
        active = next(p for p in settings["providers"] if p["id"] == settings["active"])
        self.assertEqual(active["model"], "mock-35b-vision")
        self.assertEqual(settings["window"], 65536)

    def test_rollback_changes_what_the_model_sees(self):
        c = self.c.new(self.d.work)
        self.c.run(c, "first message")
        self.c.run(c, "second message")
        removed = self.c.ask("conversation.rollback", conversation=c, index=2)
        self.assertEqual(removed["content"], "second message")
        self.c.run(c, "third message")
        sent = json.dumps(mock_llm.Handler.requests[-1]["messages"])
        self.assertIn("first message", sent)
        self.assertNotIn("second message", sent)
        self.assertEqual(self.c.ask("conversation.open", conversation=c)["items"], self.c.items[c])

    def test_search_ignores_case_and_accents(self):
        c = self.c.new(self.d.work)
        self.c.run(c, "Previsão do tempo em São Paulo")
        found = self.c.ask("search", query="sao PAULO")
        self.assertEqual([f["id"] for f in found], [c])
        self.assertIn("São Paulo", found[0]["snippet"])

    def test_delete(self):
        c = self.c.new(self.d.work)
        self.c.run(c, "RUN echo hi > /tmp/kept")
        self.c.ask("conversation.delete", conversation=c)
        with self.assertRaises(RuntimeError):
            self.c.ask("conversation.open", conversation=c)
        self.assertFalse(list((self.d.home / ".local/share/agentic-desktop/conversations").glob(c + "*")))


class RunsTest(DaemonCase):
    def test_seconds_given_as_milliseconds(self):
        items = self.c.run(self.c.new(self.d.work, "free"), 'TOOL shell {"command": "sleep 1.2; echo in time", "timeout_ms": 30}')
        self.assertIn("in time", next(i for i in items if i["type"] == "tool")["result"])

    def test_clear(self):
        c = self.c.new(self.d.work)
        self.c.run(c, "the first words")
        self.c.ask("conversation.clear", conversation=c)
        self.assertEqual(self.c.ask("conversation.open", conversation=c)["items"], [])
        self.assertEqual(self.c.items[c], [])
        self.c.run(c, "something new")
        self.assertNotIn("the first words", json.dumps(mock_llm.Handler.requests[-1]["messages"]))
        self.assertEqual(next(h for h in self.c.ask("hello")["conversations"] if h["id"] == c)["title"], "something new")

    def test_stop_breaks_off_a_silent_server(self):
        c = self.c.new(self.d.work)
        self.c.ask("run.send", conversation=c, text="SILENT")
        self.c.wait("item.add", c)
        time.sleep(0.3)
        start = time.monotonic()
        self.c.ask("run.stop", conversation=c)
        end = self.c.wait("finished", c)
        self.assertLess(time.monotonic() - start, 2)
        self.assertTrue(end["stopped"])
        self.assertNotIn("error", [i["type"] for i in self.c.items[c]])

    def test_stop_kills_the_command(self):
        c = self.c.new(self.d.work)
        self.c.ask("run.send", conversation=c, text="RUN echo started; sleep 61.5")
        self.c.wait("item.append", c)
        self.c.ask("run.stop", conversation=c)
        self.c.wait("finished", c)
        self.assertEqual(os.popen("pgrep -f 'sleep 61[.]5'").read(), "")

    def test_message_while_working(self):
        c = self.c.new(self.d.work)
        self.c.ask("run.send", conversation=c, text="RUN sleep 0.7")
        self.c.wait("item.add", c)
        self.c.ask("run.send", conversation=c, text="also this")
        self.c.wait("finished", c)
        self.assertEqual([i["content"] for i in self.c.items[c] if i["type"] == "user"], ["RUN sleep 0.7", "also this"])
        self.assertIn("also this", json.dumps(mock_llm.Handler.requests[-1]["messages"]))

    def test_error_is_shown_and_the_next_message_works(self):
        c = self.c.new(self.d.work)
        items = self.c.run(c, "FAIL")
        self.assertEqual([i["type"] for i in items], ["user", "error"])
        self.assertIn("bad request", items[1]["content"])
        self.assertTrue(self.c.finished["error"])
        self.assertEqual(self.c.run(c, "hello")[-1]["type"], "assistant")

    def test_message_shows_while_servers_connect(self):
        config = self.d.home / ".agent" / "mcp.json"
        config.parent.mkdir(exist_ok=True)
        config.write_text(json.dumps({"mcpServers": {"slow": {"command": "sleep", "args": ["3"]}}}))
        try:
            c = self.c.new(self.d.work)
            start = time.monotonic()
            self.c.ask("run.send", conversation=c, text="hello there")
            self.c.wait("item.add", c)
            self.assertLess(time.monotonic() - start, 0.5)
            self.c.wait("finished", c)
            self.assertEqual([i["type"] for i in self.c.items[c]], ["user", "assistant"])
            sent = [m for m in mock_llm.Handler.requests[-1]["messages"] if m["role"] == "user"]
            self.assertEqual(len(sent), 1)
        finally:
            config.unlink()

    def test_two_conversations_at_once(self):
        a, b = self.c.new(self.d.work), self.c.new(self.d.work)
        start = time.monotonic()
        for c in (a, b):
            self.c.ask("run.send", conversation=c, text="RUN sleep 1")
        self.c.wait("finished", a)
        self.c.wait("finished", b)
        self.assertLess(time.monotonic() - start, 1.9)

    def test_sub_agents(self):
        c = self.c.new(self.d.work)
        items = self.c.run(c, "AGENTS")
        agents = [i for i in items if i["type"] == "tool"]
        self.assertEqual([i["agentState"] for i in agents], ["done", "done"])
        self.assertIn("All finished", agents[0]["result"])

    def test_images_reach_the_model(self):
        image = self.d.home / "dot.png"
        image.write_bytes(b"\x89PNG fake")
        c = self.c.new(self.d.work)
        items = self.c.run(c, "what is this", attachments=[str(image)])
        self.assertEqual(items[0]["attachments"], [str(image)])
        content = [m for m in mock_llm.Handler.requests[-1]["messages"] if m["role"] == "user"][-1]["content"]
        self.assertTrue(any(p.get("image_url", {}).get("url", "").startswith("data:image/png") for p in content))


class PermissionTest(DaemonCase):
    def test_asks_and_obeys(self):
        c = self.c.new(self.d.work, "ask")
        for decision, status in (("deny", "denied"), ("allow", "done"), ("always", "done")):
            self.c.ask("run.send", conversation=c, text=f"RUN echo {decision} >> asked")
            q = self.c.wait("question", c)["question"]
            self.assertEqual((q["tool"], q["args"]["command"]), ("shell", f"echo {decision} >> asked"))
            # A window opened now is asked too.
            self.assertEqual(self.c.ask("conversation.open", conversation=c)["run"]["question"], q)
            self.c.ask("run.answer", conversation=c, request=q["request"], decision=decision)
            self.c.wait("finished", c)
            self.assertEqual([i for i in self.c.items[c] if i["type"] == "tool"][-1]["status"], status)
        self.c.run(c, "RUN echo unasked >> asked")
        self.assertEqual((self.d.work / "asked").read_text().split(), ["allow", "always", "unasked"])

    def test_stop_while_asking(self):
        c = self.c.new(self.d.work, "ask")
        self.c.ask("run.send", conversation=c, text="RUN touch never")
        self.c.wait("question", c)
        self.c.ask("run.stop", conversation=c)
        self.c.wait("finished", c)
        self.assertFalse((self.d.work / "never").exists())

    def test_switching_to_free_answers_the_question(self):
        c = self.c.new(self.d.work, "ask")
        self.c.ask("run.send", conversation=c, text="RUN touch freed")
        self.c.wait("question", c)
        self.c.ask("conversation.update", conversation=c, mode="free")
        self.c.wait("finished", c)
        self.assertTrue((self.d.work / "freed").exists())


class ProtectionTest(DaemonCase):
    def test_only_the_folder_is_writable(self):
        outside = self.d.home / "documents"
        outside.mkdir(exist_ok=True)
        (outside / "note").write_text("mine")
        result = self.shell("cat ../documents/note; echo x > ../documents/note; echo x > ~/new; echo ok > inside; echo && echo t > /tmp/t && cat /tmp/t")
        self.assertIn("mine", result)
        self.assertEqual(result.count("Read-only file system"), 2)
        self.assertEqual((outside / "note").read_text(), "mine")
        self.assertEqual((self.d.work / "inside").read_text(), "ok\n")
        self.assertIn("\nt\n", result)

    def test_secrets_are_hidden(self):
        for name in (".ssh/id_ed25519", ".some-new-tool/token", ".cargo/credentials.toml", ".netrc", "snap/firefox/cookies"):
            file = self.d.home / name
            file.parent.mkdir(parents=True, exist_ok=True)
            file.write_text("TOPSECRET")
        (self.d.home / ".gitconfig").write_text("[user]\nname = Shown\n")
        for work in (self.d.work, self.d.home):
            result = self.shell("cd ~; cat .ssh/* .some-new-tool/* .cargo/* .netrc snap/firefox/* .config/agentic-desktop/* "
                                "/proc/*/root$HOME/.netrc; grep -rs TOPSECRET .; cat .gitconfig", work)
            self.assertNotIn("TOPSECRET", result.replace("grep -rs TOPSECRET", ""))
            self.assertIn("Shown", result)
        # The file tools run outside the sandbox and follow the same rule.
        for path in (".ssh/id_ed25519", ".netrc", ".config/agentic-desktop/settings.json"):
            items = self.c.run(self.c.new(self.d.home), "READ " + path)
            self.assertEqual(items[1]["status"], "denied", path)

    def test_the_agent_cannot_answer_its_own_questions(self):
        path = client_module.socket_path()
        self.assertTrue(path.exists())
        self.assertIn("exit_code: 1", self.shell(f"test -e {path}"))
        self.assertIn("/run", self.shell("ls -d /run; test -e /run/dbus || echo hidden"))
        self.assertIn("hidden", self.shell("test -e /run/dbus || echo hidden"))

    def test_unprotected_when_switched_off(self):
        self.c.ask("settings.set", sandbox=False)
        try:
            self.assertIn("exit_code: 0", self.shell("echo free > ~/outside"))
            start = time.monotonic()
            self.shell("sleep 5 & echo server")
            self.assertLess(time.monotonic() - start, 4)
        finally:
            self.c.ask("settings.set", sandbox=True)
        self.assertEqual((self.d.home / "outside").read_text(), "free\n")

    def test_long_output_is_cut_in_the_middle(self):
        result = self.shell("echo first; seq 1 200000; echo last")
        self.assertLessEqual(len(result), 20_002)
        sent = mock_llm.Handler.requests[-1]["messages"][-1]["content"]
        self.assertIn("characters left out", sent)
        self.assertIn("last", sent)
        self.assertLess(len(sent), 101_000)


class SettingsTest(DaemonCase):
    def test_keys_stay_in_the_daemon(self):
        before = self.c.ask("hello")["settings"]["active"]
        url = "https://api.example.com/v1"
        p = self.c.ask("provider.save", name="Hosted", baseUrl=url, apiKey="sk-verysecret")
        try:
            settings = self.c.ask("hello")["settings"]
            self.assertNotIn("sk-verysecret", json.dumps(settings))
            shown = next(x for x in settings["providers"] if x["id"] == p)
            self.assertTrue(shown["hasKey"])
            file = self.d.home / ".config/agentic-desktop/settings.json"
            self.assertEqual(file.stat().st_mode & 0o777, 0o600)
            # Another server never gets the key of this one.
            self.c.ask("provider.save", id=p, name="Hosted", baseUrl="https://other.example.com/v1")
            self.assertNotIn("sk-verysecret", file.read_text())
        finally:
            self.c.ask("provider.delete", provider=p)
            self.c.ask("provider.use", provider=before)


class LifeTest(unittest.TestCase):
    """What survives the daemon ending. Runs in the same home as nothing else."""

    def test_starts_while_the_old_one_is_ending(self):
        d = Daemon()
        try:
            folder = d.runtime / "agentic-desktop"
            folder.mkdir(mode=0o700)
            with open(folder / "lock", "w") as lock:
                fcntl.lockf(lock, fcntl.LOCK_EX)
                threading.Timer(1.5, lambda: fcntl.lockf(lock, fcntl.LOCK_UN)).start()
                start = time.monotonic()
                c = Client()
                self.assertGreater(time.monotonic() - start, 1.4)
                self.assertIn("settings", c.ask("hello"))
        finally:
            d.close()

    def test_restart(self):
        d = Daemon()
        try:
            c = Client()
            d.configure(c)
            conversation = c.new(d.work)
            c.run(conversation, "remember the first message")
            c.ask("run.send", conversation=conversation, text="RUN sleep 30")
            c.pump(lambda: c.items[conversation][-1].get("status") == "running")
            time.sleep(0.2)
            d.kill()
            again = Client()
            opened = again.ask("conversation.open", conversation=conversation)
            self.assertEqual(opened["items"][-1]["status"], "stopped")
            again.items[conversation] = opened["items"]
            again.run(conversation, "and now")
            sent = json.dumps(mock_llm.Handler.requests[-1]["messages"])
            self.assertIn("remember the first message", sent)
            self.assertIn("RUN sleep 30", sent)
        finally:
            d.close()


if __name__ == "__main__":
    unittest.main()
