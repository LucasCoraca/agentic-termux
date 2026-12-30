"""OpenUI Lang, and its programs as widgets."""
import os
import re
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "ui"))

import mock_llm
from agentic import openui_lang as lang
from agentic.openui_lang import Action, Evaluator, UiNode, parse, to_text
from harness import Client, Daemon
from screens import Screen, offscreen, stop


def evaluate(source):
    program = parse(source)
    assert not program.errors, program.errors
    return Evaluator(program, {})


class LanguageTest(unittest.TestCase):
    """The Android app's tests, and a few more."""

    def test_forward_references_and_state(self):
        e = evaluate('$compact = false\nroot = $compact ? compactView : fullView\ncompactView = TextContent("3 open")\n'
                     'fullView = Card([TextContent("3 open tickets")])\n')
        self.assertEqual(e.root().name, "Card")
        self.assertEqual(e.root().arg("children")[0].string("text"), "3 open tickets")
        e.state["compact"] = True
        self.assertEqual(e.root().string("text"), "3 open")

    def test_actions_keep_their_steps(self):
        e = evaluate('root = Stack([askBtn, saveBtn])\naskBtn = Button("Tell me more", @ToAssistant("Tell me more"))\n'
                     'saveBtn = Button("Save", Action([@Set($n, $n + 1), @Reset($note)]), "primary")\n$n = 0\n$note = "x"\n')
        ask, save = e.root().arg("children")
        self.assertEqual(ask.arg("action").steps[0].name, "ToAssistant")
        self.assertEqual(len(save.arg("action").steps), 2)
        self.assertEqual(save.string("variant"), "primary")

    def test_expressions(self):
        e = evaluate('rows = [{t: "a", n: 2}, {t: "b", n: 3.5}]\nroot = Table([Col("T", rows.t), Col("N", rows.n)])\n'
                     'total = @Sum(rows.n)\nlabel = "Total: " + total + (total > 5 ? " (big)" : "")\n')
        self.assertEqual(e.root().arg("columns")[0].arg("values"), ["a", "b"])

        def value(text):
            return to_text(e.eval(parse("x = " + text).statements["x"]))
        for text, expected in {
                "label": "Total: 5.5 (big)", "@Count(rows)": "2", "0.1 + 0.2": "0.3", "1e6 * 3": "3000000", "-0.0": "0",
                "@Round(2.345, 2)": "2.35", "@Round(2.5)": "3", '@Join(rows.t, "+")': "a+b", "@Avg(rows.n)": "2.75",
                "@Min([])": "", "rows[1].t": "b", "rows[7].t": "", "rows.length": "2", "1 / 0": "", "-7 % 3": "-1",
                '"b" > "a" && !false': "true", '"3" == 3': "true", "true == 1": "true", 'null || "x"': "x",
                "1 + 2 * 3 - 4": "3", '"1,200" * 1': "1200", "2_000": "2000", '"\\u00e9\\n"': "é\n", "“q”": "q"}.items():
            self.assertEqual(value(text), expected, text)

    def test_lenient_input(self):
        p = parse('// dashboard\n# also a comment\nroot = Stack([\n  a,\n  b\n], direction: "row")\na = Stat("Users", 12\nb = Stat("Errors", 0)\n')
        self.assertEqual(len(p.errors), 1)
        root = Evaluator(p, {}).root()
        self.assertEqual(root.string("direction"), "row")
        self.assertIsNone(root.arg("children")[0])
        self.assertEqual(root.arg("children")[1].string("label"), "Errors")

    def test_streaming_ignores_the_unfinished_line(self):
        p = parse('root = Stack([a, b])\na = TextContent("hi")\nb = TextCon', True)
        self.assertEqual((len(p.statements), p.errors), (2, []))
        self.assertIsNone(Evaluator(p, {}).root().arg("children")[1])

    def test_never_fails(self):
        self.assertEqual(evaluate("root = Card([a])\na = Card([b])\nb = Card([a])\n").root().name, "Card")
        self.assertEqual(parse("x = 3\nmain = Card([])\n").entry(), "main")
        for end in range(len(mock_llm.FORM)):
            for streaming in (False, True):
                Evaluator(parse(mock_llm.FORM[:end], streaming), {}).root()
        deep = parse("root = " + "[" * 5000)
        self.assertTrue(deep.errors)

    def test_splits_text_and_programs(self):
        message = "Here you go:\n```openui-lang\nroot = Card([])\n```\nAnd code:\n```bash\nls\n```\nDone."
        parts = lang.split(message)
        self.assertEqual([(s.ui, s.text) for s in parts], [
            (False, "Here you go:\n"), (True, "root = Card([])\n"), (False, "And code:\n```bash\nls\n```\nDone.")])
        self.assertTrue(lang.has_ui(message))
        self.assertFalse(lang.has_ui("```bash\nls\n```"))
        self.assertEqual(lang.without_ui(message, "[UI]"), "Here you go:\n[UI]\nAnd code:\n```bash\nls\n```\nDone.")
        parts = lang.split("Hi\n```openui-lang\nroot = Card([\n")
        self.assertEqual([(s.ui, s.closed) for s in parts], [(False, True), (True, False)])

    def test_charts(self):
        from agentic import openui_charts as charts
        self.assertEqual(charts.ticks(0, 100), [0, 25, 50, 75, 100])
        self.assertEqual(charts.ticks(-3, 7)[0], -5)
        self.assertEqual(charts.ticks(0, 0)[-1], 1)
        self.assertEqual([charts.compact(v) for v in (1200, 12000, 3.5e6, 2e9)], ["1200", "12k", "3.5M", "2B"])
        self.assertEqual(charts.series([1.0, None, "2"]), [(None, [1.0, None, 2.0])])


class ProgramTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        os.environ["G_DEBUG"] = "fatal-criticals"
        cls.d = Daemon()
        cls.server = offscreen()
        try:
            c = Client()
            cls.d.configure(c)
            c.client.close()
            cls.s = Screen()
        except BaseException:
            cls.tearDownClass()
            raise

    @classmethod
    def tearDownClass(cls):
        cls.d.close()
        stop(cls.server)

    def setUp(self):
        from gi.repository import Gtk
        from agentic.openui import Program
        self.sent = []
        self.p = Program(str(self.d.work), self.sent.append)
        self.window = Gtk.Window(child=Gtk.ScrolledWindow(child=self.p), default_width=700, default_height=600)
        self.window.present()

    def tearDown(self):
        self.window.destroy()

    def find(self, kind, name=None):
        """The first part of this kind, by the order in the program."""
        from agentic import openui
        found = []

        def visit(slots):
            for part in filter(None, slots.parts):
                if isinstance(part, getattr(openui, kind)) and (name is None or name in (getattr(part, "name", None), part.value.string("label"))):
                    found.append(part)
                for value in vars(part).values():
                    for item in value if isinstance(value, list) else [value]:
                        for one in item if isinstance(item, tuple) else [item]:
                            if isinstance(one, openui.Slots):
                                visit(one)
        visit(self.p._slots)
        return found[0] if found else None

    def program(self, text):
        return text.split("```openui-lang\n")[1].split("```")[0]

    def test_prompt_and_renderer_know_the_same(self):
        c = Client()
        conversation = c.new(self.d.work)
        c.run(conversation, "hello")
        prompt = mock_llm.Handler.requests[-1]["messages"][0]["content"]
        told = {name: re.findall(r"(\w+)\??: ", re.sub(r'"[^"]*"', "", params))
                for name, params in re.findall(r"^- (\w+)\((.*)\) — ", prompt, re.M) if name != "Action"}
        self.assertEqual(told, lang.PARAMS)
        for example in re.findall(r"```openui-lang\n(.*?)```", prompt, re.S):
            self.assertIsNotNone(evaluate(example).root())
        c.ask("settings.set", openUi=False)
        c.run(conversation, "hello")
        self.assertNotIn("OpenUI", mock_llm.Handler.requests[-1]["messages"][0]["content"])
        c.ask("settings.set", openUi=True)
        c.client.close()

    def test_growing_keeps_widgets_and_ends_the_same(self):
        from test_ui import shape
        from agentic.openui import Program
        for source in (self.program(mock_llm.DASHBOARD), self.program(mock_llm.FORM)):
            self.p = Program(str(self.d.work), self.sent.append)
            self.window.set_child(self.p)
            for end in range(0, len(source), 7):
                self.p.set_program(source[:end], True)
            before = self.find("Stat" if "Stat" in source else "Input")
            self.p.set_program(source, True)
            self.p.set_program(source, False)
            self.assertIs(self.find("Stat" if "Stat" in source else "Input"), before)
            whole = Program(str(self.d.work), self.sent.append)
            whole.set_program(source, False)
            self.assertEqual(shape(self.p), shape(whole))
            self.assertFalse(self.p._problems.get_visible())

    def test_form(self):
        source = self.program(mock_llm.FORM)
        cut = source.index("notes = ")
        self.p.set_program(source[:cut], True)
        self.find("Input", "name").input.set_text("Photos")  # Typed while the rest arrives.
        self.p.set_program(source, False)
        self.assertEqual(self.find("Input", "name").input.get_text(), "Photos")
        self.assertIsNotNone(self.find("Tags"))
        create = self.find("Button", "Create").button
        self.find("Input", "mail").input.set_text("nobody")
        create.emit("clicked")
        self.assertEqual(self.sent, [])
        self.assertEqual(self.find("Input", "mail").problem.get_text(), "Not a valid email address")
        self.find("Input", "mail").input.set_text("me@example.com")
        self.find("Input", "name").input.set_text(" ")
        create.emit("clicked")
        self.assertEqual(self.find("Input", "name").problem.get_text(), "Required")
        self.find("Input", "name").input.set_text('My "photos" / é')
        self.find("Slider").scale.set_value(7)
        kind = self.find("Select")
        kind._chosen(None, kind.list.get_row_at_index(1))
        self.s.until(lambda: self.find("Tags") is None)  # Shown again with the new state…
        self.assertIsNotNone(self.find("Callout"))
        self.assertEqual(self.find("Progress").share.get_text(), "70%")
        self.assertIs(self.find("Select"), kind)  # …and fields stay.
        self.find("Checkbox").input.set_active(False)
        self.find("TextArea").buffer.set_text("a\nb")
        create.emit("clicked")
        self.assertEqual(self.sent, ['Create this backup\n\nForm "backup": {"name":"My \\"photos\\" / é","mail":"me@example.com",'
                                     '"kind":"changes","level":7,"notes":"a\\nb","now":false}'])
        self.find("Button", "Reset").button.emit("clicked")
        self.assertEqual((self.find("Slider").get(), self.find("Select").get()), (3, "full"))
        self.assertFalse(self.find("Button", "Remove").button.get_sensitive())

    def test_buttons_tabs_and_charts(self):
        from gi.repository import Gdk
        self.p.set_program(self.program(mock_llm.DASHBOARD), False)
        self.find("Button", "Clean caches").button.emit("clicked")
        self.assertEqual(self.sent, ['Clean the caches\n\nContext: {"kinds":["pip","npm"]}'])
        tabs = self.find("Tabs")
        tabs.tabs[1][0].set_active(True)
        self.assertIs(tabs.pages.get_visible_child(), tabs.tabs[1][2])
        self.s.wait(0.3)
        for part, index, words in ((tabs.tabs[1][1].parts[0], 3, "Thu  ·  Used 164  ·  Caches 27"),):
            chart = part.widget
            chart.plot.select(chart.plot.hit(chart.plot._x(index, chart.plot.left()), 50))
            self.assertEqual(chart._readout.get_text(), words)
            chart.plot.select(index)
            self.assertFalse(chart._readout.get_visible())
            chart.plot._key(None, Gdk.KEY_Right)
            self.assertEqual(chart.plot.selected, 0)
        tabs.tabs[0][0].set_active(True)
        self.s.wait(0.3)
        pie = self.find("Stack")
        pie = next(p for p in self._charts() if hasattr(p, "donut"))
        x, y = pie.get_width() / 2, pie.get_height() / 2
        self.assertEqual([pie.hit(x + 30, y - 5), pie.hit(x - 5, y - 40), pie.hit(0, 0)], [0, 3, -1])

    def _charts(self):
        from agentic.openui_charts import Chart
        out = []

        def visit(widget):
            if isinstance(widget, Chart):
                out.append(widget.plot)
            child = widget.get_first_child()
            while child:
                visit(child)
                child = child.get_next_sibling()
        visit(self.p)
        return out

    def test_odd_programs_do_not_fail(self):
        for source in ("", "root = 3", 'root = "a **b**"', "root = [1, null, Card([2])]", 'root = Nope("x", [Card(["y"])])',
                       "root = Card(null)", "root = Stack(3)", "root = Table(3)", 'root = Table([Col("a", 3), Col("b", [1])])',
                       'root = Col("a", ["x"])', "root = PieChart([], [])", 'root = PieChart(["a"], [5])', "root = BarChart([], [])",
                       'root = BarChart(["a", "b"], [[1, -2], [null, 4]], "horizontal")', 'root = LineChart(["a"], [5])',
                       "root = LineChart([], [])", 'root = PieChart(["a","b","c","d","e","f","g","h","i"], [1,1,1,1,1,1,1,1,1], "donut")',
                       "root = Tabs([])", "root = Tabs(null)", "root = Accordion([AccordionItem(null, null, true)])", "root = Form()",
                       "root = FormControl()", "root = Input()", "root = Select()", "root = Slider()", "root = Checkbox()", "root = Tags(1)",
                       'root = List([Stat("a", 1), "b"], true)', "root = Progress(5, null, 0)", "root = Button()", "root = CodeBlock()",
                       'root = TextContent("<b> & [x](javascript:1)")', "root = Slider(\"a\", 5, 1, 0, 99)", "root = @Nope(1)",
                       'root = Stack([Divider(), Divider()], "row")', "root = @OpenUrl(1)", "root = Buttons(1)"):
            for streaming in (True, False):
                self.p.set_program(source + "\n", streaming)
            self.s.wait(0.02)
        self.p.set_program("root = Nothing\nbad = (", False)
        self.assertIn("nothing to show", self.p._problems.get_text())
        self.assertIn("line 2", self.p._problems.get_text())

    def test_in_a_conversation(self):
        w = self.s.window
        w.new()
        w._folder, w._mode = str(self.d.work), "free"
        w.composer.set("FORM")
        w.composer._pressed()
        self.s.until(lambda: not w._running and len(w.chat.items) == 2)
        body = w.chat._views[1]._body
        self.p = body._parts[0]
        self.find("Input", "name").input.set_text("Work")
        self.find("Button", "Create").button.emit("clicked")
        self.s.until(lambda: not w._running and len(w.chat.items) == 4)
        self.assertTrue(w.chat.items[2]["content"].startswith('Create this backup\n\nForm "backup": {"name":"Work"'))
        self.assertIs(w.chat._views[1]._body._parts[0], self.p)  # The next answer did not touch it.
        self.assertEqual(self.find("Input", "name").input.get_text(), "Work")
        w.chat.recolor()
        # A program is not shown as code while its first line is still on its way.
        from agentic.openui import Message
        message = Message(None, None)
        for end in range(1, 60):
            message.set_text(mock_llm.DASHBOARD[:end])
            self.assertNotIn("openui", str(self._labels(message)))

    def test_settings_switch(self):
        from gi.repository import Adw
        w = self.s.window
        w.show_settings()
        dialog = w._dialog
        self.s.wait(0.3)

        def rows(widget):
            child = widget.get_first_child()
            while child:
                if isinstance(child, Adw.SwitchRow):
                    yield child
                yield from rows(child)
                child = child.get_next_sibling()
        row = next(r for r in rows(dialog) if "OpenUI" in r.get_title())
        self.assertTrue(row.get_active())
        for on in (False, True):
            row.set_active(on)
            self.s.until(lambda: w._settings["openUi"] is on)
        dialog.force_close()

    def _labels(self, widget):
        from gi.repository import Gtk
        out = [widget.get_text()] if isinstance(widget, Gtk.Label) else []
        child = widget.get_first_child()
        while child:
            out += self._labels(child)
            child = child.get_next_sibling()
        return out


if __name__ == "__main__":
    unittest.main()
