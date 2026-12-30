"""The agent's browser, without a window: the tool against pages from a server here."""
import json
import os
import subprocess
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from harness import Client, Daemon
from test_assistant import SessionCase

PAGE = """<!doctype html><title>Shop</title><style>body{font:16px sans-serif}.cover{position:relative}</style>
<h1>Shop</h1><p>Welcome</p>
<a href="/second">Second page</a>
<button id="buy" onclick="this.textContent=event.isTrusted?'Bought for real':'Faked'">Buy</button>
<input id="name" placeholder="Name" onkeydown="if(event.key=='Enter')document.getElementById('out').textContent='Hello '+this.value+' '+event.isTrusted">
<select id="size"><option>Small</option><option>Large</option></select>
<input type="file" id="file" onchange="var r=new FileReader();r.onload=()=>document.getElementById('out').textContent='Got '+this.files[0].name+': '+r.result;r.readAsText(this.files[0])">
<p id="out"></p><div id="host"></div><iframe src="/frame"></iframe>
<script>document.getElementById('host').attachShadow({mode:'open'}).innerHTML='<button onclick="this.textContent=\\'Shadow pressed\\'">In shadow</button>';
console.log('ready', {a:1,b:[2,3]}); fetch('/missing');</script><div style="height:3000px"></div><p>The bottom</p>"""


class Site(BaseHTTPRequestHandler):
    agents = []

    def log_message(self, *args):
        pass

    def do_GET(self):
        Site.agents.append(self.headers["User-Agent"])
        body, status, extra = "<p>Not here</p>", 404, {}
        if self.path == "/":
            body, status = PAGE, 200
        elif self.path == "/second":
            body, status = "<title>Second</title><p>Second page here</p><script>setTimeout(()=>{undefinedThing()},50)</script>", 200
        elif self.path == "/frame":
            body, status = "<button onclick=\"this.textContent='Frame pressed'\">In frame</button>", 200
        elif self.path == "/file":
            body, status, extra = "data!", 200, {"Content-Disposition": 'attachment; filename="report.txt"'}
        elif self.path == "/dialogs":
            body, status = "<p id=o></p><script>alert('Careful');o.textContent=confirm('Sure?')+'/'+prompt('Who?','me')</script>", 200
        elif self.path == "/csp":
            body, status, extra = "<p>Strict</p>", 200, {"Content-Security-Policy": "script-src 'self'"}
        elif self.path == "/leak":
            body, status = f"<iframe src='file://{os.environ['HOME']}/.ssh/id'></iframe><p>Leak page</p>", 200
        data = body.encode()
        self.send_response(status)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        for name, value in extra.items():
            self.send_header(name, value)
        self.end_headers()
        self.wfile.write(data)


def children(pid):
    out = subprocess.run(["pgrep", "-P", str(pid)], capture_output=True, text=True).stdout.split()
    return [p for c in out for p in (c, *children(c))]


class BrowserCase(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.d = Daemon()
        cls.c = Client()
        cls.d.configure(cls.c)
        cls.site = ThreadingHTTPServer(("127.0.0.1", 0), Site)
        cls.site.daemon_threads = True
        threading.Thread(target=cls.site.serve_forever, daemon=True).start()
        cls.url = f"http://localhost:{cls.site.server_port}"
        if not cls.c.ask("hello")["settings"].get("browserAvailable"):
            cls.tearDownClass()
            raise unittest.SkipTest("no WebKitGTK")

    @classmethod
    def tearDownClass(cls):
        cls.c.client.close()
        cls.d.close()
        cls.site.shutdown()

    def setUp(self):
        self.conversation = self.c.new(self.d.work)

    def tearDown(self):
        self.c.ask("conversation.delete", conversation=self.conversation)

    def do(self, action, **args):
        items = self.c.run(self.conversation, "TOOL browser " + json.dumps({"action": action, **args}))
        return next(i for i in items if i["type"] == "tool")["result"]

    def ref(self, text, page):
        line = next(x for x in page.splitlines() if text in x and "[" in x)
        return int(line[line.index("[") + 1:line.index("]", line.index("["))])

    def host(self):
        return subprocess.run(["pgrep", "-f", f"browser_host.*{self.d.runtime}"], capture_output=True, text=True).stdout.split()


class PagesTest(BrowserCase):
    def test_reading_and_using_a_page(self):
        page = self.do("open", url=self.url)
        self.assertIn("Page: Shop", page)
        self.assertIn("viewport 1280×800", page)
        self.assertIn("404", page)  # The failed fetch.
        page = self.do("click", ref=self.ref("Buy", page))
        self.assertIn("Bought for real", page)
        page = self.do("click", ref=self.ref("In shadow", page))
        self.assertIn("Shadow pressed", page)
        page = self.do("click", ref=self.ref("In frame", page))
        self.assertIn("Frame pressed", page)
        page = self.do("type", ref=self.ref("Name", page), text="Zoë", submit=True)
        self.assertIn("Hello Zoë true", page)
        page = self.do("type", ref=self.ref("Small", page), text="Large")
        self.assertEqual(self.do("eval", script="document.getElementById('size').value"), "Large")
        self.assertIn("The bottom", self.do("scroll", direction="bottom"))
        self.assertNotIn("Scroll: 0 of", self.do("snapshot"))
        page = self.do("scroll", direction="top")
        page = self.do("click", ref=self.ref("Second page", page))
        self.assertIn("Second page here", page)
        time.sleep(.2)
        log = self.do("console")
        self.assertIn("undefinedThing", log)
        self.assertNotIn('{"a":1,"b":[2,3]}', log)
        self.assertRegex(self.do("console", all=True), r'ready \{"a":1,"b":\[2,3\]\} \(')
        self.assertIn("Page: Shop", self.do("back"))
        self.assertIn("no previous page", self.do("back") + self.do("back"))

    def test_scripts_waiting_and_errors(self):
        self.do("open", url=self.url + "/second")
        self.assertIn("42", self.do("eval", script="new Promise(r=>setTimeout(()=>r({n:42}),300))"))
        self.assertIn("nothingHere", self.do("eval", script="nothingHere.x"))
        self.do("eval", script="setTimeout(()=>document.body.append('Finally'),600);1")
        self.assertNotIn("Error", self.do("wait", text="Finally"))
        self.do("open", url=self.url + "/csp")
        self.assertIn("7", self.do("eval", script="3+4"))
        for port in (1, 59999):  # One no browser opens, and one nothing listens on.
            self.assertIn("Failed to load", self.do("open", url=f"http://localhost:{port}/"))
        page = self.do("open", url=self.url + "/dialogs")
        self.assertIn("true/me", page)
        self.assertIn("[alert] Careful", page)
        self.assertIn("unknown key", self.do("press", key="Nonsense"))

    def test_window_sizes_and_agents(self):
        self.do("open", url=self.url)
        self.assertNotIn("Mobile", Site.agents[-1])
        self.assertIn("390×844 CSS px, with a mobile", self.do("resize", device="phone"))
        self.assertEqual(self.do("eval", script="innerWidth+'x'+innerHeight+/Mobile/.test(navigator.userAgent)"), "390x844true")
        self.assertIn("700×500", self.do("resize", width=700, height=500))
        self.do("resize", device="default")
        self.assertEqual(self.do("eval", script="innerWidth+'x'+innerHeight"), "1280x800")

    def test_screenshot_reaches_the_model(self):
        self.do("open", url=self.url)
        self.assertIn("1024×640", self.do("screenshot"))
        self.assertIn("data:image/jpeg", json.dumps(self.d.llm.RequestHandlerClass.requests[-1]))
        self.assertIn("Bought for real", self.do("click", **self.point("#buy", 1024 / 1280)))

    def point(self, selector, scale):
        x, y = json.loads(self.do("eval", script=f"(()=>{{var r=document.querySelector('{selector}').getBoundingClientRect();"
                                                 "return JSON.stringify([r.x+r.width/2,r.y+r.height/2])})()"))
        return {"x": round(x * scale), "y": round(y * scale)}

    def test_files_both_ways(self):
        (self.d.work / "up.txt").write_text("contents")
        page = self.do("open", url=self.url)
        n = next(i for i, x in enumerate(page.splitlines()) if "file" in x.lower() and "[" in x)
        ref = self.ref(page.splitlines()[n], page)
        self.assertIn("Got up.txt: contents", self.do("upload", ref=ref, paths=["up.txt"]) + self.do("snapshot"))
        self.do("open", url=self.url + "/file")
        time.sleep(.5)
        self.assertIn("report.txt (5 bytes)", self.do("console", all=True))
        self.assertEqual((self.d.home / "Downloads/report.txt").read_text(), "data!")

    def test_local_files_follow_protection(self):
        (self.d.work / "page.html").write_text("<p>From disk</p>")
        ssh = self.d.home / ".ssh"
        ssh.mkdir(exist_ok=True)
        (ssh / "id").write_text("TOPSECRET")
        os.symlink(ssh / "id", self.d.work / f"link-{self.conversation}.txt")
        self.assertIn("From disk", self.do("open", url=f"file://{self.d.work}/page.html"))
        for path in (ssh / "id", self.d.work / f"link-{self.conversation}.txt", self.d.home / ".config/agentic-desktop/settings.json"):
            page = self.do("open", url=f"file://{path}")
            self.assertNotIn("TOPSECRET", page)
            self.assertIn("protected", page)
        self.do("open", url=self.url + "/leak")
        self.assertNotIn("TOPSECRET", self.do("snapshot"))
        self.assertIn("Leak page", self.do("snapshot"))

    def test_self_signed_certificates_only_here(self):
        import ssl
        cert = self.d.home / "cert.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2", "-subj", "/CN=localhost", "-addext",
                        "subjectAltName=DNS:localhost", "-keyout", str(cert) + ".key", "-out", str(cert)], check=True, capture_output=True)
        server = ThreadingHTTPServer(("0.0.0.0", 0), Site)
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.load_cert_chain(cert, str(cert) + ".key")
        server.socket = context.wrap_socket(server.socket, server_side=True)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            self.assertIn("Second page here", self.do("open", url=f"https://localhost:{server.server_port}/second"))
            self.assertIn("self-signed", self.do("console", all=True))
            # Another loopback address stands in for a host that is not "localhost".
            page = self.do("open", url=f"https://127.0.0.2:{server.server_port}/second")
            self.assertIn("certificate", page)
            self.assertNotIn("Second page here", page)
        finally:
            server.shutdown()


class SecretsTest(SessionCase):
    keyring = True

    def test_typing_a_secret(self):
        site = ThreadingHTTPServer(("127.0.0.1", 0), Site)
        threading.Thread(target=site.serve_forever, daemon=True).start()
        self.addCleanup(site.shutdown)
        self.c.ask("secrets.save", name="SHOP", value="hunter2x", note="", login="", new=True)
        c = self.c.new(self.d.work)

        def do(allow=False, **args):
            before = len(self.c.items.get(c, []))
            self.c.ask("run.send", conversation=c, text="TOOL browser " + json.dumps(args))
            if allow:
                q = self.c.wait("question", c)["question"]
                self.assertEqual((q["kind"], q["use"]), ("use-secret", "browser"))
                self.c.ask("run.answer", conversation=c, request=q["request"], decision="allow", value=None)
            self.c.wait("finished", c)
            return next(i for i in self.c.items[c][before:] if i["type"] == "tool")["result"]
        page = do(action="open", url=f"http://localhost:{site.server_port}/")
        line = next(x for x in page.splitlines() if "Name" in x)
        do(allow=True, action="type", ref=int(line[line.index("[") + 1:line.index("]")]), text="{{secret:SHOP}}")
        self.assertEqual(do(action="eval", script="document.getElementById('name').value.length"), "8")
        self.assertNotIn("hunter2x", do(action="snapshot"))
        self.assertNotIn("hunter2x", json.dumps(self.d.llm.RequestHandlerClass.requests))


class LifeTest(BrowserCase):
    def test_process_comes_and_goes(self):
        self.assertEqual(self.host(), [])
        self.do("open", url=self.url)
        host = self.host()
        self.assertTrue(host)
        family = [p for h in host for p in (h, *children(h))]
        other = self.c.new(self.d.work)
        self.c.run(other, "TOOL browser " + json.dumps({"action": "open", "url": self.url + "/second"}))
        self.assertEqual(len(self.c.ask("browser.list")), 2)
        self.assertIn("Page: Shop", self.do("snapshot"))
        self.c.ask("conversation.delete", conversation=other)
        self.assertEqual(self.host(), host)
        self.c.ask("browser.close", browser=self.conversation)
        self.assertEqual(self.c.ask("browser.list"), [])
        end = time.monotonic() + 5
        while any(Path("/proc", p).exists() for p in family) and time.monotonic() < end:
            time.sleep(.05)
        self.assertEqual([p for p in family if Path("/proc", p).exists()], [])
        self.assertEqual((self.d.home / ".local/share/agentic-desktop/browser").stat().st_mode & 0o777, 0o700)

    def test_sub_agents_have_their_own(self):
        self.do("open", url=self.url)
        before = len(self.c.events)
        prompt = "TOOL browser " + json.dumps({"action": "open", "url": self.url + "/second"})
        self.c.run(self.conversation, "TOOL agent " + json.dumps({"description": "Look at the second page", "prompt": prompt}))
        self.c.pump(lambda: self.c.events[-1]["event"] == "browsers" and len(self.c.events[-1]["list"]) == 1)
        most = max((e["list"] for e in self.c.events[before:] if e["event"] == "browsers"), key=len)
        self.assertEqual({b.get("label"): b["url"] for b in most},
                         {None: self.url + "/", "Look at the second page": self.url + "/second"})
        self.assertIn("Page: Shop", self.do("snapshot"))

    def test_ends_with_the_background_process(self):
        self.do("open", url=self.url)
        self.c.run(self.conversation, f"RUN sleep 718.{os.getpid()} >/dev/null 2>&1 & echo")
        family = [p for h in self.host() for p in (h, *children(h))]
        self.assertTrue(os.popen(f"pgrep -x -f 'sleep 718.{os.getpid()}'").read())
        subprocess.run(["pkill", "-9", "-f", f"user.home={self.d.home} "])  # Without a chance to clean up.
        end = time.monotonic() + 5
        while any(Path("/proc", p).exists() for p in family) and time.monotonic() < end:
            time.sleep(.05)
        self.assertEqual([p for p in family if Path("/proc", p).exists()], [])
        self.assertEqual(os.popen(f"pgrep -x -f 'sleep 718.{os.getpid()}'").read(), "")
        type(self).c = Client()

    def test_not_offered_when_switched_off(self):
        self.c.ask("settings.set", browser=False)
        try:
            self.c.run(self.conversation, "hi")
            self.assertNotIn('"browser"', json.dumps(self.d.llm.RequestHandlerClass.requests[-1]["tools"]))
        finally:
            self.c.ask("settings.set", browser=True)


class ServersTest(BrowserCase):
    def shell(self, command):
        return next(i for i in self.c.run(self.conversation, "RUN " + command) if i["type"] == "tool")["result"]

    def running(self):
        return subprocess.run(["pgrep", "-x", "-f", f"sleep 717.{os.getpid()}"], capture_output=True, text=True).stdout.split()

    def test_a_server_outlives_its_command(self):
        (self.d.work / "index.html").write_text("<p>Served from the shell</p>")
        port = self.site.server_port + 1 if self.site.server_port < 65000 else 40123
        self.shell(f"python3 -m http.server {port} --bind 127.0.0.1 > server.log 2>&1 & echo $! > pid; "
                   f"for i in $(seq 100); do (: < /dev/tcp/127.0.0.1/{port}) 2>/dev/null && break; sleep .1; done")
        self.assertIn("Served from the shell", self.do("open", url=f"localhost:{port}"))
        self.assertIn("http.server", self.shell("ps -o args= -p $(cat pid)"))
        self.assertIn("stopped", self.shell("kill $(cat pid) && sleep .3; kill -0 $(cat pid) 2>/dev/null || echo stopped"))

    def test_ends_with_the_conversation(self):
        self.shell(f"sleep 717.{os.getpid()} >/dev/null 2>&1 & echo")
        self.assertTrue(self.running())
        other = self.c.new(self.d.work)
        items = self.c.run(other, "RUN ps ax -o args | grep -c '^sleep 71[7]'")
        self.assertIn("0", next(i for i in items if i["type"] == "tool")["result"])
        self.c.ask("conversation.delete", conversation=other)
        self.assertTrue(self.running())
        self.c.ask("conversation.delete", conversation=self.conversation)
        time.sleep(.3)
        self.assertEqual(self.running(), [])
        self.conversation = self.c.new(self.d.work)

    def test_stop_ends_only_the_running_command(self):
        self.shell(f"sleep 717.{os.getpid()} >/dev/null 2>&1 & echo")
        self.c.ask("run.send", conversation=self.conversation, text=f"RUN sleep 62.{os.getpid()} & sleep 62.{os.getpid()}")
        time.sleep(.8)
        self.c.ask("run.stop", conversation=self.conversation)
        self.c.wait("finished", self.conversation)
        time.sleep(.2)
        self.assertEqual(os.popen(f"pgrep -x -f 'sleep 62.{os.getpid()}'").read(), "")
        self.assertTrue(self.running())


class WindowTest(BrowserCase):
    """What the window shows of it."""

    @classmethod
    def setUpClass(cls):
        super().setUpClass()
        from screens import Screen, offscreen
        os.environ["G_DEBUG"] = "fatal-criticals"
        cls.server = offscreen()
        cls.s = Screen()
        cls.w = cls.s.window
        cls.views = cls.w.browser

    @classmethod
    def tearDownClass(cls):
        super().tearDownClass()
        from screens import stop
        stop(cls.server)

    def setUp(self):
        import sys
        import traceback
        self.errors = []
        sys.excepthook = lambda *e: self.errors.append("".join(traceback.format_exception(*e)))
        self.addCleanup(lambda: self.assertEqual(self.errors, []))
        super().setUp()
        self.w.open(self.conversation)
        self.s.until(lambda: self.w.current == self.conversation)

    def js(self, script):
        return self.do("eval", script=script)

    def page_shown(self):
        page = (self.views._full if self.views.mode == "full" else self.views._float).page.view
        self.s.until(lambda: page._shape() and page._layers)
        self.s.wait(.6)
        return page

    def test_watching_and_using_it(self):
        self.s.until(lambda: not self.views.list)
        self.assertTrue(self.views.button.get_visible())
        clients = os.popen(f"ss -x | grep -c {self.d.runtime}/agent-test").read()
        self.do("open", url=self.url)
        self.s.until(lambda: self.views.list)
        self.assertLessEqual(int(os.popen(f"ss -x | grep -c {self.d.runtime}/agent-test").read()), int(clients))  # No window of its own.
        for pid in self.host():
            for p in children(pid):
                try:
                    self.assertNotIn("WAYLAND_DISPLAY", Path("/proc", p, "environ").read_text())
                except OSError:
                    pass
        self.views.toggle()
        page = self.page_shown()
        self.assertEqual(self.js("innerWidth+'x'+innerHeight"), f"{page.get_width()}x{page.get_height()}")
        x, y = json.loads(self.js("(()=>{var r=document.getElementById('buy').getBoundingClientRect();return JSON.stringify([r.x+9,r.y+9])})()"))
        page._send(button=(1, True, x, y))
        page._send(button=(1, False, x, y))
        self.s.wait(.4)
        self.assertEqual(self.js("document.getElementById('buy').textContent"), "Bought for real")
        self.js("document.getElementById('name').focus()")
        page._send(text="Olá ção")
        self.s.wait(.4)
        page._send(paste=" e mais")
        self.s.wait(.4)
        self.assertEqual(self.js("document.getElementById('name').value"), "Olá ção e mais")
        from screens import Keyboard
        self.w.present()
        page.grab_focus()
        keyboard = Keyboard()
        for keys in (("a",), ("End",), ("Shift_L", "b"), ("BackSpace",), ("c",)):
            keyboard.press(*keys)
            self.s.wait(.2)
        self.assertRegex(self.js("document.getElementById('name').value"), r"^Olá ção e mais?a?c$")
        page._send(scroll=(0, 300, True))
        self.s.wait(.5)
        self.assertGreater(int(self.js("Math.round(scrollY)")), 100)
        self.do("resize", device="phone")
        self.s.until(lambda: page._shape() == (390, 844))
        self.views.show("float")
        self.assertIsNone(self.w.panel.current)
        page = self.page_shown()
        self.assertEqual(self.js("innerWidth"), "390")
        self.w.call("browser.close", browser=self.conversation)
        self.s.until(lambda: not self.views.mode and not self.views.list)

    def test_opened_by_the_user_first(self):
        self.w.new()
        self.assertIsNone(self.w.current)
        self.views.button.emit("clicked")
        self.s.until(lambda: self.views.mode == "full" and self.views.list and self.w.current)
        address = self.views._full._address
        address.set_text(self.url)
        address.emit("activate")
        self.page_shown()
        self.assertTrue(self.views._browser()["url"].startswith(self.url))
        self.w.call("browser.close", browser=self.w.current)
        self.s.until(lambda: not self.views.mode)

    def test_with_the_mouse(self):
        from gi.repository import GLib, Graphene
        from screens import Keyboard
        self.s.until(lambda: not self.views.list)
        self.do("open", url=self.url)
        self.do("resize", device="desktop")
        self.s.until(lambda: self.views.list)
        self.w.maximize()
        self.views.show("float")
        page = self.page_shown()
        view = self.views._float
        device = Keyboard()
        device.press("Escape")  # Wakes the display.
        self.s.wait(1)
        top = 1000 - self.w.get_height()  # The desktop's own bar.

        def move(dx, dy):
            device._call(device.path, ".Session", "NotifyPointerMotionRelative", GLib.Variant("(dd)", (dx, dy)))
            self.s.wait(.15)

        def button(down):
            device._call(device.path, ".Session", "NotifyPointerButton", GLib.Variant("(ib)", (0x110, down)))
            self.s.wait(.15)

        def go(widget, x, y):
            _, point = widget.compute_point(self.w, Graphene.Point().init(x, y))
            for _ in range(3):
                move(-3000, -3000)
            move(point.x, point.y + top)

        def where():
            return view.rectangle(self.w.body.get_width(), self.w.body.get_height())
        before = where()
        go(view, 80, 20)
        button(True)
        move(-60, 40)
        move(-60, 40)
        button(False)
        after = where()
        self.assertAlmostEqual(before[0] - after[0], 120, delta=6)
        self.assertAlmostEqual(after[1] - before[1], 80, delta=6)
        go(view, after[2] - 10, after[3] - 10)
        button(True)
        move(60, 40)
        move(40, 20)
        button(False)
        self.assertGreater(where()[2], after[2] + 60)
        self.assertEqual(where()[:2], after[:2])
        x, y = json.loads(self.js("(()=>{var r=document.getElementById('buy').getBoundingClientRect();return JSON.stringify([r.x+9,r.y+9])})()"))
        scale, left = page._place()
        go(page, left + x * scale, y * scale)
        button(True)
        button(False)
        self.assertEqual(self.js("document.getElementById('buy').textContent"), "Bought for real")
        self.w.unmaximize()
        self.views.show(None)

    def test_several_browsers(self):
        self.do("open", url=self.url)
        other = self.c.new(self.d.work)
        self.c.run(other, "TOOL browser " + json.dumps({"action": "open", "url": self.url + "/second"}))
        self.s.until(lambda: len(self.views.list) == 2)
        self.views.show("full")
        full = self.views._full
        self.assertTrue(full._chips_scroll.get_visible())
        self.assertEqual(self.views.shown, self.conversation)
        full._choose(None, other)
        self.assertEqual(full._address.get_text(), self.url + "/second")
        self.c.ask("conversation.delete", conversation=other)
        self.s.until(lambda: self.views.shown == self.conversation and not full._chips_scroll.get_visible())
        self.w.panel.close()
        self.s.until(lambda: self.views.mode is None)


if __name__ == "__main__":
    unittest.main()
