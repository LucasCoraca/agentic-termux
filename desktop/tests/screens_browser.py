"""Pictures of the agent's browser in the window. Usage: screens_browser.py FOLDER [light|dark]"""
import http.server
import json
import sys
import threading
from pathlib import Path

from harness import Client, Daemon
from screens import Screen, offscreen, stop

SHOP = """<!doctype html><meta name=viewport content="width=device-width"><title>Corner Café</title>
<style>*{box-sizing:border-box}body{margin:0;font:16px system-ui;color:#23201c;background:#fbf8f3}
header{background:#3d2b1f;color:#fff;padding:28px 32px}h1{margin:0;font:600 30px Georgia,serif}
main{display:grid;grid-template-columns:repeat(auto-fill,minmax(210px,1fr));gap:18px;padding:26px 32px}
article{background:#fff;border:1px solid #e7dfd3;border-radius:12px;padding:18px}b{display:block;font-size:18px;margin-bottom:6px}
.pic{height:90px;border-radius:8px;margin-bottom:14px}button{background:#b5532a;color:#fff;border:0;border-radius:8px;padding:9px 16px;font-size:15px;margin-top:12px}
select{font-size:15px;padding:6px}</style>
<header><h1>Corner Café</h1>Fresh every morning <select><option>Pick up<option>Deliver<option>Eat here</select></header><main>
<article><div class=pic style="background:#d9a066"></div><b>Espresso</b>Short and strong<br><button onclick="this.textContent='Added'">€ 1.80</button></article>
<article><div class=pic style="background:#8fae7e"></div><b>Matcha latte</b>With oat milk<br><button>€ 4.20</button></article>
<article><div class=pic style="background:#c77b6b"></div><b>Berry tart</b>Baked today<br><button>€ 3.90</button></article>
<article><div class=pic style="background:#7d93b2"></div><b>Iced tea</b>Lemon and mint<br><button>€ 2.70</button></article></main>"""


class Site(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.end_headers()
        self.wfile.write(SHOP.encode())


def main():
    out = Path(sys.argv[1])
    out.mkdir(parents=True, exist_ok=True)
    name = "dark" if sys.argv[2:] == ["dark"] else "light"
    site = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Site)
    threading.Thread(target=site.serve_forever, daemon=True).start()
    d = Daemon()
    server = offscreen()
    try:
        c = Client()
        d.configure(c)
        s = Screen()
        from gi.repository import Adw
        Adw.StyleManager.get_default().set_color_scheme(Adw.ColorScheme.FORCE_DARK if name == "dark" else Adw.ColorScheme.FORCE_LIGHT)
        w = s.window
        w.set_default_size(1360, 820)

        def do(conversation, **args):
            return c.run(conversation, "TOOL browser " + json.dumps(args))
        conversation = c.new(d.work)
        w.open(conversation)
        url = f"localhost:{site.server_port}"
        do(conversation, action="open", url=url)
        s.until(lambda: w.browser.button.get_visible())
        w.browser.show("full")
        s.wait(1)
        do(conversation, action="click", ref=2)
        s.save(out / f"{name}-browser-1-panel.png")
        view = w.browser._full.page.view
        view._send(button=(1, True, 230, 80))
        view._send(button=(1, False, 230, 80))
        s.wait(.8)
        s.save(out / f"{name}-browser-2-menu.png")
        view._send(key=("Escape", True, 0))
        view._send(key=("Escape", False, 0))
        other = c.new(d.work)
        do(other, action="open", url=url + "/menu")
        do(conversation, action="resize", device="phone")
        s.wait(.5)
        s.save(out / f"{name}-browser-3-phone.png")
        do(conversation, action="resize", device="desktop")
        w.browser.show("float")
        s.wait(.8)
        s.save(out / f"{name}-browser-4-float.png")
        w.show_settings()
        from gi.repository import Adw, Gtk

        def find(widget):
            if isinstance(widget, Adw.SwitchRow) and widget.get_title() == "Browser tool":
                return widget
            child = widget.get_first_child()
            while child:
                if found := find(child):
                    return found
                child = child.get_next_sibling()
        s.wait(.5)
        find(w._dialog).child_focus(Gtk.DirectionType.TAB_FORWARD)
        s.wait(.5)
        s.save(out / f"{name}-browser-5-settings.png")
    finally:
        d.close()
        stop(server)
        site.shutdown()


if __name__ == "__main__":
    main()
