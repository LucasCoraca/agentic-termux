"""The 3D Designs plugin in the real app: set up, given to the agent, and the page of its view in a browser. The panel
itself is tried by screens_design.py.

Needs Node 20 or newer, and the plugin's downloads. Without them it is skipped, unless DESIGN3D_TEST_DOWNLOAD=1 allows
fetching them (about 20 MB) into ~/.cache/agentic-desktop-tests."""
import base64
import json
import os
import shutil
import subprocess
import time
import unittest
from pathlib import Path

import mock_llm
from harness import ROOT, Client, Daemon

PLUGIN = ROOT.parent / "plugins" / "design3d"
EXAMPLES = Path(__file__).parent / "designs"
LIB = os.environ.get("DESIGN3D_LIB") or str(Path.home() / ".cache/agentic-desktop-tests/design3d-lib")

PLAN = {"purpose": "Let a lever swing on a base", "moves": True, "carries_load": True, "placed": "stands", "if_it_breaks": "damage",
        "guesses": ["the lever is pushed with one finger", "the pin is 5 mm thick"], "holds": [], "bought": [{"name": "Pin", "size": "5 mm", "source": "guess"}],
        "loads": [{"name": "finger", "newtons": 20, "toward": "down", "from": "a finger"}, {"name": "knock", "newtons": 30, "toward": "sideways", "from": "a hand that slips"}],
        "numbers": [{"what": "travel", "value": "30 deg", "how": "measured on the drawing"}], "material": "PETG", "print_side": "bottom down", "target": 2}


class DesignTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if not shutil.which("node"):
            raise unittest.SkipTest("no node")
        if not os.path.exists(LIB):
            if not os.environ.get("DESIGN3D_TEST_DOWNLOAD"):
                raise unittest.SkipTest("the 3D kernel is not downloaded")
            subprocess.run(["node", PLUGIN / "setup.mjs"], env={**os.environ, "DESIGN3D_LIB": LIB}, check=True)
        os.environ["DESIGN3D_LIB"] = LIB
        cls.d = Daemon()
        os.environ["DESIGN3D_HOME"] = str(cls.d.home / "3d-designs")
        shutil.copytree(PLUGIN, cls.d.home / ".agent/plugins/design3d")
        cls.c = Client()
        cls.d.configure(cls.c)
        cls.c.ask("plugin.setup", id="design3d")
        done = lambda: [e for e in cls.c.events if e["event"] == "plugin.log" and "ok" in e]
        cls.c.pump(done, 60)
        cls.log = "".join(e["text"] for e in cls.c.events if e["event"] == "plugin.log")
        cls.conversation = cls.c.new(cls.d.work)
        cls.refused = cls.tool("write", design="hinge", file="base.part", content="partdown 3")
        cls.planned = cls.tool("plan", design="hinge", title="Hinge", **PLAN)
        for f in sorted((EXAMPLES / "hinge").iterdir(), key=lambda f: (".asm" in f.name) + 2 * (".txt" in f.name)):
            cls.written = cls.tool("write", design="hinge", file=f.name, content=f.read_text())

        # The page as the app gets it for its panel.
        spec = cls.c.ask("plugin.views")[0]
        cls.view = subprocess.Popen(["/usr/bin/env", *spec["command"]], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True, env={**os.environ, "HOME": str(cls.d.home), "XDG_STATE_HOME": str(cls.d.home / ".local/state")})
        cls.address = cls.view.stdout.readline().strip() + spec["path"].replace("{design}", "hinge")

    @classmethod
    def tearDownClass(cls):
        cls.view.stdin.close()
        cls.view.wait(10)
        cls.c.client.close()
        cls.d.close()

    @classmethod
    def raw(cls, name, **args):
        items = cls.c.run(cls.conversation, f"TOOL {name} {json.dumps(args)}")
        return [i for i in items if i["type"] == "tool"][-1]["result"]

    @classmethod
    def tool(cls, name, **args):
        return cls.raw(f"mcp__design3d__{name}", **args)

    def js(self, script):
        return self.raw("browser", action="eval", script=script)

    def until(self, script, seconds=20):
        end = time.monotonic() + seconds
        while "true" not in (last := self.js(f"!!({script})")):
            if time.monotonic() > end:
                raise AssertionError(f"{script} stayed {last}; console: {self.raw('browser', action='console', all=True)[-1500:]}")
            time.sleep(0.3)

    def shot(self, name):
        self.raw("browser", action="screenshot")
        folder = os.environ.get("DESIGN3D_SHOTS")
        images = [p["image_url"]["url"] for m in mock_llm.Handler.requests[-1]["messages"] if isinstance(m.get("content"), list) for p in m["content"] if p["type"] == "image_url"]
        self.assertTrue(images)
        if folder:
            Path(folder, name + ".png").write_bytes(base64.b64decode(images[-1].split(",", 1)[1]))

    def test_the_agent_has_the_tools_and_the_skill(self):
        self.assertIn("already here", self.log)
        request = mock_llm.Handler.requests[-1]
        names = [t["function"]["name"] for t in request["tools"]]
        self.assertIn("mcp__design3d__write", names)
        self.assertIn("3d-design", json.dumps(request["messages"][0]))
        self.assertIn("exact solids", json.dumps(request["messages"][0]))

    def test_answers_are_figures(self):
        self.assertIn("mass: 65.0", self.tool("measure", design="hinge", what=["mass"]))
        self.assertIn("base and lever overlap by", self.tool("check", design="hinge"))
        self.tool("plan", design="broken", **PLAN)
        self.assertIn("does NOT build", self.tool("write", design="broken", file="a.part", content='partdown 3\npart "A" {\n  sketch s on xy { o = rect([5, 5 mm]) }\n}'))
        self.assertIn("a.part:3", self.tool("open", design="broken"))

    def test_the_steps_are_kept(self):
        self.assertIn("starts with its plan", self.refused)
        self.assertIn("NEXT (step 5 of 19", self.planned)
        self.assertIn("NEXT (step 13 of 19", self.written)
        self.assertIn("in the app itself", self.tool("show", design="hinge"))
        self.assertIn("Not exported", self.tool("export", design="hinge", format="stl"))
        self.assertIn("Not finished", self.tool("finish", design="hinge"))

    def test_let_and_a_load_that_is_too_easy(self):
        part = 'partdown 3\npart "P" {\n  material "PLA"\n  let margin = 2 mm\n  a = box([20 mm + margin, 20 mm, 10 mm])\n}'
        self.tool("plan", design="probe", **PLAN)
        self.assertIn("It builds", self.tool("write", design="probe", file="p.part", content=part))
        for force, said in ((-1, "an inconclusive result"), (-3000, "an estimated pass"), (-30000, "FAIL")):
            self.tool("write", design="probe", file="t.test.txt", content=json.dumps({"part": "p.part", "hold": ["a.bottom"], "loads": [{"on": "a.top", "force": [0, 0, force]}], "target": 2}))
            self.assertIn(said, self.tool("stress", design="probe"))

    def test_viewer(self):
        address = self.address
        self.raw("browser", action="open", url=address)
        self.until("window.design3d&&design3d.ready()")
        self.assertIn("Hinge", self.js("document.title"))
        self.shot("model")
        # A size changed by hand: seen at once, saved only when kept, and told to the agent.
        self.js("var s=document.querySelector('input[type=range][aria-label=\"Fork gap\"]');s.value=26;s.onchange({target:s});1")
        self.until("design3d.state.now&&document.querySelector('#panel button.main')")
        self.assertIn("gap = 20 mm", self.tool("open", design="hinge", file="base.part"))
        self.js("dispatchEvent(new KeyboardEvent('keydown',{key:'z',ctrlKey:true}));1")
        self.until("!design3d.state.changes.length")
        self.js("var s=document.querySelector('input[type=range][aria-label=\"Fork gap\"]');s.value=26;s.onchange({target:s});1")
        self.until("design3d.state.now&&document.querySelector('#panel button.main')")
        self.js("document.querySelector('#panel button.main').click();1")
        self.until("!design3d.state.changes.length")
        refused = self.tool("write", design="hinge", file="base.part", content="partdown 3")
        self.assertIn("Fork gap (gap in base.part) from 20 to 26 mm", refused)
        self.assertIn("Not written", refused)
        self.assertIn("gap = 26 mm", self.tool("open", design="hinge", file="base.part"))
        # A face chosen on the picture.
        self.js("var c=document.getElementById('canvas'),r=c.getBoundingClientRect();for(const t of ['pointerdown','pointerup'])c.dispatchEvent(new PointerEvent(t,{clientX:r.left+r.width/2,clientY:r.top+r.height/2}));1")
        self.until("!document.getElementById('picked').hidden")
        self.shot("picked")
        self.js("document.querySelector('#picked textarea').value='Make this rounder';document.querySelector('#picked button.main').click();1")
        time.sleep(.5)
        self.assertRegex(self.tool("open", design="hinge"), r'commented: "Make this rounder" — about \w+ \(\w+\.part\)')
        # The mechanism moves by physics.
        self.js("[...document.querySelectorAll('#tabs button')].find(b=>b.textContent=='Try it').click();1")
        self.until("document.querySelector('#scenes button.main')&&!document.querySelector('#scenes button.main').disabled")
        self.js("document.querySelector('#scenes button.main').click();1")
        time.sleep(1.2)
        self.shot("try")
        self.until("document.querySelector('#panel [role=status] li')")
        self.assertIn("As expected", self.js("document.querySelector('#panel [role=status]').textContent"))

    def test_kernel(self):
        """Language, solids, joints, checks, stress and versions against figures worked out by hand."""
        script = Path(__file__).parent / "design3d/kernel.mjs"
        runs = [subprocess.Popen(["node", script, g], stderr=subprocess.PIPE, text=True) for g in ("language", "solids", "joints", "checks", "stress", "pulling", "printing", "versions")]
        for run in runs:
            said = run.communicate(timeout=90)[1]
            self.assertEqual(run.returncode, 0, said)

    def test_only_node_is_installed_for_it(self):
        script = ROOT / "daemon/src/main/resources/packages.sh"
        bin = self.d.home / "fake"
        bin.mkdir()
        # As on a computer without Node.
        (bin / "apt-get").write_text(script.read_text().replace("/usr/bin/dpkg-query", "false"))
        (bin / "apt-get").chmod(0o755)
        (bin / "pkexec").write_text("#!/bin/sh\necho \"asked: $*\"\n")
        (bin / "pkexec").chmod(0o755)
        for plugin, wanted in (("design3d", "-q nodejs\n"), ("other", "-q nodejs npm\n")):
            out = subprocess.run(["/bin/sh", bin / "apt-get", "install", "-y", "nodejs-lts"], capture_output=True, text=True,
                                 env={"PATH": str(bin), "PLUGIN_ID": plugin}).stdout
            self.assertTrue(out.endswith(wanted), out)

    def test_strangers_are_refused(self):
        address = self.address
        port, key = address.split(":")[2].split("/")[:2]
        code = lambda *a: subprocess.run(["curl", "-s", "-o", "/dev/null", "-w", "%{http_code}", *a], capture_output=True, text=True).stdout
        self.assertEqual(code(address), "200")
        self.assertEqual(code(f"http://127.0.0.1:{port}/"), "404")
        self.assertEqual(code("-H", "Host: evil.example", address), "403")
        self.assertEqual(code("-H", "Origin: https://evil.example", address + "api/state"), "403")
        self.assertEqual(code("--path-as-is", f"http://127.0.0.1:{port}/{key}/../../etc/passwd"), "404")


if __name__ == "__main__":
    unittest.main()
