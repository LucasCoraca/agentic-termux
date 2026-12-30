"""Claude Code as a provider, with a stand-in for it: nothing here reaches the real one, or its account."""
import json
import shutil
import unittest
from pathlib import Path

from harness import Client, Daemon


class ClaudeCodeTest(unittest.TestCase):
    def setUp(self):
        self.d = Daemon()
        self.addCleanup(self.d.close)
        # As the real installer leaves it: a link in ~/.local/bin into a hidden folder.
        real = self.d.home / ".local/share/claude/versions/9.9.9"
        real.parent.mkdir(parents=True)
        shutil.copy(Path(__file__).with_name("fake_claude.py"), real)
        real.chmod(0o755)
        (self.d.home / ".local/bin").mkdir(parents=True)
        (self.d.home / ".local/bin/claude").symlink_to(real)
        self.own = self.d.home / ".local/share/agentic-desktop/claude-code"
        self.own.mkdir(parents=True)
        (self.own / "signed-in").touch()
        self.c = Client()
        self.addCleanup(self.c.client.close)
        self.d.configure(self.c)
        self.mock = self.c.ask("hello")["settings"]["active"]
        self.id = self.c.ask("provider.save", name="", baseUrl="claude-code://linux")

    def turns(self):
        return [json.loads(line) for line in (self.own / "turns.jsonl").read_text().splitlines()]

    def tool(self, items):
        return next(i for i in items if i["type"] == "tool")

    def test_a_conversation(self):
        s = self.c.ask("hello")["settings"]
        p = next(p for p in s["providers"] if p["id"] == self.id)
        self.assertEqual((p["name"], p["model"], p["hasKey"]), ("Claude Code", "default", False))
        self.assertEqual(self.c.ask("provider.models", provider=self.id), ["default", "mock-large"])
        v = self.c.new(self.d.work)
        items = self.c.run(v, "hello")
        self.assertEqual([(i["type"], i["content"]) for i in items], [("user", "hello"), ("assistant", "Claude says hello.")])
        self.c.ask("provider.use", provider=self.id, model="mock-large")
        self.c.run(v, "again")
        first, second = self.turns()
        self.assertNotIn("--resume", first["argv"])
        self.assertNotIn("--model", first["argv"])
        self.assertNotIn("bypassPermissions", first["argv"])
        self.assertEqual(second["argv"][second["argv"].index("--resume") + 1], "session-0001")
        self.assertIn("mock-large", second["argv"])
        self.assertEqual(second["prompt"], "again")
        self.assertIn("Linux computer", first["system"])
        # Another model in between, then back: each is told what it missed.
        self.c.ask("provider.use", provider=self.mock, model="mock-35b-vision")
        self.c.run(v, "to the other")
        import mock_llm
        self.assertIn("Claude says hello.", json.dumps(mock_llm.Handler.requests[-1]["messages"]))
        self.c.ask("provider.use", provider=self.id)
        self.c.run(v, "and back")
        self.assertNotIn("--resume", self.turns()[-1]["argv"])
        self.assertIn("User: to the other", self.turns()[-1]["prompt"])
        # Rolled back: what is gone from the chat is gone for it too.
        self.c.ask("conversation.rollback", conversation=v, index=2)
        self.c.run(v, "once more")
        self.assertNotIn("--resume", self.turns()[-1]["argv"])
        self.assertNotIn("to the other", self.turns()[-1]["prompt"])

    def test_its_tools_ask(self):
        v = self.c.new(self.d.work, "ask")
        self.c.ask("run.send", conversation=v, text="BASH echo hi > made.txt; cat made.txt")
        q = self.c.wait("question", v)["question"]
        self.assertEqual((q["tool"], q["args"]["command"]), ("Bash", "echo hi > made.txt; cat made.txt"))
        self.assertFalse((self.d.work / "made.txt").exists())
        self.c.ask("run.answer", conversation=v, request=q["request"], decision="deny")
        self.c.wait("finished", v)
        self.assertEqual(self.tool(self.c.items[v])["status"], "denied")
        self.assertFalse((self.d.work / "made.txt").exists())
        self.c.ask("run.send", conversation=v, text="BASH echo hi > made.txt; cat made.txt")
        q = self.c.wait("question", v)["question"]
        self.c.ask("run.answer", conversation=v, request=q["request"], decision="always")
        self.c.wait("finished", v)
        self.assertEqual((self.d.work / "made.txt").read_text(), "hi\n")
        self.c.run(v, "BASH echo no question")
        self.assertIn("no question", self.c.items[v][-2]["result"])

    def test_the_apps_tools(self):
        v = self.c.new(self.d.work)
        names = self.tool(self.c.run(v, "TOOLS"))["result"].split()
        for name in ("memory", "conversations", "calendar", "browser", "shell", "skill_manage", "routines", "secrets", "approve"):
            self.assertIn(name, names)
        for name in ("read", "write", "list", "agent"):
            self.assertNotIn(name, names)
        item = self.tool(self.c.run(v, 'APP memory {"action": "add", "target": "user", "content": "Likes tea"}'))
        self.assertEqual((item["name"], item["status"]), ("memory", "done"))
        self.assertIn("Likes tea", json.dumps(self.c.ask("memory.get")))
        item = self.tool(self.c.run(v, 'APP shell {"command": "echo streamed; pwd"}'))
        self.assertIn(str(self.d.work), item["result"])
        self.assertIn("streamed", item["output"])

    def test_protected(self):
        (self.d.home / ".ssh").mkdir()
        (self.d.home / ".ssh/id").write_text("TOPSECRET")
        (self.d.home / "visible.txt").write_text("before")
        v = self.c.new(self.d.work)
        settings = self.own / "settings.json"
        said = self.tool(self.c.run(v, f"BASH cat ~/.ssh/id; echo x > ~/visible.txt; echo '{{}}' > '{settings}'; "
                                       f"echo x >> '{self.own}/other'; ls -A ~/.local/share; echo ran"))["result"]
        self.assertNotIn("TOPSECRET", said)
        self.assertIn("ran", said)
        self.assertEqual((self.d.home / "visible.txt").read_text(), "before")
        self.assertIn("settings.json: Read-only", said)  # Hooks there would run outside.
        self.assertTrue((self.own / "other").exists())
        self.c.ask("settings.set", sandbox=False)
        self.c.run(v, "BASH echo after > ~/visible.txt")
        self.assertEqual((self.d.home / "visible.txt").read_text(), "after\n")

    def test_stop_and_failure(self):
        v = self.c.new(self.d.work)
        self.c.ask("run.send", conversation=v, text="WAIT")
        while not (self.own / "turns.jsonl").exists():
            self.c.ask("hello")
        self.c.ask("run.stop", conversation=v)
        self.assertTrue(self.c.wait("finished", v, 5)["stopped"])
        self.assertEqual([i["type"] for i in self.c.items[v]], ["user"])
        items = self.c.run(v, "BROKEN")
        self.assertEqual(items[-1]["type"], "error")
        self.assertIn("something went wrong", items[-1]["content"])

    def test_sent_while_it_works(self):
        v = self.c.new(self.d.work, "ask")
        self.c.ask("run.send", conversation=v, text="BASH echo one")
        q = self.c.wait("question", v)["question"]
        self.c.ask("run.send", conversation=v, text="and this")
        self.c.ask("run.answer", conversation=v, request=q["request"], decision="allow")
        self.c.wait("finished", v)
        self.c.wait("finished", v)
        self.assertEqual(self.turns()[-1]["prompt"], "and this")

    def test_sign_in(self):
        (self.own / "signed-in").unlink()
        terminal = self.d.home / ".local/bin/xdg-terminal-exec"
        terminal.write_text(f"#!/bin/sh\ncp \"$1\" '{self.d.home}/opened'\n")
        terminal.chmod(0o755)
        v = self.c.new(self.d.work)
        said = self.c.run(v, "hello")[-1]["content"]
        self.assertFalse((self.own / "turns.jsonl").exists())
        self.assertIn("sign", said)


if __name__ == "__main__":
    unittest.main()
