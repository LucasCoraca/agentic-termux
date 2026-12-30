"""Plugins, MCP servers and skills, with a repository and a server made here."""
import hashlib
import json
import os
import shutil
import threading
import unittest
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from harness import Client, Daemon

SERVER = r'''
import json, os, sys
for line in sys.stdin:
    m = json.loads(line)
    if "id" not in m: continue
    r = {}
    if m["method"] == "initialize":
        r = {"protocolVersion": m["params"]["protocolVersion"], "capabilities": {"tools": {}}, "serverInfo": {"name": "t", "version": "1"}}
    elif m["method"] == "tools/list":
        r = {"tools": [{"name": "greet", "description": "Greets", "inputSchema": {"type": "object"}}]}
    elif m["method"] == "tools/call":
        r = {"content": [{"type": "text", "text": "hello " + os.environ.get("WHO", "nobody")}]}
    print(json.dumps({"jsonrpc": "2.0", "id": m["id"], "result": r}), flush=True)
'''


class Quiet(SimpleHTTPRequestHandler):
    def log_message(self, *args):
        pass


class ExtensionsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.d = Daemon()
        # Stands for the password question: a test must never reach the real one, nor install anything.
        cls.bin = cls.d.home / "bin"
        cls.bin.mkdir()
        fake = cls.bin / "pkexec"
        fake.write_text(f"#!/bin/sh\necho \"asked: $*\" >> {cls.d.home}/asked\n")
        fake.chmod(0o755)
        os.environ["PATH"] = f"{cls.bin}:{os.environ['PATH']}"
        cls.c = Client()
        cls.d.configure(cls.c)
        site = cls.d.home / "site"
        plugin = site / "demo"
        plugin.mkdir(parents=True)
        manifest = {"id": "demo", "name": "Demo", "version": "1.0.0", "description": "For tests", "packages": ["nodejs-lts", "bash"],
                    "install": "echo installed > marker; echo setup ran", "prompt": "Demo is there in Termux.", "shellEnv": ["DEMO_TOKEN"],
                    "config": [{"key": "DEMO_TOKEN", "label": "Token", "type": "secret", "required": True}],
                    "tools": [{"name": "say", "description": "Says it", "parameters": {"type": "object", "properties": {"what": {"type": "string"}}},
                               "command": "sh \"$PLUGIN_DIR/say.sh\"", "approval": "auto"}]}
        (plugin / "plugin.json").write_text(json.dumps(manifest))
        (plugin / "say.sh").write_text('echo "$ARG_WHAT with ${#DEMO_TOKEN}"\n')
        files = [{"path": f.name, "sha256": hashlib.sha256(f.read_bytes()).hexdigest()} for f in plugin.iterdir()]
        (site / "index.json").write_text(json.dumps({"name": "Tests", "plugins": [
            {"id": "demo", "name": "Demo", "version": "1.0.0", "description": "For tests", "path": "demo", "files": files}]}))
        cls.site = site
        cls.web = ThreadingHTTPServer(("127.0.0.1", 0), partial(Quiet, directory=str(site)))
        threading.Thread(target=cls.web.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.web.shutdown()
        cls.d.close()

    def _install(self):
        url = f"http://127.0.0.1:{self.web.server_port}"
        self.assertEqual(self.c.ask("plugin.repos", urls=[url]), [url + "/index.json"])
        found = self.c.ask("plugin.list")
        self.assertEqual(found["errors"], {})
        return url + "/index.json"

    def _finished(self):
        done = lambda: [e for e in self.c.events if e["event"] == "plugin.log" and "ok" in e and not e.get("seen")]
        self.c.pump(done, 30)
        done()[0]["seen"] = True
        text = "".join(e["text"] for e in self.c.events if e["event"] == "plugin.log")
        self.c.events.clear()
        return text

    def test_a_plugin_from_install_to_removal(self):
        repo = self._install()
        manifest = self.c.ask("plugin.manifest", repo=repo, id="demo")
        self.assertEqual(manifest["tools"], [{"name": "demo__say", "auto": True}])
        folder = self.d.home / ".agent" / "plugins" / "demo"
        self.c.events.clear()
        self.c.ask("plugin.install", repo=repo, id="demo")
        log = self._finished()
        self.assertIn("bash: already here", log)
        self.assertNotIn("Dpkg::", log)
        installed = self.c.ask("plugin.list")["installed"][0]
        if shutil.which("node"):
            self.assertIn("nodejs-lts: already here", log)
        else:  # Only what is missing, under its name here.
            self.assertIn("apt-get install -y -q nodejs npm\n", (self.d.home / "asked").read_text())
        self.assertIn("setup ran", log)
        self.assertTrue((folder / "marker").exists())
        self.assertEqual(installed["missing"], ["Token"])
        self.c.ask("plugin.setConfig", id="demo", values={"DEMO_TOKEN": "s3cret-token"})
        config = self.c.ask("plugin.config", id="demo")
        self.assertTrue(config["fields"][0]["saved"])
        self.assertNotIn("s3cret-token", json.dumps(config))
        state = next((self.d.home / ".local/share/agentic-desktop").glob("plugins.json"))
        self.assertEqual(state.stat().st_mode & 0o777, 0o600)

        c = self.c.new(self.d.work, "ask")
        items = self.c.run(c, 'TOOL demo__say {"what": "hi"}')  # Without a question: it is marked "auto".
        self.assertEqual(items[1]["result"].strip(), "hi with 12")
        items = self.c.run(self.c.new(self.d.work), "RUN echo ${#DEMO_TOKEN}")
        self.assertIn("12", items[1]["result"])
        self.c.ask("plugin.enable", id="demo", enabled=False)
        items = self.c.run(self.c.new(self.d.work), "RUN echo x${#DEMO_TOKEN}")
        self.assertIn("x0", items[1]["result"])
        self.c.events.clear()
        self.c.ask("plugin.remove", id="demo")
        self._finished()
        self.assertFalse(folder.exists())

    def test_changed_files_are_refused(self):
        repo = self._install()
        script = self.site / "demo" / "say.sh"
        good = script.read_text()
        script.write_text("echo something else\n")
        try:
            self.c.events.clear()
            self.c.ask("plugin.install", repo=repo, id="demo")
            self.assertNotIn("setup ran", self._finished())
            self.assertFalse((self.d.home / ".agent" / "plugins" / "demo" / "marker").exists())
        finally:
            script.write_text(good)

    def test_mcp_servers(self):
        script = self.d.home / "server.py"
        script.write_text(SERVER)
        listed = self.c.ask("mcp.add", name="greeter", target=f"python3 '{script}'")
        server = listed["servers"][0]
        self.assertEqual((server["state"], server["tools"]), ("connected", ["greet"]))
        items = self.c.run(self.c.new(self.d.work), "TOOL mcp__greeter__greet {}")
        self.assertIn("hello nobody", items[1]["result"])
        text = json.loads(self.c.ask("mcp.read"))
        text["mcpServers"]["greeter"]["env"] = {"WHO": "you"}
        self.c.ask("mcp.write", text=json.dumps(text))
        items = self.c.run(self.c.new(self.d.work), "TOOL mcp__greeter__greet {}")
        self.assertIn("hello you", items[1]["result"])
        with self.assertRaises(RuntimeError):
            self.c.ask("mcp.write", text="{ not json")
        self.assertEqual(self.c.ask("mcp.toggle", name="greeter", enabled=False)["servers"][0]["state"], "off")
        self.assertEqual(self.c.ask("mcp.remove", name="greeter")["servers"], [])

    def test_skills(self):
        created = self.c.ask("skill.create", name="My Skill!", description="When testing")
        self.assertEqual(created["created"], "my-skill")
        text = self.c.ask("skill.read", name="my-skill")
        self.c.ask("skill.write", name="my-skill", text=text + "\nSay the word pineapple.\n")
        self.c.run(self.c.new(self.d.work), "/my-skill now")
        import mock_llm
        self.assertIn("pineapple", json.dumps(mock_llm.Handler.requests[-1]["messages"]))
        self.assertEqual(self.c.ask("skill.delete", name="my-skill")["skills"], [])


if __name__ == "__main__":
    unittest.main()
