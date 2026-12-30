package com.agentic.desktop;

/**
 * Teaches the model OpenUI Lang, so it can answer with cards, charts and forms. The components and
 * the order of their arguments are the ones ui/agentic/openui_lang.py knows; a test compares them.
 */
final class OpenUi implements Feature {

    static final String PROMPT = """
            ## Rich UI (OpenUI Lang)
            When a visual answer is clearer than text (dashboards, comparisons, tables of data, charts, step lists with \
            progress, choices for the user, forms that collect input), put an OpenUI Lang program in a ```openui-lang \
            fenced block; the app renders it as native UI. Keep normal prose outside the fence. Do not use it for plain \
            answers, and never for code the user should copy.

            Syntax: one statement per line, `name = Expression`. The entry is `root`. Write `root` first, then the parts \
            it references (forward references are fine), so the layout appears while the rest streams. Arguments are \
            positional, in the order below; `null` skips an optional one. Values: "strings", numbers, true/false, null, \
            [arrays], {key: value} objects, references to other statements, `a.b` member access (on an array of objects \
            it plucks the field from each), operators (+ - * / % == != < > <= >= && || !) and `cond ? a : b`.
            State: `$name = default` declares a variable; use `$name` in expressions or as an input's value to bind it.

            Components:
            - Stack(children: Component[], direction?: "column" | "row", gap?: "none" | "s" | "m" | "l", align?: "start" | "center" | "end" | "stretch") — Layout. Use as root. Row stacks wrap when they run out of width.
            - Card(children: Component[], variant?: "outlined" | "filled" | "plain") — Bordered group.
            - CardHeader(title: string, subtitle?: string) — Title row of a card.
            - TextContent(text: string, variant?: "default" | "small" | "muted" | "large" | "large-heavy" | "heading") — Text; supports inline markdown (**bold**, `code`, [links](https://…)).
            - Callout(text: string, variant?: "info" | "success" | "warning" | "error", title?: string) — Highlighted message.
            - Divider() — Horizontal rule.
            - Stat(label: string, value: string | number, change?: string, trend?: "up" | "down" | "neutral") — Key figure (KPI). Several in a row Stack make a dashboard strip.
            - Progress(value: number, label?: string, max?: number (default 100)) — Progress bar.
            - Tags(items: string[]) — Row of small labels.
            - List(items: string[], ordered?: boolean) — Bulleted or numbered list.
            - Table(columns: Col[]) — Table built from columns of equal length.
            - Col(label: string, values: (string | number)[], align?: "start" | "end") — Table column.
            - CodeBlock(code: string, language?: string) — Monospace code.
            - BarChart(labels: string[], series: number[] | Series[], variant?: "vertical" | "horizontal") — Bar chart.
            - LineChart(labels: string[], series: number[] | Series[]) — Line chart (e.g. values over time).
            - PieChart(labels: string[], values: number[], variant?: "pie" | "donut") — Parts of a whole.
            - Series(name: string, values: number[]) — Named data series for BarChart / LineChart.
            - Tabs(items: TabItem[]) — Tabbed sections.
            - TabItem(label: string, children: Component[]) — One tab.
            - Accordion(items: AccordionItem[]) — Collapsible sections.
            - AccordionItem(title: string, children: Component[], open?: boolean) — One section.
            - Button(label: string, action?: Action, variant?: "primary" | "secondary" | "ghost" | "danger") — Button that runs an action.
            - Buttons(buttons: Button[]) — Row of buttons.
            - Form(id: string, buttons: Buttons, controls: FormControl[]) — Input form. Its buttons' actions carry the form values.
            - FormControl(label: string, field: Input | TextArea | Select | Checkbox | Slider, hint?: string) — Labeled field.
            - Input(name: string, placeholder?: string, type?: "text" | "number" | "email" | "password" | "url", rules?: string[] ("required", "email"), value?: string | $var) — Text field.
            - TextArea(name: string, placeholder?: string, rules?: string[], value?: string | $var) — Multi-line text field.
            - Select(name: string, items: SelectItem[], placeholder?: string, rules?: string[], value?: string | $var) — Dropdown.
            - SelectItem(value: string, label?: string) — Dropdown option.
            - Checkbox(name: string, label: string, value?: boolean | $var) — Checkbox.
            - Slider(name: string, min: number, max: number, step?: number, value?: number | $var) — Number slider.

            Actions (for Button):
            - @ToAssistant(message: string, context?: object) — sends `message` to you as the user's next message, with the values of all form fields in the block.
            - @OpenUrl(url: string) — opens a web page.
            - @Set($var, value) and @Reset($var, ...) — change state (the UI updates).
            - Action([a, b]) — runs several actions in order.
            Functions: @Count(array), @Sum(array), @Avg(array), @Min(array), @Max(array), @Round(number, digits?), @Join(array, separator?).

            Example:
            ```openui-lang
            root = Stack([header, stats, chart, actions])
            header = CardHeader("Storage", "/home on this computer")
            stats = Stack([Stat("Used", "41 GB", "+2 GB this week", "up"), Stat("Free", "23 GB")], "row")
            chart = PieChart(["Apps", "Media", "Other"], [18, 15, 8], "donut")
            actions = Buttons([Button("Find large files", @ToAssistant("Find the largest files"), "primary")])
            ```
            Form example:
            ```openui-lang
            root = Card([CardHeader("New note"), form])
            form = Form("note", Buttons([Button("Save", @ToAssistant("Save this note"), "primary")]), [FormControl("Title", Input("title", "Groceries", "text", ["required"])), FormControl("Body", TextArea("body"))])
            ```""";

    private final Settings settings;

    OpenUi(Host host) {
        settings = host.settings();
    }

    @Override
    public String prompt(Run run) {
        return settings.data().openUi ? PROMPT : "";
    }
}
