package com.termux.app.openui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Patterns;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;

import com.termux.R;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Renders one OpenUI program (a {@code ```openui-lang} block of an assistant message) as native
 * views. Keeps the block's {@code $state} and form values across re-renders, so typing survives
 * streaming updates and {@code @Set} redraws.
 */
public final class OpenUiView extends LinearLayout {

    /** What the block needs from the chat screen. */
    public interface Host {
        /** Sends a message as the user (for @ToAssistant). */
        void sendPrompt(String text);

        void openUrl(String url);

        /** Renders inline markdown into a text view. */
        void markdown(TextView view, String text);
    }

    private final Host mHost;
    private final Map<String, Object> mState = new HashMap<>();
    /** Field values by name, in the order the fields appear. */
    private final Map<String, Object> mForm = new LinkedHashMap<>();
    /** Required/validated fields of each form, for checking before its buttons act. */
    private final Map<String, List<Field>> mFormFields = new HashMap<>();
    /** UI choices that should survive re-renders (selected tab, open sections). */
    private final Map<String, Integer> mUiState = new HashMap<>();
    private String mSource;
    private boolean mStreaming;
    private OpenUiEval mEval;
    private int mKeyCounter;

    private static final class Field {
        final String name;
        final List<String> rules;
        final EditText input;

        Field(String name, List<String> rules, EditText input) {
            this.name = name;
            this.rules = rules;
            this.input = input;
        }
    }

    public OpenUiView(Context context, Host host) {
        super(context);
        mHost = host;
        setOrientation(VERTICAL);
    }

    /** Renders a program; does nothing if it did not change. */
    public void setProgram(String source, boolean streaming) {
        if (source.equals(mSource) && streaming == mStreaming) {
            return;
        }
        if (streaming) {
            // Only complete lines matter while streaming: skip redraws for a partial line.
            int nl = source.lastIndexOf('\n');
            String complete = nl < 0 ? "" : source.substring(0, nl + 1);
            if (mSource != null && mStreaming) {
                int prevNl = mSource.lastIndexOf('\n');
                String prevComplete = prevNl < 0 ? "" : mSource.substring(0, prevNl + 1);
                if (complete.equals(prevComplete)) {
                    mSource = source;
                    return;
                }
            }
        }
        mSource = source;
        mStreaming = streaming;
        OpenUiParser.Program program = OpenUiParser.parse(source, streaming);
        mEval = new OpenUiEval(program, mState);
        rebuild();
    }

    private void rebuild() {
        removeAllViews();
        mFormFields.clear();
        mKeyCounter = 0;
        mEval.invalidate();
        Object root;
        try {
            root = mEval.root();
        } catch (RuntimeException e) {
            root = null;
            mEval.program().errors.add(e.toString());
        }
        View view = root == null ? null : render(root, null);
        if (view != null) {
            addView(view, matchWidth());
        } else if (!mStreaming) {
            TextView t = text(getContext().getString(R.string.agent_openui_empty), 13, R.color.agent_text_secondary);
            addView(t, matchWidth());
        }
        if (!mStreaming && !mEval.program().errors.isEmpty()) {
            // Show problems quietly: the rest of the program still renders.
            TextView t = text(getContext().getString(R.string.agent_openui_errors,
                    TextUtils.join("\n", mEval.program().errors.subList(0, Math.min(3, mEval.program().errors.size())))),
                    11, R.color.agent_text_tertiary);
            t.setTypeface(Typeface.MONOSPACE);
            LayoutParams lp = matchWidth();
            lp.topMargin = dp(6);
            addView(t, lp);
        }
    }

    // ------------------------------------------------------------------ components

    private View render(Object value, String formId) {
        if (value == null) {
            return null;
        }
        if (value instanceof List) {
            return column(children(value, formId), dp(12));
        }
        if (!(value instanceof OpenUiEval.UiNode)) {
            String s = OpenUiEval.toText(value);
            return s.isEmpty() ? null : markdownText(s, 15, R.color.agent_body_text);
        }
        OpenUiEval.UiNode n = (OpenUiEval.UiNode) value;
        switch (n.name) {
            case "Stack":
                return stack(n, formId);
            case "Card":
                return card(n, formId);
            case "CardHeader":
                return cardHeader(n);
            case "TextContent":
                return textContent(n);
            case "Callout":
                return callout(n);
            case "Divider": {
                View v = new View(getContext());
                v.setBackgroundColor(color(R.color.agent_border));
                v.setLayoutParams(new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2)));
                return v;
            }
            case "Stat":
                return stat(n);
            case "Progress":
                return progress(n);
            case "Tags":
                return tags(n);
            case "List":
                return list(n);
            case "Table":
                return table(n);
            case "Col":
                return table(new OpenUiEval.UiNode("Table", single(n), new HashMap<>(), n.source));
            case "CodeBlock":
                return codeBlock(n);
            case "BarChart":
                return OpenUiCharts.bar(getContext(), OpenUiCharts.labels(n.arg("labels")),
                        OpenUiCharts.series(n.arg("series")), "horizontal".equals(n.string("variant")));
            case "LineChart":
                return OpenUiCharts.line(getContext(), OpenUiCharts.labels(n.arg("labels")),
                        OpenUiCharts.series(n.arg("series")));
            case "PieChart":
                return OpenUiCharts.pie(getContext(), OpenUiCharts.labels(n.arg("labels")),
                        OpenUiCharts.values(n.arg("values")), "donut".equals(n.string("variant")));
            case "Tabs":
                return tabs(n, formId);
            case "Accordion":
                return accordion(n, formId);
            case "Button":
                return button(n, formId);
            case "Buttons":
                return buttons(n.arg("buttons"), formId);
            case "Form":
                return form(n);
            case "FormControl":
                return formControl(n, formId);
            case "Input":
            case "TextArea":
                return input(n, formId);
            case "Select":
                return select(n);
            case "Checkbox":
                return checkbox(n);
            case "Slider":
                return slider(n);
            default:
                return unknown(n, formId);
        }
    }

    private List<View> children(Object value, String formId) {
        List<View> out = new ArrayList<>();
        if (value instanceof List) {
            for (Object o : (List<?>) value) {
                View v = render(o, formId);
                if (v != null) {
                    out.add(v);
                }
            }
        } else {
            View v = render(value, formId);
            if (v != null) {
                out.add(v);
            }
        }
        return out;
    }

    private View stack(OpenUiEval.UiNode n, String formId) {
        int gap = gap(n.string("gap"));
        List<View> kids = children(n.arg("children"), formId);
        if ("row".equals(n.string("direction"))) {
            // A responsive row: equal columns that wrap to more lines on narrow screens.
            FlowLayout row = new FlowLayout(getContext(), gap, gap, true);
            for (View v : kids) {
                row.addView(v);
            }
            return row;
        }
        LinearLayout col = column(kids, gap);
        String align = n.string("align");
        if ("center".equals(align)) {
            col.setGravity(Gravity.CENTER_HORIZONTAL);
        } else if ("end".equals(align)) {
            col.setGravity(Gravity.END);
        }
        return col;
    }

    private View card(OpenUiEval.UiNode n, String formId) {
        LinearLayout col = column(children(n.arg("children"), formId), dp(10));
        String variant = n.string("variant");
        if (!"plain".equals(variant)) {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(12));
            if ("filled".equals(variant)) {
                bg.setColor(color(R.color.agent_user_bubble));
            } else {
                bg.setColor(color(R.color.agent_background));
                bg.setStroke(Math.max(1, dp(1)), color(R.color.agent_border));
            }
            col.setBackground(bg);
            col.setPadding(dp(14), dp(12), dp(14), dp(14));
        }
        return col;
    }

    private View cardHeader(OpenUiEval.UiNode n) {
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(VERTICAL);
        TextView title = text(n.string("title"), 17, R.color.agent_text_strong);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        box.addView(title);
        String subtitle = n.string("subtitle");
        if (!TextUtils.isEmpty(subtitle)) {
            box.addView(text(subtitle, 13, R.color.agent_text_secondary));
        }
        return box;
    }

    private View textContent(OpenUiEval.UiNode n) {
        String variant = n.string("variant");
        String text = n.string("text");
        if (text == null) {
            return null;
        }
        if (variant == null) {
            variant = "default";
        }
        switch (variant) {
            case "small":
                return markdownText(text, 13, R.color.agent_body_text);
            case "muted":
                return markdownText(text, 13, R.color.agent_text_secondary);
            case "large":
                return markdownText(text, 18, R.color.agent_text);
            case "large-heavy":
            case "heading": {
                TextView t = markdownText(text, "heading".equals(variant) ? 20 : 18, R.color.agent_text_strong);
                t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                return t;
            }
            default:
                return markdownText(text, 15, R.color.agent_body_text);
        }
    }

    private View callout(OpenUiEval.UiNode n) {
        String variant = n.string("variant");
        int accent;
        String icon;
        if ("success".equals(variant)) {
            accent = R.color.agent_success;
            icon = "✓";
        } else if ("warning".equals(variant)) {
            accent = R.color.agent_warning;
            icon = "!";
        } else if ("error".equals(variant)) {
            accent = R.color.agent_error;
            icon = "✕";
        } else {
            accent = R.color.agent_link;
            icon = "i";
        }
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(HORIZONTAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(color(R.color.agent_user_bubble));
        row.setBackground(bg);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        TextView badge = text(icon, 12, R.color.agent_send_fg);
        badge.setGravity(Gravity.CENTER);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(color(accent));
        badge.setBackground(dot);
        LayoutParams blp = new LayoutParams(dp(20), dp(20));
        blp.topMargin = dp(1);
        blp.setMarginEnd(dp(10));
        row.addView(badge, blp);
        LinearLayout body = new LinearLayout(getContext());
        body.setOrientation(VERTICAL);
        String title = n.string("title");
        if (!TextUtils.isEmpty(title)) {
            TextView t = text(title, 14, R.color.agent_text_strong);
            t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            body.addView(t);
        }
        body.addView(markdownText(n.string("text"), 14, R.color.agent_body_text));
        row.addView(body, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    private View stat(OpenUiEval.UiNode n) {
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(color(R.color.agent_background));
        bg.setStroke(Math.max(1, dp(1)), color(R.color.agent_border));
        box.setBackground(bg);
        box.setPadding(dp(14), dp(10), dp(14), dp(12));
        box.addView(text(n.string("label"), 12, R.color.agent_text_secondary));
        TextView value = text(n.string("value"), 24, R.color.agent_text_strong);
        value.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        box.addView(value);
        String change = n.string("change");
        if (!TextUtils.isEmpty(change)) {
            String trend = n.string("trend");
            // Arrow + text, never color alone.
            String arrow = "up".equals(trend) ? "▲ " : "down".equals(trend) ? "▼ " : "";
            int c = "up".equals(trend) ? R.color.agent_success : "down".equals(trend) ? R.color.agent_error
                    : R.color.agent_text_secondary;
            box.addView(text(arrow + change, 12, c));
        }
        return box;
    }

    private View progress(OpenUiEval.UiNode n) {
        double max = n.arg("max") == null ? 100 : OpenUiEval.number(n.arg("max"));
        double value = OpenUiEval.number(n.arg("value"));
        double fraction = max <= 0 ? 0 : Math.max(0, Math.min(1, value / max));
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(VERTICAL);
        LinearLayout head = new LinearLayout(getContext());
        head.setOrientation(HORIZONTAL);
        String label = n.string("label");
        head.addView(text(label == null ? "" : label, 13, R.color.agent_body_text),
                new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(text(Math.round(fraction * 100) + "%", 13, R.color.agent_text_secondary));
        box.addView(head);
        LinearLayout track = new LinearLayout(getContext());
        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setCornerRadius(dp(4));
        trackBg.setColor(color(R.color.agent_surface_strong));
        track.setBackground(trackBg);
        View fill = new View(getContext());
        GradientDrawable fillBg = new GradientDrawable();
        fillBg.setCornerRadius(dp(4));
        fillBg.setColor(color(R.color.agent_series_1));
        fill.setBackground(fillBg);
        track.setWeightSum(1f);
        track.addView(fill, new LayoutParams(0, dp(8), (float) fraction));
        LayoutParams tlp = matchWidth();
        tlp.topMargin = dp(4);
        box.addView(track, tlp);
        return box;
    }

    private View tags(OpenUiEval.UiNode n) {
        FlowLayout row = new FlowLayout(getContext(), dp(6), dp(6), false);
        Object items = n.arg("items");
        if (items instanceof List) {
            for (Object o : (List<?>) items) {
                TextView chip = text(OpenUiEval.toText(o), 12, R.color.agent_text);
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(dp(12));
                bg.setColor(color(R.color.agent_user_bubble));
                chip.setBackground(bg);
                chip.setPadding(dp(10), dp(3), dp(10), dp(4));
                row.addView(chip);
            }
        }
        return row;
    }

    private View list(OpenUiEval.UiNode n) {
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(VERTICAL);
        boolean ordered = OpenUiEval.truthy(n.arg("ordered"));
        Object items = n.arg("items");
        if (items instanceof List) {
            int i = 1;
            for (Object o : (List<?>) items) {
                LinearLayout row = new LinearLayout(getContext());
                row.setOrientation(HORIZONTAL);
                TextView marker = text(ordered ? i + "." : "•", 15, R.color.agent_text_secondary);
                row.addView(marker, new LayoutParams(dp(ordered ? 24 : 16), ViewGroup.LayoutParams.WRAP_CONTENT));
                View content = o instanceof OpenUiEval.UiNode ? render(o, null)
                        : markdownText(OpenUiEval.toText(o), 15, R.color.agent_body_text);
                if (content != null) {
                    row.addView(content, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                }
                LayoutParams lp = matchWidth();
                lp.topMargin = i > 1 ? dp(4) : 0;
                box.addView(row, lp);
                i++;
            }
        }
        return box;
    }

    private View table(OpenUiEval.UiNode n) {
        Object cols = n.arg("columns");
        List<OpenUiEval.UiNode> columns = new ArrayList<>();
        if (cols instanceof List) {
            for (Object o : (List<?>) cols) {
                if (o instanceof OpenUiEval.UiNode) {
                    columns.add((OpenUiEval.UiNode) o);
                }
            }
        }
        if (columns.isEmpty()) {
            return null;
        }
        int rows = 0;
        List<List<?>> values = new ArrayList<>();
        List<Boolean> numeric = new ArrayList<>();
        for (OpenUiEval.UiNode c : columns) {
            Object v = c.arg("values");
            List<?> list = v instanceof List ? (List<?>) v : new ArrayList<>();
            values.add(list);
            rows = Math.max(rows, list.size());
            boolean nums = !list.isEmpty();
            for (Object o : list) {
                nums &= o == null || o instanceof Double;
            }
            String align = c.string("align");
            numeric.add(align != null ? "end".equals(align) : nums);
        }
        android.widget.TableLayout table = new android.widget.TableLayout(getContext());
        for (int r = -1; r < rows; r++) {
            android.widget.TableRow row = new android.widget.TableRow(getContext());
            for (int c = 0; c < columns.size(); c++) {
                String cell = r < 0 ? columns.get(c).string("label")
                        : r < values.get(c).size() ? OpenUiEval.toText(values.get(c).get(r)) : "";
                TextView t = r < 0 ? text(cell, 13, R.color.agent_text_secondary) : text(cell, 14, R.color.agent_body_text);
                if (r < 0) {
                    t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                }
                t.setGravity(numeric.get(c) ? Gravity.END : Gravity.START);
                t.setMaxWidth(dp(240));
                t.setPadding(c == 0 ? 0 : dp(16), dp(7), 0, dp(7));
                row.addView(t);
            }
            table.addView(row);
            View rule = new View(getContext());
            rule.setBackgroundColor(color(r < 0 ? R.color.agent_border_strong : R.color.agent_border));
            table.addView(rule, new android.widget.TableLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2)));
        }
        HorizontalScrollView scroll = new HorizontalScrollView(getContext());
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.addView(table);
        return scroll;
    }

    private View codeBlock(OpenUiEval.UiNode n) {
        TextView code = text(n.string("code"), 13, R.color.agent_text);
        code.setTypeface(Typeface.MONOSPACE);
        code.setTextIsSelectable(true);
        HorizontalScrollView scroll = new HorizontalScrollView(getContext());
        scroll.addView(code);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        bg.setColor(color(R.color.agent_code_band));
        bg.setStroke(Math.max(1, dp(1) / 2), color(R.color.agent_border));
        scroll.setBackground(bg);
        scroll.setPadding(dp(12), dp(10), dp(12), dp(10));
        return scroll;
    }

    private View tabs(OpenUiEval.UiNode n, String formId) {
        String key = "tabs" + (mKeyCounter++);
        List<OpenUiEval.UiNode> items = nodes(n.arg("items"));
        if (items.isEmpty()) {
            return null;
        }
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(VERTICAL);
        FlowLayout bar = new FlowLayout(getContext(), dp(6), dp(6), false);
        LinearLayout pages = new LinearLayout(getContext());
        pages.setOrientation(VERTICAL);
        int selected = Math.min(items.size() - 1, mUiState.containsKey(key) ? mUiState.get(key) : 0);
        List<TextView> heads = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            OpenUiEval.UiNode item = items.get(i);
            TextView head = text(item.string("label"), 13, R.color.agent_text);
            head.setPadding(dp(12), dp(6), dp(12), dp(7));
            heads.add(head);
            bar.addView(head);
            View page = column(children(item.arg("children"), formId), dp(10));
            page.setVisibility(i == selected ? VISIBLE : GONE);
            pages.addView(page, matchWidth());
            final int index = i;
            head.setOnClickListener(v -> {
                mUiState.put(key, index);
                for (int j = 0; j < heads.size(); j++) {
                    styleTab(heads.get(j), j == index);
                    pages.getChildAt(j).setVisibility(j == index ? VISIBLE : GONE);
                }
            });
            styleTab(head, i == selected);
        }
        box.addView(bar, matchWidth());
        LayoutParams lp = matchWidth();
        lp.topMargin = dp(10);
        box.addView(pages, lp);
        return box;
    }

    private void styleTab(TextView head, boolean selected) {
        head.setBackgroundResource(selected ? R.drawable.agent_bg_button_primary : R.drawable.agent_bg_button_neutral);
        head.setTextColor(color(selected ? R.color.agent_send_fg : R.color.agent_text));
    }

    private View accordion(OpenUiEval.UiNode n, String formId) {
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(VERTICAL);
        for (OpenUiEval.UiNode item : nodes(n.arg("items"))) {
            String key = "acc" + (mKeyCounter++);
            boolean open = mUiState.containsKey(key) ? mUiState.get(key) == 1 : OpenUiEval.truthy(item.arg("open"));
            TextView head = text((open ? "▾  " : "▸  ") + item.string("title"), 15, R.color.agent_text);
            head.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            head.setPadding(0, dp(10), 0, dp(10));
            head.setBackgroundResource(R.drawable.agent_bg_row);
            View body = column(children(item.arg("children"), formId), dp(8));
            body.setPadding(dp(18), 0, 0, dp(10));
            body.setVisibility(open ? VISIBLE : GONE);
            head.setOnClickListener(v -> {
                boolean nowOpen = body.getVisibility() != VISIBLE;
                mUiState.put(key, nowOpen ? 1 : 0);
                body.setVisibility(nowOpen ? VISIBLE : GONE);
                head.setText((nowOpen ? "▾  " : "▸  ") + item.string("title"));
            });
            box.addView(head, matchWidth());
            box.addView(body, matchWidth());
            View rule = new View(getContext());
            rule.setBackgroundColor(color(R.color.agent_border));
            box.addView(rule, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2)));
        }
        return box;
    }

    private View button(OpenUiEval.UiNode n, String formId) {
        TextView b = text(n.string("label"), 14, R.color.agent_text);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(dp(40));
        b.setPadding(dp(16), dp(9), dp(16), dp(9));
        String variant = n.string("variant");
        if ("primary".equals(variant)) {
            b.setBackgroundResource(R.drawable.agent_bg_button_primary);
            b.setTextColor(color(R.color.agent_send_fg));
        } else if ("ghost".equals(variant)) {
            b.setBackgroundResource(R.drawable.agent_bg_row);
            b.setTextColor(color(R.color.agent_link));
        } else {
            b.setBackgroundResource(R.drawable.agent_bg_button_neutral);
            if ("danger".equals(variant)) {
                b.setTextColor(color(R.color.agent_error));
            }
        }
        Object action = n.arg("action");
        if (action instanceof OpenUiEval.Action) {
            b.setOnClickListener(v -> run((OpenUiEval.Action) action, formId));
        } else {
            b.setAlpha(0.6f);
        }
        return b;
    }

    private View buttons(Object list, String formId) {
        FlowLayout row = new FlowLayout(getContext(), dp(8), dp(8), false);
        for (View v : children(list, formId)) {
            row.addView(v);
        }
        return row;
    }

    private View form(OpenUiEval.UiNode n) {
        String id = n.string("id");
        if (TextUtils.isEmpty(id)) {
            id = "form" + (mKeyCounter++);
        }
        mFormFields.put(id, new ArrayList<>());
        LinearLayout box = column(children(n.arg("controls"), id), dp(12));
        Object buttons = n.arg("buttons");
        View row = buttons instanceof OpenUiEval.UiNode && "Buttons".equals(((OpenUiEval.UiNode) buttons).name)
                ? buttons(((OpenUiEval.UiNode) buttons).arg("buttons"), id) : render(buttons, id);
        if (row != null) {
            LayoutParams lp = matchWidth();
            lp.topMargin = dp(14);
            box.addView(row, lp);
        }
        return box;
    }

    private View formControl(OpenUiEval.UiNode n, String formId) {
        LinearLayout box = new LinearLayout(getContext());
        box.setOrientation(VERTICAL);
        TextView label = text(n.string("label"), 13, R.color.agent_text);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        box.addView(label);
        View field = render(n.arg("field"), formId);
        if (field != null) {
            LayoutParams lp = matchWidth();
            lp.topMargin = dp(5);
            box.addView(field, lp);
        }
        String hint = n.string("hint");
        if (!TextUtils.isEmpty(hint)) {
            LayoutParams lp = matchWidth();
            lp.topMargin = dp(3);
            box.addView(text(hint, 12, R.color.agent_text_secondary), lp);
        }
        return box;
    }

    private View input(OpenUiEval.UiNode n, String formId) {
        String name = fieldName(n);
        boolean area = "TextArea".equals(n.name);
        EditText e = new EditText(getContext());
        e.setBackgroundResource(R.drawable.agent_bg_input);
        e.setPadding(dp(12), dp(9), dp(12), dp(9));
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        e.setTextColor(color(R.color.agent_text));
        e.setHintTextColor(color(R.color.agent_text_tertiary));
        String placeholder = n.string("placeholder");
        if (placeholder != null) {
            e.setHint(placeholder);
        }
        String type = area ? null : n.string("type");
        int inputType;
        if ("number".equals(type)) {
            inputType = InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED;
        } else if ("email".equals(type)) {
            inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS;
        } else if ("password".equals(type)) {
            inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        } else if ("url".equals(type)) {
            inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI;
        } else {
            inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES;
        }
        if (area) {
            inputType |= InputType.TYPE_TEXT_FLAG_MULTI_LINE;
            e.setMinLines(3);
            e.setGravity(Gravity.TOP | Gravity.START);
        } else {
            e.setSingleLine(true);
        }
        e.setInputType(inputType);
        String bound = n.boundState("value");
        Object initial = mForm.containsKey(name) ? mForm.get(name) : n.arg("value");
        String text = initial == null ? "" : OpenUiEval.toText(initial);
        e.setText(text);
        mForm.put(name, text);
        e.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                mForm.put(name, s.toString());
                if (bound != null) {
                    // Typing updates the bound variable without redrawing (which would steal focus).
                    mState.put(bound, "number".equals(type) ? (Object) OpenUiEval.number(s.toString()) : s.toString());
                }
                e.setError(null);
            }
        });
        List<String> rules = rules(n.arg("rules"));
        if ("email".equals(type) && !rules.contains("email")) {
            rules.add("email");
        }
        if (formId != null && mFormFields.containsKey(formId)) {
            mFormFields.get(formId).add(new Field(name, rules, e));
        }
        return e;
    }

    private View select(OpenUiEval.UiNode n) {
        String name = fieldName(n);
        List<String> values = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        Object items = n.arg("items");
        if (items instanceof List) {
            for (Object o : (List<?>) items) {
                if (o instanceof OpenUiEval.UiNode) {
                    OpenUiEval.UiNode item = (OpenUiEval.UiNode) o;
                    String v = item.string("value");
                    String l = item.string("label");
                    values.add(v == null ? "" : v);
                    labels.add(TextUtils.isEmpty(l) ? v : l);
                } else if (o != null) {
                    values.add(OpenUiEval.toText(o));
                    labels.add(OpenUiEval.toText(o));
                }
            }
        }
        String bound = n.boundState("value");
        Object initial = mForm.containsKey(name) ? mForm.get(name) : n.arg("value");
        String placeholder = n.string("placeholder");
        TextView field = text("", 15, R.color.agent_text);
        field.setBackgroundResource(R.drawable.agent_bg_input);
        field.setPadding(dp(12), dp(10), dp(12), dp(10));
        field.setCompoundDrawablePadding(dp(8));
        final String[] current = {initial == null ? "" : OpenUiEval.toText(initial)};
        Runnable show = () -> {
            int i = values.indexOf(current[0]);
            field.setText(i >= 0 ? labels.get(i) + "  ▾" : (placeholder == null ? "" : placeholder) + "  ▾");
            field.setTextColor(color(i >= 0 ? R.color.agent_text : R.color.agent_text_tertiary));
        };
        show.run();
        mForm.put(name, current[0]);
        field.setOnClickListener(v -> new AlertDialog.Builder(getContext())
                .setSingleChoiceItems(labels.toArray(new String[0]), values.indexOf(current[0]), (d, which) -> {
                    current[0] = values.get(which);
                    mForm.put(name, current[0]);
                    if (bound != null) {
                        mState.put(bound, current[0]);
                        rebuild(); // A choice may change what is shown.
                    } else {
                        show.run();
                    }
                    d.dismiss();
                })
                .show());
        return field;
    }

    private View checkbox(OpenUiEval.UiNode n) {
        String name = fieldName(n);
        CheckBox box = new CheckBox(getContext());
        box.setText(n.string("label"));
        box.setTextColor(color(R.color.agent_body_text));
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        String bound = n.boundState("value");
        Object initial = mForm.containsKey(name) ? mForm.get(name) : n.arg("value");
        box.setChecked(OpenUiEval.truthy(initial));
        mForm.put(name, box.isChecked());
        box.setOnCheckedChangeListener((b, checked) -> {
            mForm.put(name, checked);
            if (bound != null) {
                mState.put(bound, checked);
                post(this::rebuild);
            }
        });
        return box;
    }

    private View slider(OpenUiEval.UiNode n) {
        String name = fieldName(n);
        double min = OpenUiEval.number(n.arg("min"));
        double max = n.arg("max") == null ? 100 : OpenUiEval.number(n.arg("max"));
        double step = n.arg("step") == null ? 1 : Math.max(1e-9, OpenUiEval.number(n.arg("step")));
        if (max <= min) {
            max = min + 1;
        }
        int steps = (int) Math.max(1, Math.min(10000, Math.round((max - min) / step)));
        Object initial = mForm.containsKey(name) ? mForm.get(name) : n.arg("value");
        double value = initial == null ? min : OpenUiEval.number(initial);
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        SeekBar bar = new SeekBar(getContext());
        bar.setMax(steps);
        bar.setProgress((int) Math.round((value - min) / step));
        TextView label = text(OpenUiEval.toText(value), 14, R.color.agent_text);
        label.setMinWidth(dp(40));
        label.setGravity(Gravity.END);
        mForm.put(name, value);
        String bound = n.boundState("value");
        final double fMin = min;
        final double fStep = step;
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                double v = fMin + progress * fStep;
                mForm.put(name, v);
                label.setText(OpenUiEval.toText(v));
                if (bound != null) {
                    mState.put(bound, v);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (bound != null) {
                    rebuild();
                }
            }
        });
        row.addView(bar, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(label);
        return row;
    }

    /** Unknown component: show its children if it has any, else nothing (it may be a typo). */
    private View unknown(OpenUiEval.UiNode n, String formId) {
        List<View> kids = new ArrayList<>();
        for (Object a : n.args) {
            if (a instanceof OpenUiEval.UiNode || a instanceof List) {
                kids.addAll(children(a, formId));
            }
        }
        if (kids.isEmpty()) {
            String s = n.args.isEmpty() ? "" : OpenUiEval.toText(n.args.get(0));
            return s.isEmpty() ? null : markdownText(s, 15, R.color.agent_body_text);
        }
        return column(kids, dp(10));
    }

    // ------------------------------------------------------------------ actions

    private void run(OpenUiEval.Action action, String formId) {
        if (formId != null && !validate(formId)) {
            return;
        }
        boolean redraw = false;
        for (OpenUiParser.Call step : action.steps) {
            switch (step.name) {
                case "ToAssistant": {
                    String message = step.args.isEmpty() ? "" : OpenUiEval.toText(mEval.eval(step.args.get(0)));
                    Object context = step.args.size() > 1 ? mEval.eval(step.args.get(1)) : null;
                    mHost.sendPrompt(prompt(message, context, formId));
                    break;
                }
                case "OpenUrl":
                    if (!step.args.isEmpty()) {
                        mHost.openUrl(OpenUiEval.toText(mEval.eval(step.args.get(0))));
                    }
                    break;
                case "Set":
                    if (step.args.size() >= 2 && step.args.get(0) instanceof OpenUiParser.StateRef) {
                        mState.put(((OpenUiParser.StateRef) step.args.get(0)).name, mEval.eval(step.args.get(1)));
                        redraw = true;
                    }
                    break;
                case "Reset":
                    for (OpenUiParser.Node a : step.args) {
                        if (a instanceof OpenUiParser.StateRef) {
                            String name = ((OpenUiParser.StateRef) a).name;
                            OpenUiParser.Node def = mEval.program().state.get(name);
                            mState.put(name, def == null ? null : mEval.eval(def));
                            redraw = true;
                        }
                    }
                    break;
                default:
                    break; // @Run (queries/mutations) and custom actions are not supported.
            }
        }
        if (redraw) {
            rebuild();
        }
    }

    private boolean validate(String formId) {
        List<Field> fields = mFormFields.get(formId);
        if (fields == null) {
            return true;
        }
        boolean ok = true;
        for (Field f : fields) {
            String v = f.input.getText().toString().trim();
            if (f.rules.contains("required") && v.isEmpty()) {
                f.input.setError(getContext().getString(R.string.agent_openui_required));
                ok = false;
            } else if (f.rules.contains("email") && !v.isEmpty() && !Patterns.EMAIL_ADDRESS.matcher(v).matches()) {
                f.input.setError(getContext().getString(R.string.agent_openui_invalid_email));
                ok = false;
            }
        }
        if (!ok) {
            for (Field f : fields) {
                if (f.input.getError() != null) {
                    f.input.requestFocus();
                    break;
                }
            }
        }
        return ok;
    }

    /** The user message for @ToAssistant: the text plus the form values and context, as JSON. */
    private String prompt(String message, Object context, String formId) {
        StringBuilder s = new StringBuilder(message);
        try {
            if (!mForm.isEmpty()) {
                JSONObject form = new JSONObject();
                for (Map.Entry<String, Object> e : mForm.entrySet()) {
                    form.put(e.getKey(), json(e.getValue()));
                }
                s.append("\n\nForm").append(formId != null ? " \"" + formId + "\"" : "").append(": ").append(form);
            }
            if (context != null) {
                s.append("\n\nContext: ").append(json(context));
            }
        } catch (org.json.JSONException ignored) {
        }
        return s.toString();
    }

    private static Object json(Object v) throws org.json.JSONException {
        if (v instanceof Map) {
            JSONObject o = new JSONObject();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                o.put(String.valueOf(e.getKey()), json(e.getValue()));
            }
            return o;
        }
        if (v instanceof List) {
            org.json.JSONArray a = new org.json.JSONArray();
            for (Object o : (List<?>) v) {
                a.put(json(o));
            }
            return a;
        }
        if (v instanceof Double) {
            double d = (Double) v;
            return d == Math.rint(d) && Math.abs(d) < 1e15 ? (Object) (long) d : d;
        }
        return v == null ? JSONObject.NULL : v instanceof Boolean ? v : OpenUiEval.toText(v);
    }

    // ------------------------------------------------------------------ helpers

    private String fieldName(OpenUiEval.UiNode n) {
        String name = n.string("name");
        return TextUtils.isEmpty(name) ? n.name.toLowerCase(java.util.Locale.ROOT) + (mKeyCounter++) : name;
    }

    private static List<String> rules(Object arg) {
        List<String> out = new ArrayList<>();
        if (arg instanceof List) {
            for (Object o : (List<?>) arg) {
                out.add(OpenUiEval.toText(o).trim().toLowerCase(java.util.Locale.ROOT));
            }
        } else if (arg instanceof String) {
            for (String r : ((String) arg).split("[,|\\s]+")) {
                out.add(r.trim().toLowerCase(java.util.Locale.ROOT));
            }
        } else if (Boolean.TRUE.equals(arg)) {
            out.add("required");
        }
        return out;
    }

    private static List<OpenUiEval.UiNode> nodes(Object arg) {
        List<OpenUiEval.UiNode> out = new ArrayList<>();
        if (arg instanceof List) {
            for (Object o : (List<?>) arg) {
                if (o instanceof OpenUiEval.UiNode) {
                    out.add((OpenUiEval.UiNode) o);
                }
            }
        }
        return out;
    }

    private static List<Object> single(Object o) {
        List<Object> list = new ArrayList<>();
        List<Object> inner = new ArrayList<>();
        inner.add(o);
        list.add(inner);
        return list;
    }

    private int gap(String gap) {
        if ("none".equals(gap)) {
            return 0;
        }
        if ("s".equals(gap)) {
            return dp(6);
        }
        if ("l".equals(gap)) {
            return dp(20);
        }
        return dp(12);
    }

    private LinearLayout column(List<View> kids, int gap) {
        LinearLayout col = new LinearLayout(getContext());
        col.setOrientation(VERTICAL);
        for (int i = 0; i < kids.size(); i++) {
            LayoutParams lp = matchWidth();
            if (i > 0) {
                lp.topMargin = gap;
            }
            col.addView(kids.get(i), lp);
        }
        return col;
    }

    private TextView text(String s, int sp, int colorRes) {
        TextView t = new TextView(getContext());
        t.setText(s == null ? "" : s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color(colorRes));
        return t;
    }

    private TextView markdownText(String s, int sp, int colorRes) {
        TextView t = text("", sp, colorRes);
        t.setLineSpacing(dp(3), 1f);
        t.setLinkTextColor(color(R.color.agent_link));
        mHost.markdown(t, s == null ? "" : s);
        return t;
    }

    private LayoutParams matchWidth() {
        return new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int color(int res) {
        return ContextCompat.getColor(getContext(), res);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /**
     * Lays children out left to right and wraps. With {@code equalColumns}, every child gets the
     * same width (as many columns as fit at 100dp minimum), like a responsive grid.
     */
    @SuppressLint("ViewConstructor")
    static final class FlowLayout extends ViewGroup {
        private final int mHGap;
        private final int mVGap;
        private final boolean mEqualColumns;

        FlowLayout(Context context, int hGap, int vGap, boolean equalColumns) {
            super(context);
            mHGap = hGap;
            mVGap = vGap;
            mEqualColumns = equalColumns;
        }

        private int columns(int width) {
            int n = 0;
            for (int i = 0; i < getChildCount(); i++) {
                if (getChildAt(i).getVisibility() != GONE) {
                    n++;
                }
            }
            int min = Math.round(100 * getResources().getDisplayMetrics().density);
            return Math.max(1, Math.min(n, (width + mHGap) / (min + mHGap)));
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int width = MeasureSpec.getSize(widthSpec);
            int x = 0, y = 0, rowH = 0, used = 0;
            int cols = mEqualColumns ? columns(width) : 0;
            int colW = mEqualColumns ? (width - mHGap * (cols - 1)) / cols : 0;
            int inRow = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                if (c.getVisibility() == GONE) {
                    continue;
                }
                if (mEqualColumns) {
                    c.measure(MeasureSpec.makeMeasureSpec(colW, MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                    if (inRow == cols) {
                        y += rowH + mVGap;
                        rowH = 0;
                        inRow = 0;
                    }
                    inRow++;
                    rowH = Math.max(rowH, c.getMeasuredHeight());
                    used = width;
                } else {
                    c.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST),
                            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                    int w = c.getMeasuredWidth();
                    if (x > 0 && x + w > width) {
                        x = 0;
                        y += rowH + mVGap;
                        rowH = 0;
                    }
                    x += w + mHGap;
                    used = Math.max(used, x - mHGap);
                    rowH = Math.max(rowH, c.getMeasuredHeight());
                }
            }
            int w = MeasureSpec.getMode(widthSpec) == MeasureSpec.EXACTLY ? width : Math.min(width, used);
            setMeasuredDimension(w, y + rowH);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int width = r - l;
            int x = 0, y = 0, rowH = 0, inRow = 0;
            int cols = mEqualColumns ? columns(width) : 0;
            int colW = mEqualColumns ? (width - mHGap * (cols - 1)) / cols : 0;
            // Equal columns: children of one row share the row's height.
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                if (c.getVisibility() == GONE) {
                    continue;
                }
                if (mEqualColumns) {
                    if (inRow == cols) {
                        y += rowH + mVGap;
                        rowH = 0;
                        inRow = 0;
                    }
                    int cx = inRow * (colW + mHGap);
                    if (getLayoutDirection() == LAYOUT_DIRECTION_RTL) {
                        cx = width - cx - colW;
                    }
                    c.layout(cx, y, cx + colW, y + c.getMeasuredHeight());
                    rowH = Math.max(rowH, c.getMeasuredHeight());
                    inRow++;
                } else {
                    int w = c.getMeasuredWidth();
                    if (x > 0 && x + w > width) {
                        x = 0;
                        y += rowH + mVGap;
                        rowH = 0;
                    }
                    int cx = getLayoutDirection() == LAYOUT_DIRECTION_RTL ? width - x - w : x;
                    c.layout(cx, y, cx + w, y + c.getMeasuredHeight());
                    x += w + mHGap;
                    rowH = Math.max(rowH, c.getMeasuredHeight());
                }
            }
        }
    }
}
