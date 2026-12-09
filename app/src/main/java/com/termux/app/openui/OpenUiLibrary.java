package com.termux.app.openui;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The components the app renders natively, with their positional parameters. One table feeds
 * both the renderer (positional argument i is parameter i) and the system prompt, so the model
 * is told exactly what the renderer understands.
 */
public final class OpenUiLibrary {

    public static final class Param {
        public final String name;
        public final String type;
        public final boolean optional;

        Param(String name, String type, boolean optional) {
            this.name = name;
            this.type = type;
            this.optional = optional;
        }
    }

    public static final class Component {
        public final String name;
        public final List<Param> params;
        public final String description;

        Component(String name, String description, Param... params) {
            this.name = name;
            this.description = description;
            this.params = Arrays.asList(params);
        }

        public String signature() {
            StringBuilder s = new StringBuilder(name).append('(');
            for (int i = 0; i < params.size(); i++) {
                Param p = params.get(i);
                s.append(i > 0 ? ", " : "").append(p.name).append(p.optional ? "?" : "").append(": ").append(p.type);
            }
            return s.append(')').toString();
        }
    }

    private static Param p(String name, String type) {
        return new Param(name, type, false);
    }

    private static Param o(String name, String type) {
        return new Param(name, type, true);
    }

    public static final Map<String, Component> COMPONENTS;

    static {
        List<Component> list = Arrays.asList(
                new Component("Stack", "Layout. Use as root. Row stacks wrap when they run out of width.",
                        p("children", "Component[]"), o("direction", "\"column\" | \"row\""),
                        o("gap", "\"none\" | \"s\" | \"m\" | \"l\""), o("align", "\"start\" | \"center\" | \"end\" | \"stretch\"")),
                new Component("Card", "Bordered group.", p("children", "Component[]"),
                        o("variant", "\"outlined\" | \"filled\" | \"plain\"")),
                new Component("CardHeader", "Title row of a card.", p("title", "string"), o("subtitle", "string")),
                new Component("TextContent", "Text; supports inline markdown (**bold**, `code`, [links](https://…)).",
                        p("text", "string"),
                        o("variant", "\"default\" | \"small\" | \"muted\" | \"large\" | \"large-heavy\" | \"heading\"")),
                new Component("Callout", "Highlighted message.", p("text", "string"),
                        o("variant", "\"info\" | \"success\" | \"warning\" | \"error\""), o("title", "string")),
                new Component("Divider", "Horizontal rule."),
                new Component("Stat", "Key figure (KPI). Several in a row Stack make a dashboard strip.",
                        p("label", "string"), p("value", "string | number"), o("change", "string"),
                        o("trend", "\"up\" | \"down\" | \"neutral\"")),
                new Component("Progress", "Progress bar.", p("value", "number"), o("label", "string"), o("max", "number (default 100)")),
                new Component("Tags", "Row of small labels.", p("items", "string[]")),
                new Component("List", "Bulleted or numbered list.", p("items", "string[]"), o("ordered", "boolean")),
                new Component("Table", "Table built from columns of equal length.", p("columns", "Col[]")),
                new Component("Col", "Table column.", p("label", "string"), p("values", "(string | number)[]"),
                        o("align", "\"start\" | \"end\"")),
                new Component("CodeBlock", "Monospace code.", p("code", "string"), o("language", "string")),
                new Component("BarChart", "Bar chart.", p("labels", "string[]"), p("series", "number[] | Series[]"),
                        o("variant", "\"vertical\" | \"horizontal\"")),
                new Component("LineChart", "Line chart (e.g. values over time).", p("labels", "string[]"),
                        p("series", "number[] | Series[]")),
                new Component("PieChart", "Parts of a whole.", p("labels", "string[]"), p("values", "number[]"),
                        o("variant", "\"pie\" | \"donut\"")),
                new Component("Series", "Named data series for BarChart / LineChart.", p("name", "string"), p("values", "number[]")),
                new Component("Tabs", "Tabbed sections.", p("items", "TabItem[]")),
                new Component("TabItem", "One tab.", p("label", "string"), p("children", "Component[]")),
                new Component("Accordion", "Collapsible sections.", p("items", "AccordionItem[]")),
                new Component("AccordionItem", "One section.", p("title", "string"), p("children", "Component[]"),
                        o("open", "boolean")),
                new Component("Button", "Button that runs an action.", p("label", "string"), o("action", "Action"),
                        o("variant", "\"primary\" | \"secondary\" | \"ghost\" | \"danger\"")),
                new Component("Buttons", "Row of buttons.", p("buttons", "Button[]")),
                new Component("Form", "Input form. Its buttons' actions carry the form values.", p("id", "string"),
                        p("buttons", "Buttons"), p("controls", "FormControl[]")),
                new Component("FormControl", "Labeled field.", p("label", "string"),
                        p("field", "Input | TextArea | Select | Checkbox | Slider"), o("hint", "string")),
                new Component("Input", "Text field.", p("name", "string"), o("placeholder", "string"),
                        o("type", "\"text\" | \"number\" | \"email\" | \"password\" | \"url\""),
                        o("rules", "string[] (\"required\", \"email\")"), o("value", "string | $var")),
                new Component("TextArea", "Multi-line text field.", p("name", "string"), o("placeholder", "string"),
                        o("rules", "string[]"), o("value", "string | $var")),
                new Component("Select", "Dropdown.", p("name", "string"), p("items", "SelectItem[]"),
                        o("placeholder", "string"), o("rules", "string[]"), o("value", "string | $var")),
                new Component("SelectItem", "Dropdown option.", p("value", "string"), o("label", "string")),
                new Component("Checkbox", "Checkbox.", p("name", "string"), p("label", "string"), o("value", "boolean | $var")),
                new Component("Slider", "Number slider.", p("name", "string"), p("min", "number"), p("max", "number"),
                        o("step", "number"), o("value", "number | $var")));
        Map<String, Component> map = new LinkedHashMap<>();
        for (Component c : list) {
            map.put(c.name, c);
        }
        COMPONENTS = Collections.unmodifiableMap(map);
    }

    private OpenUiLibrary() {
    }

    /** Position of a parameter, or -1 if the component or parameter is unknown. */
    public static int paramIndex(String component, String param) {
        Component c = COMPONENTS.get(component);
        if (c == null) {
            return -1;
        }
        for (int i = 0; i < c.params.size(); i++) {
            if (c.params.get(i).name.equals(param)) {
                return i;
            }
        }
        return -1;
    }

    /** System prompt section that teaches the model OpenUI Lang with this library. */
    public static String systemPrompt() {
        StringBuilder s = new StringBuilder();
        s.append("## Rich UI (OpenUI Lang)\n")
                .append("When a visual answer is clearer than text (dashboards, comparisons, tables of data, charts, "
                        + "step lists with progress, choices for the user, forms that collect input), put an OpenUI Lang "
                        + "program in a ```openui-lang fenced block; the app renders it as native UI. Keep normal prose "
                        + "outside the fence. Do not use it for plain answers, and never for code the user should copy.\n\n")
                .append("Syntax: one statement per line, `name = Expression`. The entry is `root`. Write `root` first, "
                        + "then the parts it references (forward references are fine), so the layout appears while the rest "
                        + "streams. Arguments are positional, in the order below; `null` skips an optional one. "
                        + "Values: \"strings\", numbers, true/false, null, [arrays], {key: value} objects, references to "
                        + "other statements, `a.b` member access (on an array of objects it plucks the field from each), "
                        + "operators (+ - * / % == != < > <= >= && || !) and `cond ? a : b`.\n")
                .append("State: `$name = default` declares a variable; use `$name` in expressions or as an input's value "
                        + "to bind it.\n\n")
                .append("Components:\n");
        for (Component c : COMPONENTS.values()) {
            s.append("- ").append(c.signature()).append(" — ").append(c.description).append('\n');
        }
        s.append("\nActions (for Button):\n")
                .append("- @ToAssistant(message: string, context?: object) — sends `message` to you as the user's next "
                        + "message, with the values of all form fields in the block.\n")
                .append("- @OpenUrl(url: string) — opens a web page.\n")
                .append("- @Set($var, value) and @Reset($var, ...) — change state (the UI updates).\n")
                .append("- Action([a, b]) — runs several actions in order.\n")
                .append("Functions: @Count(array), @Sum(array), @Avg(array), @Min(array), @Max(array), "
                        + "@Round(number, digits?), @Join(array, separator?).\n\n")
                .append("Example:\n```openui-lang\n")
                .append("root = Stack([header, stats, chart, actions])\n")
                .append("header = CardHeader(\"Storage\", \"/data on this phone\")\n")
                .append("stats = Stack([Stat(\"Used\", \"41 GB\", \"+2 GB this week\", \"up\"), Stat(\"Free\", \"23 GB\")], \"row\")\n")
                .append("chart = PieChart([\"Apps\", \"Media\", \"Other\"], [18, 15, 8], \"donut\")\n")
                .append("actions = Buttons([Button(\"Find large files\", @ToAssistant(\"Find the largest files\"), \"primary\")])\n")
                .append("```\n")
                .append("Form example:\n```openui-lang\n")
                .append("root = Card([CardHeader(\"New note\"), form])\n")
                .append("form = Form(\"note\", Buttons([Button(\"Save\", @ToAssistant(\"Save this note\"), \"primary\")]), "
                        + "[FormControl(\"Title\", Input(\"title\", \"Groceries\", \"text\", [\"required\"])), "
                        + "FormControl(\"Body\", TextArea(\"body\"))])\n")
                .append("```\n");
        return s.toString();
    }
}
