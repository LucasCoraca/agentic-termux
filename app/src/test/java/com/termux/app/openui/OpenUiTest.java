package com.termux.app.openui;

import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class OpenUiTest {

    private static OpenUiEval eval(String src) {
        OpenUiParser.Program p = OpenUiParser.parse(src, false);
        Assert.assertEquals("errors: " + p.errors, 0, p.errors.size());
        return new OpenUiEval(p, new HashMap<>());
    }

    @Test
    public void docsExampleWithForwardReferencesAndState() {
        // From the OpenUI 1.0 specification.
        OpenUiEval e = eval("$compact = false\n"
                + "root = $compact ? compactView : fullView\n"
                + "compactView = TextContent(\"3 open\")\n"
                + "fullView = Card([TextContent(\"3 open tickets\")])\n");
        OpenUiEval.UiNode root = (OpenUiEval.UiNode) e.root();
        Assert.assertEquals("Card", root.name);
        OpenUiEval.UiNode text = (OpenUiEval.UiNode) ((List<?>) root.arg("children")).get(0);
        Assert.assertEquals("3 open tickets", text.string("text"));

        e.state().put("compact", true);
        e.invalidate();
        Assert.assertEquals("3 open", ((OpenUiEval.UiNode) e.root()).string("text"));
    }

    @Test
    public void actionsKeepTheirStepsForLater() {
        OpenUiEval e = eval("root = Stack([askBtn, saveBtn])\n"
                + "askBtn = Button(\"Tell me more\", @ToAssistant(\"Tell me more about this order\"))\n"
                + "saveBtn = Button(\"Save\", Action([@Set($n, $n + 1), @Reset($note)]), \"primary\")\n"
                + "$n = 0\n$note = \"x\"\n");
        List<?> children = (List<?>) ((OpenUiEval.UiNode) e.root()).arg("children");
        OpenUiEval.Action ask = (OpenUiEval.Action) ((OpenUiEval.UiNode) children.get(0)).arg("action");
        Assert.assertEquals("ToAssistant", ask.steps.get(0).name);
        OpenUiEval.UiNode save = (OpenUiEval.UiNode) children.get(1);
        Assert.assertEquals(2, ((OpenUiEval.Action) save.arg("action")).steps.size());
        Assert.assertEquals("primary", save.string("variant"));
    }

    @Test
    public void expressionsMembersAndFunctions() {
        OpenUiEval e = eval("rows = [{t: \"a\", n: 2}, {t: \"b\", n: 3.5}]\n"
                + "root = Table([Col(\"T\", rows.t), Col(\"N\", rows.n)])\n"
                + "total = @Sum(rows.n)\n"
                + "label = \"Total: \" + total + (total > 5 ? \" (big)\" : \"\")\n"
                + "count = @Count(rows)\n");
        OpenUiEval.UiNode table = (OpenUiEval.UiNode) e.root();
        OpenUiEval.UiNode col = (OpenUiEval.UiNode) ((List<?>) table.arg("columns")).get(0);
        Assert.assertEquals(Arrays.asList("a", "b"), col.arg("values"));
        Assert.assertEquals("Total: 5.5 (big)", OpenUiEval.toText(e.eval(new OpenUiParser.Ref("label"))));
        Assert.assertEquals("2", OpenUiEval.toText(e.eval(new OpenUiParser.Ref("count"))));
        Assert.assertEquals("0.3", OpenUiEval.toText(0.1 + 0.2));
    }

    @Test
    public void lenientInputStillParses() {
        // Multi-line statement, named arguments, comments and a broken line in the middle.
        OpenUiParser.Program p = OpenUiParser.parse("// dashboard\n"
                + "root = Stack([\n  a,\n  b\n], direction: \"row\")\n"
                + "a = Stat(\"Users\", 12\n"
                + "b = Stat(\"Errors\", 0)\n", false);
        Assert.assertEquals(1, p.errors.size());
        OpenUiEval e = new OpenUiEval(p, new HashMap<>());
        OpenUiEval.UiNode root = (OpenUiEval.UiNode) e.root();
        Assert.assertEquals("row", root.string("direction"));
        List<?> children = (List<?>) root.arg("children");
        Assert.assertNull(children.get(0)); // The broken statement renders as nothing.
        Assert.assertEquals("Errors", ((OpenUiEval.UiNode) children.get(1)).string("label"));
    }

    @Test
    public void streamingIgnoresTheUnfinishedLastLine() {
        OpenUiParser.Program p = OpenUiParser.parse("root = Stack([a, b])\na = TextContent(\"hi\")\nb = TextCon", true);
        Assert.assertEquals(2, p.statements.size());
        Assert.assertTrue(p.errors.isEmpty());
        List<?> children = (List<?>) ((OpenUiEval.UiNode) new OpenUiEval(p, new HashMap<>()).root()).arg("children");
        Assert.assertNull(children.get(1));
    }

    @Test
    public void cyclesDoNotLoopForever() {
        OpenUiEval e = eval("root = Card([a])\na = Card([b])\nb = Card([a])\n");
        Assert.assertEquals("Card", ((OpenUiEval.UiNode) e.root()).name);
    }

    @Test
    public void entryFallsBackToFirstComponent() {
        OpenUiParser.Program p = OpenUiParser.parse("x = 3\nmain = Card([])\n", false);
        Assert.assertEquals("main", p.entry());
    }

    @Test
    public void splitsTextAndPrograms() {
        String msg = "Here you go:\n```openui-lang\nroot = Card([])\n```\nAnd code:\n```bash\nls\n```\nDone.";
        List<OpenUiSegments.Segment> s = OpenUiSegments.split(msg);
        Assert.assertEquals(3, s.size());
        Assert.assertEquals("Here you go:\n", s.get(0).text);
        Assert.assertTrue(s.get(1).ui && s.get(1).closed);
        Assert.assertEquals("root = Card([])\n", s.get(1).text);
        Assert.assertEquals("And code:\n```bash\nls\n```\nDone.", s.get(2).text);
        Assert.assertTrue(OpenUiSegments.hasUi(msg));
        Assert.assertFalse(OpenUiSegments.hasUi("```bash\nls\n```"));
        Assert.assertEquals("Here you go:\n[UI]\nAnd code:\n```bash\nls\n```\nDone.",
                OpenUiSegments.withoutUi(msg, "[UI]"));
    }

    @Test
    public void unclosedFenceIsAProgramInProgress() {
        List<OpenUiSegments.Segment> s = OpenUiSegments.split("Hi\n```openui-lang\nroot = Card([\n");
        Assert.assertEquals(2, s.size());
        Assert.assertTrue(s.get(1).ui);
        Assert.assertFalse(s.get(1).closed);
    }

    @Test
    public void promptListsEveryComponent() {
        String prompt = OpenUiLibrary.systemPrompt();
        for (String name : OpenUiLibrary.COMPONENTS.keySet()) {
            Assert.assertTrue(name, prompt.contains("- " + name + "("));
        }
        // The examples in the prompt must parse cleanly.
        int at = 0;
        while ((at = prompt.indexOf("```openui-lang\n", at)) >= 0) {
            int end = prompt.indexOf("```", at + 15);
            OpenUiParser.Program p = OpenUiParser.parse(prompt.substring(at + 15, end), false);
            Assert.assertTrue(p.errors.toString(), p.errors.isEmpty());
            Map<String, Object> state = new HashMap<>();
            Assert.assertNotNull(new OpenUiEval(p, state).root());
            at = end;
        }
    }
}
