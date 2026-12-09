package com.termux.app.browser;

import android.content.Context;
import android.view.KeyEvent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;

import java.util.Locale;
import java.util.function.BooleanSupplier;

/** The agent's {@code browser} tool: one tool with an {@code action}, backed by {@link AgentBrowser}. */
public final class BrowserTool implements Tool {

    public static final String NAME = "browser";
    private static final int SNAPSHOT_CHARS = 6000;
    private static final int RESULT_CHARS = 8000;
    private static final long LOAD_TIMEOUT_MS = 20000;
    private static final long SCRIPT_TIMEOUT_MS = 10000;

    private final AgentBrowser mBrowser;
    private final ToolSpec mSpec;

    public BrowserTool(Context context) {
        mBrowser = AgentBrowser.get(context);
        mSpec = new ToolSpec(NAME,
                "Control a web browser to open and test web pages, including servers you start with the shell "
                        + "(http://localhost:PORT) and local files (file:///path). It keeps running in the background "
                        + "and the user can watch it. Actions:\n"
                        + "- open {url}: load a page.\n"
                        + "- snapshot: the page as text, with every link, button and field numbered [n].\n"
                        + "- click {ref} (an [n] from the last snapshot), or {x, y} in screenshot pixels.\n"
                        + "- type {ref, text, clear?, submit?}: type into a field (submit presses Enter); "
                        + "for a select, text is the option to pick.\n"
                        + "- press {key}: Enter, Tab, Escape, Backspace, ArrowDown, ArrowUp, Space...\n"
                        + "- scroll {direction: down|up|top|bottom} or {ref}.\n"
                        + "- screenshot: see the page as an image (needs a model with image input).\n"
                        + "- back, forward, reload.\n"
                        + "- resize {device: phone|tablet|desktop|default} or {width, height} in CSS pixels: "
                        + "change the window size to test responsive layouts.\n"
                        + "- eval {script}: run JavaScript in the page and return its value (Promises are awaited).\n"
                        + "- console: the page's console messages and JavaScript errors.\n"
                        + "- wait {seconds} or {text}: wait, or wait until the text appears.\n"
                        + "Actions that change the page return a fresh snapshot; [n] numbers change with each snapshot.",
                parameters());
    }

    @Override
    public ToolSpec spec() {
        return mSpec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        String action = string(args, "action", "").toLowerCase(Locale.ROOT).trim();
        BooleanSupplier abort = context.abort();
        switch (action) {
            case "open":
            case "navigate":
            case "goto": {
                String url = AgentBrowser.normalizeUrl(string(args, "url", ""));
                if ("about:blank".equals(url)) {
                    return "Error: open needs a url";
                }
                mBrowser.action("open " + url);
                mBrowser.load(url);
                String error = mBrowser.waitForLoad(LOAD_TIMEOUT_MS, abort);
                return (error != null ? "Failed to load " + url + ": " + error + "\n\n" : "") + snapshot();
            }
            case "snapshot":
                mBrowser.action("read the page");
                return snapshot();
            case "click":
                return click(args, abort);
            case "type":
            case "fill":
            case "select":
                return type(args, abort);
            case "press":
                return press(string(args, "key", "Enter"), abort);
            case "scroll": {
                String dir = string(args, "direction", "down").toLowerCase(Locale.ROOT);
                int ref = integer(args, "ref", 0);
                mBrowser.action(ref > 0 ? "scroll to [" + ref + "]" : "scroll " + dir);
                String r = text(mBrowser.eval(BrowserScripts.scroll(dir, ref), SCRIPT_TIMEOUT_MS));
                if (r.startsWith("Error")) {
                    return r;
                }
                Thread.sleep(250);
                return ("ok".equals(r) ? "" : r + "\n\n") + snapshot();
            }
            case "screenshot":
                return screenshot(context);
            case "back":
            case "forward":
            case "reload":
                mBrowser.action(action);
                mBrowser.navigate(action);
                Thread.sleep(300);
                mBrowser.waitForLoad(LOAD_TIMEOUT_MS, abort);
                return snapshot();
            case "resize":
            case "viewport":
                return resize(args, abort);
            case "eval":
            case "evaluate":
            case "js":
                return evaluate(string(args, "script", ""), abort);
            case "console": {
                String lines = mBrowser.takeConsole(true, false);
                return lines.isEmpty() ? "The console is empty." : clip(lines);
            }
            case "wait":
                return waitFor(args, abort);
            default:
                return "Error: unknown action \"" + action + "\". Use open, snapshot, click, type, press, scroll, "
                        + "screenshot, back, forward, reload, resize, eval, console or wait.";
        }
    }

    // ---- Actions ----------------------------------------------------------------------------

    private String snapshot() throws Exception {
        JsonElement json = parse(mBrowser.eval(BrowserScripts.snapshot(SNAPSHOT_CHARS), SCRIPT_TIMEOUT_MS));
        StringBuilder sb = new StringBuilder();
        if (json == null || !json.isJsonObject()) {
            sb.append("URL: ").append(mBrowser.url()).append("\n(no page content)");
        } else {
            JsonObject o = json.getAsJsonObject();
            String title = str(o, "title");
            sb.append("Page: ").append(title.isEmpty() ? "(untitled)" : title).append('\n');
            sb.append("URL: ").append(str(o, "url")).append('\n');
            int y = num(o, "y"), total = num(o, "total"), h = num(o, "h");
            sb.append("Scroll: ").append(y).append(" of ").append(Math.max(0, total - h)).append(" px")
                    .append(total > h ? "" : " (fits on screen)")
                    .append(", viewport ").append(num(o, "w")).append('×').append(h).append(" CSS px\n");
            String focus = str(o, "focus");
            if (!focus.isEmpty()) {
                sb.append("Focused: [").append(focus).append("]\n");
            }
            sb.append('\n').append(str(o, "text").isEmpty() ? "(the page has no text)" : str(o, "text"));
            if (o.has("cut") && o.get("cut").getAsBoolean()) {
                sb.append("\n… (cut here; scroll, or use eval to read a part of the page)");
            }
        }
        String errors = mBrowser.takeConsole(false, true);
        if (!errors.isEmpty()) {
            sb.append("\n\nConsole errors:\n").append(errors.trim());
        }
        return clip(sb.toString());
    }

    private String click(JsonObject args, BooleanSupplier abort) throws Exception {
        int ref = integer(args, "ref", 0);
        boolean live = mBrowser.live();
        String note = "";
        if (ref > 0) {
            mBrowser.action("click [" + ref + "]");
            JsonElement at = parse(mBrowser.eval(BrowserScripts.locate(ref), SCRIPT_TIMEOUT_MS));
            if (at == null || !at.isJsonObject()) {
                return "Error: no element [" + ref + "] on the page. Take a new snapshot.";
            }
            JsonObject o = at.getAsJsonObject();
            if (live) {
                Thread.sleep(150); // scrollIntoView
                at = parse(mBrowser.eval(BrowserScripts.locate(ref), SCRIPT_TIMEOUT_MS));
                o = at != null && at.isJsonObject() ? at.getAsJsonObject() : o;
                float scale = mBrowser.cssScale(num(o, "w"));
                mBrowser.tap((float) (dbl(o, "x") * scale), (float) (dbl(o, "y") * scale));
                if (o.has("covered") && o.get("covered").getAsBoolean()) {
                    note = "Note: another element covers [" + ref + "], so the tap may have hit that instead.\n\n";
                }
            } else if (!"true".equals(mBrowser.eval(BrowserScripts.clickRef(ref), SCRIPT_TIMEOUT_MS))) {
                return "Error: no element [" + ref + "] on the page. Take a new snapshot.";
            }
        } else if (args.has("x") && args.has("y")) {
            float x = (float) dbl(args, "x"), y = (float) dbl(args, "y");
            mBrowser.action("click " + Math.round(x) + "," + Math.round(y));
            float toView = mBrowser.viewportWidth() / (float) shotWidth();
            if (live) {
                mBrowser.tap(x * toView, y * toView);
            } else {
                int innerWidth = parse(mBrowser.eval(BrowserScripts.innerWidth(), SCRIPT_TIMEOUT_MS)).getAsInt();
                float toCss = toView / mBrowser.cssScale(innerWidth);
                mBrowser.eval(BrowserScripts.clickPoint(x * toCss, y * toCss), SCRIPT_TIMEOUT_MS);
            }
        } else {
            return "Error: click needs ref (from a snapshot) or x and y (screenshot pixels)";
        }
        settle(abort);
        return note + snapshot();
    }

    private String type(JsonObject args, BooleanSupplier abort) throws Exception {
        int ref = integer(args, "ref", 0);
        String text = string(args, "text", string(args, "value", string(args, "option", "")));
        boolean clear = bool(args, "clear", true);
        mBrowser.action("type into " + (ref > 0 ? "[" + ref + "]" : "the focused field"));
        String r = text(mBrowser.eval(BrowserScripts.type(ref, text, clear), SCRIPT_TIMEOUT_MS));
        if (!"ok".equals(r)) {
            return r.startsWith("Error") ? r : "Error: " + r;
        }
        if (bool(args, "submit", false)) {
            mBrowser.eval(BrowserScripts.submit(), SCRIPT_TIMEOUT_MS);
            settle(abort);
        } else {
            Thread.sleep(150);
        }
        return snapshot();
    }

    private String press(String key, BooleanSupplier abort) throws Exception {
        String k = key.trim();
        mBrowser.action("press " + k);
        if (k.equalsIgnoreCase("enter") || k.equalsIgnoreCase("return")) {
            mBrowser.eval(BrowserScripts.submit(), SCRIPT_TIMEOUT_MS);
        } else {
            int code = keyCode(k);
            if (code != KeyEvent.KEYCODE_UNKNOWN && mBrowser.live()) {
                mBrowser.key(code);
            } else {
                mBrowser.eval(BrowserScripts.syntheticKey(k), SCRIPT_TIMEOUT_MS);
            }
        }
        settle(abort);
        return snapshot();
    }

    private String screenshot(ToolContext context) throws Exception {
        if (!context.vision()) {
            return "Error: the current model has no image input, so it cannot see screenshots. Use snapshot to read the page.";
        }
        mBrowser.action("screenshot");
        String image = mBrowser.screenshot(shotWidth());
        context.attachImage(image);
        int h = Math.round(mBrowser.viewportHeight() * (shotWidth() / (float) mBrowser.viewportWidth()));
        return "Screenshot of " + mBrowser.url() + " (" + shotWidth() + "×" + h
                + " px; click {x, y} uses these pixels). It is attached after the tool results.";
    }

    private String resize(JsonObject args, BooleanSupplier abort) throws Exception {
        String device = string(args, "device", "").toLowerCase(Locale.ROOT).trim();
        int width = integer(args, "width", 0), height = integer(args, "height", 0);
        switch (device) {
            case "phone": case "mobile": width = 390; height = 844; break;
            case "tablet": width = 820; height = 1180; break;
            case "desktop": case "laptop": width = 1280; height = 800; break;
            case "default": case "reset": width = 0; height = 0; break;
            case "": break;
            default: return "Error: unknown device \"" + device + "\" (use phone, tablet, desktop or default)";
        }
        if (device.isEmpty() && (width <= 0 || height <= 0)) {
            return "Error: resize needs device, or width and height in CSS pixels";
        }
        if (width > 0) {
            // Larger pages cost memory (they are drawn at the screen's pixel density).
            width = Math.max(240, Math.min(1920, width));
            height = Math.max(240, Math.min(1600, height));
        }
        mBrowser.action(width > 0 ? "resize to " + width + "×" + height : "resize to fit the screen");
        mBrowser.setViewportCss(width, height);
        Thread.sleep(600); // relayout, resize handlers
        settle(abort);
        return "The window is now " + mBrowser.viewportCss() + " CSS px.\n\n" + snapshot();
    }

    private String evaluate(String script, BooleanSupplier abort) throws Exception {
        if (script.trim().isEmpty()) {
            return "Error: eval needs a script";
        }
        mBrowser.action("run JavaScript");
        String raw = text(mBrowser.eval(BrowserScripts.eval(script), SCRIPT_TIMEOUT_MS));
        long end = System.currentTimeMillis() + 30000;
        while ("__pending__".equals(raw)) {
            if (System.currentTimeMillis() > end || (abort != null && abort.getAsBoolean())) {
                return "Error: the Promise did not settle within 30 s";
            }
            Thread.sleep(200);
            raw = text(mBrowser.eval(BrowserScripts.evalPoll(), SCRIPT_TIMEOUT_MS));
        }
        JsonElement result = parse(raw);
        String out;
        if (result != null && result.isJsonObject() && result.getAsJsonObject().has("e")
                && result.getAsJsonObject().get("e").getAsString().contains("EvalError")) {
            // The page's Content-Security-Policy forbids eval: run the script directly instead.
            out = text(mBrowser.eval(script, SCRIPT_TIMEOUT_MS));
        } else if (result != null && result.isJsonObject() && result.getAsJsonObject().has("e")) {
            out = "JavaScript error: " + result.getAsJsonObject().get("e").getAsString();
        } else if (result != null && result.isJsonObject() && result.getAsJsonObject().has("v")) {
            JsonElement v = result.getAsJsonObject().get("v");
            out = v.isJsonPrimitive() && v.getAsJsonPrimitive().isString() ? v.getAsString() : v.toString();
        } else {
            out = raw;
        }
        String errors = mBrowser.takeConsole(false, true);
        return clip(out + (errors.isEmpty() ? "" : "\n\nConsole errors:\n" + errors.trim()));
    }

    private String waitFor(JsonObject args, BooleanSupplier abort) throws Exception {
        String text = string(args, "text", "");
        double seconds = Math.min(30, Math.max(0.1, args.has("seconds") ? dbl(args, "seconds") : (text.isEmpty() ? 1 : 10)));
        long end = System.currentTimeMillis() + Math.round(seconds * 1000);
        mBrowser.action(text.isEmpty() ? "wait" : "wait for \"" + text + "\"");
        if (text.isEmpty()) {
            while (System.currentTimeMillis() < end && (abort == null || !abort.getAsBoolean())) {
                Thread.sleep(100);
            }
            return snapshot();
        }
        while (System.currentTimeMillis() < end && (abort == null || !abort.getAsBoolean())) {
            if ("true".equals(mBrowser.eval(BrowserScripts.containsText(text), SCRIPT_TIMEOUT_MS))) {
                return snapshot();
            }
            Thread.sleep(300);
        }
        return "The text \"" + text + "\" did not appear within " + seconds + " s.\n\n" + snapshot();
    }

    /** After a click or key: a moment for handlers, then any navigation it started. */
    private void settle(BooleanSupplier abort) throws InterruptedException {
        Thread.sleep(400);
        if (mBrowser.loading()) {
            mBrowser.waitForLoad(LOAD_TIMEOUT_MS, abort);
        }
    }

    /** Screenshots are at most 720 px wide (1024 for a landscape window); click {x, y} uses these pixels. */
    private int shotWidth() {
        boolean landscape = mBrowser.viewportWidth() > mBrowser.viewportHeight();
        return Math.min(landscape ? 1024 : 720, mBrowser.viewportWidth());
    }

    private static int keyCode(String key) {
        switch (key.toLowerCase(Locale.ROOT)) {
            case "tab": return KeyEvent.KEYCODE_TAB;
            case "escape": case "esc": return KeyEvent.KEYCODE_ESCAPE;
            case "backspace": return KeyEvent.KEYCODE_DEL;
            case "delete": return KeyEvent.KEYCODE_FORWARD_DEL;
            case "space": case " ": return KeyEvent.KEYCODE_SPACE;
            case "arrowdown": case "down": return KeyEvent.KEYCODE_DPAD_DOWN;
            case "arrowup": case "up": return KeyEvent.KEYCODE_DPAD_UP;
            case "arrowleft": case "left": return KeyEvent.KEYCODE_DPAD_LEFT;
            case "arrowright": case "right": return KeyEvent.KEYCODE_DPAD_RIGHT;
            case "pagedown": return KeyEvent.KEYCODE_PAGE_DOWN;
            case "pageup": return KeyEvent.KEYCODE_PAGE_UP;
            case "home": return KeyEvent.KEYCODE_MOVE_HOME;
            case "end": return KeyEvent.KEYCODE_MOVE_END;
            default: return KeyEvent.KEYCODE_UNKNOWN;
        }
    }

    // ---- JSON helpers -----------------------------------------------------------------------

    private static JsonElement parse(String json) {
        try {
            return JsonParser.parseString(json);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** evaluateJavascript returns strings JSON-encoded; this unwraps them. */
    private static String text(String json) {
        JsonElement e = parse(json);
        if (e == null || e.isJsonNull()) {
            return "";
        }
        return e.isJsonPrimitive() ? e.getAsString() : e.toString();
    }

    private static String clip(String s) {
        return s.length() <= RESULT_CHARS ? s : s.substring(0, RESULT_CHARS) + "\n… [truncated]";
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }

    private static int num(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? Math.round(o.get(key).getAsFloat()) : 0;
    }

    private static double dbl(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsDouble() : 0;
    }

    private static String string(JsonObject args, String key, String def) {
        return args != null && args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsString() : def;
    }

    private static int integer(JsonObject args, String key, int def) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) {
            return def;
        }
        try {
            // Models sometimes send "[3]" or "3".
            return Integer.parseInt(args.get(key).getAsString().replaceAll("[^0-9]", ""));
        } catch (RuntimeException e) {
            return def;
        }
    }

    private static boolean bool(JsonObject args, String key, boolean def) {
        return args != null && args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsBoolean() : def;
    }

    private static JsonObject parameters() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject p = new JsonObject();
        JsonObject action = prop("string", "What to do.");
        JsonArray actions = new JsonArray();
        for (String a : new String[]{"open", "snapshot", "click", "type", "press", "scroll", "screenshot",
                "back", "forward", "reload", "resize", "eval", "console", "wait"}) {
            actions.add(a);
        }
        action.add("enum", actions);
        p.add("action", action);
        p.add("url", prop("string", "open: the address (https://..., http://localhost:8000, file:///path)."));
        p.add("ref", prop("integer", "click / type / scroll: an element number [n] from the last snapshot."));
        p.add("x", prop("number", "click: x in screenshot pixels, when there is no ref."));
        p.add("y", prop("number", "click: y in screenshot pixels, when there is no ref."));
        p.add("text", prop("string", "type: the text to enter (or the option of a select). wait: text to wait for."));
        p.add("clear", prop("boolean", "type: replace the field's text (default true) instead of adding to it."));
        p.add("submit", prop("boolean", "type: press Enter afterwards (default false)."));
        p.add("key", prop("string", "press: the key, e.g. Enter, Tab, Escape, Backspace, ArrowDown."));
        JsonObject direction = prop("string", "scroll: which way (default down).");
        JsonArray dirs = new JsonArray();
        for (String d : new String[]{"down", "up", "top", "bottom"}) {
            dirs.add(d);
        }
        direction.add("enum", dirs);
        p.add("direction", direction);
        JsonObject device = prop("string", "resize: a preset size (phone 390×844, tablet 820×1180, desktop 1280×800; default fits the screen).");
        JsonArray devices = new JsonArray();
        for (String d : new String[]{"phone", "tablet", "desktop", "default"}) {
            devices.add(d);
        }
        device.add("enum", devices);
        p.add("device", device);
        p.add("width", prop("integer", "resize: window width in CSS pixels."));
        p.add("height", prop("integer", "resize: window height in CSS pixels."));
        p.add("script", prop("string", "eval: JavaScript to run in the page; the value of the last expression is returned."));
        p.add("seconds", prop("number", "wait: how long (max 30)."));
        schema.add("properties", p);
        JsonArray required = new JsonArray();
        required.add("action");
        schema.add("required", required);
        return schema;
    }

    private static JsonObject prop(String type, String description) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.addProperty("description", description);
        return o;
    }
}
