"""The 3D designs in the window: the agent makes one, it comes up beside the chat. Usage: screens_design.py FOLDER [light|dark]
Also a test: it fails when the panel does not follow. Needs what test_design3d.py needs."""
import json
import os
import shutil
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
LIB = os.environ.get("DESIGN3D_LIB") or str(Path.home() / ".cache/agentic-desktop-tests/design3d-lib")
os.environ["DESIGN3D_LIB"] = LIB

from harness import Client, Daemon  # noqa: E402
from screens import Screen, offscreen, stop  # noqa: E402

PLAN = {"purpose": "Let a lever swing on a base", "moves": True, "carries_load": True, "placed": "stands", "if_it_breaks": "damage",
        "guesses": ["the lever is pushed with one finger", "the pin is 5 mm thick"], "holds": [], "bought": [{"name": "Pin", "size": "5 mm", "source": "guess"}],
        "loads": [{"name": "finger", "newtons": 20, "toward": "down", "from": "a finger"}, {"name": "knock", "newtons": 30, "toward": "sideways", "from": "a hand that slips"}],
        "numbers": [{"what": "travel", "value": "30 deg", "how": "measured on the drawing"}], "material": "PETG", "print_side": "bottom down", "target": 2}


def main():
    out = Path(sys.argv[1])
    out.mkdir(parents=True, exist_ok=True)
    name = "dark" if sys.argv[2:] == ["dark"] else "light"
    d = Daemon()
    os.environ["DESIGN3D_HOME"] = str(d.home / "3d-designs")
    shutil.copytree(ROOT.parent / "plugins/design3d", d.home / ".agent/plugins/design3d")
    server = None
    try:
        c = Client()
        d.configure(c)
        c.ask("plugin.setup", id="design3d")
        c.pump(lambda: [e for e in c.events if e["event"] == "plugin.log" and "ok" in e], 60)
        assert c.ask("plugin.views")[0]["id"] == "design3d"
        server = offscreen()
        s = Screen()
        from gi.repository import Adw
        Adw.StyleManager.get_default().set_color_scheme(Adw.ColorScheme.FORCE_DARK if name == "dark" else Adw.ColorScheme.FORCE_LIGHT)
        w = s.window
        w.set_default_size(1440, 900)
        conversation = c.new(d.work)
        w.open(conversation)
        s.until(lambda: w.views.button.get_visible() and w.has_room)

        def tool(tool_name, **args):
            return [i for i in c.run(conversation, f"TOOL mcp__design3d__{tool_name} " + json.dumps({"design": "hinge", **args})) if i["type"] == "tool"][-1]["result"]

        def js(script):
            answer = []
            w.views.web.evaluate_javascript(script, -1, None, None, None, lambda v, r: answer.append(v.evaluate_javascript_finish(r).to_string()))
            s.until(lambda: answer)
            return answer[0]

        def until(script, seconds=25):
            for _ in range(seconds * 5):
                if js(f"String(!!({script}))") == "true":
                    return
                s.wait(.2)
            raise AssertionError(script + "\n" + js("document.body.innerText"))
        tool("plan", title="Hinge", **PLAN)
        s.until(lambda: w.panel.current == "view" and w.views._address)
        until("document.querySelector('.stages')")
        s.save(out / f"{name}-design-0-plan.png")
        files = sorted((ROOT / "tests/designs/hinge").iterdir(), key=lambda f: (".asm" in f.name) + 2 * (".txt" in f.name))
        for f in files:
            tool("write", file=f.name, content=f.read_text())
        until("window.design3d&&design3d.ready()&&document.title==='Hinge'&&design3d.state.view.instances.length>1")
        print("canvas", js("(()=>{const g=document.createElement('canvas').getContext('webgl2'),e=g&&g.getExtension('WEBGL_debug_renderer_info');return g?g.getParameter(e?e.UNMASKED_RENDERER_WEBGL:g.RENDERER):'none'})()"), js("innerWidth+'x'+innerHeight"))
        s.save(out / f"{name}-design-1-model.png")
        print("title:", w.panel._title.get_text(), "|", w.panel._subtitle.get_text())
        js("[...document.querySelectorAll('#tabs button')].find(b=>b.textContent==='Plan').click();'x'")
        s.save(out / f"{name}-design-2-plan.png")
        # A comment on a face goes into the chat.
        js("[...document.querySelectorAll('#tabs button')].find(b=>b.textContent==='Model').click();var k=document.getElementById('canvas'),r=k.getBoundingClientRect();for(const t of ['pointerdown','pointerup'])k.dispatchEvent(new PointerEvent(t,{clientX:r.left+r.width/2,clientY:r.top+r.height/2}));'x'")
        until("!document.getElementById('picked').hidden")
        s.save(out / f"{name}-design-3-face.png")
        js("document.querySelector('#picked textarea').value='make this thicker';document.querySelector('#picked button.main').click();'x'")
        s.until(lambda: any("make this thicker" in (i.get("content") or "") for i in w.chat.items if i["type"] == "user"))
        print("sent:", [i["content"] for i in w.chat.items if i["type"] == "user"][-1])
        s.until(lambda: not w._running)
        # A file to print, saved like any download.
        w.views.web.load_uri(w.views._address + "d/hinge/api/file?format=stl")
        saved = d.home / "hinge.stl"
        s.until(lambda: saved.exists() and saved.stat().st_size > 1000)
        # Closed by the user: it stays closed until it is asked for.
        process = w.views._process
        w.panel.close()
        s.wait(1.5)
        assert process.get_identifier() is None, "its program goes on"
        c.wait("finished", conversation)  # The run that the comment started.
        tool("measure", what=["mass"])
        s.wait(.5)
        assert w.panel.current is None
        tool("show")
        s.until(lambda: w.panel.current == "view" and w.views._address)
        until("window.design3d&&design3d.ready()")
        s.save(out / f"{name}-design-4-show.png")
        w.views._back.emit("clicked")
        until("document.querySelector('.list a')")
        s.save(out / f"{name}-design-5-list.png")
        js("document.querySelector('.list a').click();'x'")
        until("window.design3d&&design3d.ready()")
        # Another use of the same view, and back.
        page = d.work / "x.docx"
        shutil.copy(next((ROOT / "tests/office").glob("*.docx")), page)
        w.open_file(str(page))
        s.until(lambda: w.panel.current == "files")
        s.wait(2)
        s.save(out / f"{name}-design-6-office.png")
        w.views.toggle()
        s.until(lambda: w.panel.current == "view" and w.views._address)
        until("window.design3d&&design3d.ready()")
        s.save(out / f"{name}-design-7-again.png")
        w.set_default_size(420, 760)
        s.wait(.6)
        s.save(out / f"{name}-design-8-narrow.png")
        print("ok")
    finally:
        d.close()
        if server:
            stop(server)


if __name__ == "__main__":
    main()
