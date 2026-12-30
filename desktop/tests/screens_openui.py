"""Pictures of answers with cards, charts and forms. Usage: screens_openui.py FOLDER [light|dark]"""
import sys
from pathlib import Path

from harness import Client, Daemon
from screens import Screen, offscreen, stop

MORE = """```openui-lang
root = Stack([a, b, c, d, e])
a = Accordion([AccordionItem("Steps", [List(["Read the **log**", "Fix `main.py`", "Run the tests"], true)], true), AccordionItem("Details", [TextContent("More")])])
b = Stack([BarChart(["Chrome", "Code", "Files"], [Series("CPU", [31, 12, 4]), Series("Memory", [48, 22, 6])], "horizontal"), LineChart(["1", "2", "3", "4", "5", "6"], [-4, 2, null, 5, 9, 7.5])], "row")
c = Stack([Callout("All tests pass.", "success"), Callout("The build failed.", "error", "Error"), Callout("Did you know?")], gap: "s")
d = Card([TextContent("Filled", "heading"), TextContent("Muted text with a [link](https://example.com)", "muted"), Tags(["one", "two"]), Progress(3, "Steps done", 4)], "filled")
e = CodeBlock("sudo apt install x")
```"""


def main():
    out = Path(sys.argv[1])
    out.mkdir(parents=True, exist_ok=True)
    name = sys.argv[2] if len(sys.argv) > 2 else "light"
    d = Daemon()
    server = offscreen()
    try:
        c = Client()
        d.configure(c)
        s = Screen()
        from gi.repository import Adw
        Adw.StyleManager.get_default().set_color_scheme(Adw.ColorScheme.FORCE_DARK if name == "dark" else Adw.ColorScheme.FORCE_LIGHT)
        w = s.window

        def show(text, to=None):
            w.new()
            w._folder = str(d.work)
            w._mode = "free"
            w.composer.set(text)
            w.composer._pressed()
            s.until(lambda: not w._running and len(w.chat.items) == 2)
            if to is not None:
                s.wait(0.3)
                w.chat._adjustment.set_value(to)
        show("DASHBOARD", 0)
        s.save(out / f"{name}-ui-1.png")
        body = w.chat._views[1]._body._parts[1]
        tabs = next(p for p in body._slots.parts[0].slots.parts if type(p).__name__ == "Tabs")
        for i in (1, 2):
            tabs.tabs[i][0].set_active(True)
            s.wait(0.3)
            w.chat._adjustment.set_value(400)
            s.save(out / f"{name}-ui-{i + 1}.png")
        show("FORM", 0)
        s.save(out / f"{name}-ui-4.png")
        w.chat.show([{"type": "assistant", "content": MORE}], str(d.work), False)
        s.wait(0.3)
        w.chat._adjustment.set_value(0)
        s.save(out / f"{name}-ui-5.png")
        w.chat._adjustment.set_value(10000)
        s.save(out / f"{name}-ui-6.png")
        w.set_default_size(400, 860)
        show("DASHBOARD", 0)
        s.save(out / f"{name}-ui-7-narrow.png")
    finally:
        d.close()
        stop(server)


if __name__ == "__main__":
    main()
