package com.agentic.desktop;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** One agent's browser: what is known about its page, and what can be asked of it. */
final class BrowserPage {

    /** A script failed in the page. */
    static final class ScriptError extends Exception {
        ScriptError(String message) {
            super(message);
        }
    }

    private static final int CONSOLE_MAX = 400;
    private static final long ACTION_MS = 4000;
    private static final Map<String, String> KEYS = Map.ofEntries(
            Map.entry("enter", "Return"), Map.entry("return", "Return"), Map.entry("tab", "Tab"),
            Map.entry("escape", "Escape"), Map.entry("esc", "Escape"), Map.entry("backspace", "BackSpace"),
            Map.entry("delete", "Delete"), Map.entry("space", " "), Map.entry("arrowdown", "Down"), Map.entry("down", "Down"),
            Map.entry("arrowup", "Up"), Map.entry("up", "Up"), Map.entry("arrowleft", "Left"), Map.entry("left", "Left"),
            Map.entry("arrowright", "Right"), Map.entry("right", "Right"), Map.entry("pagedown", "Page_Down"),
            Map.entry("pageup", "Page_Up"), Map.entry("home", "Home"), Map.entry("end", "End"), Map.entry("insert", "Insert"));
    private static final Map<String, Integer> MODIFIERS = Map.of("shift", 1, "control", 4, "ctrl", 4, "alt", 8, "meta", 64);

    private record LogEntry(long seq, int page, String line, boolean notable) {
    }

    final String id;
    final Conversation conversation;
    /** Null for the conversation's own browser, else the sub-agent's task. */
    final String label;
    private final Browser browser;

    private final ArrayDeque<LogEntry> console = new ArrayDeque<>();
    private long logSeq;
    private long logReported;
    /** Counts pages; lines of older ones are left out by default. */
    private int pageNumber;

    private volatile JsonObject state = new JsonObject();
    private volatile int width = 1280;
    private volatile int height = 800;
    private volatile boolean uploaded;
    private volatile boolean desktop = true;
    private volatile String lastAction = "";
    private volatile long lastActionAt;
    volatile long usedAt = System.currentTimeMillis();
    volatile boolean ended;
    volatile boolean watched;

    BrowserPage(Browser browser, String id, Conversation conversation, String label) {
        this.browser = browser;
        this.id = id;
        this.conversation = conversation;
        this.label = label;
    }

    // ------------------------------------------------------------------ what the page process says

    void setState(JsonObject o) {
        state = o;
    }

    void setViewport(int w, int h) {
        width = w;
        height = h;
    }

    void uploaded() {
        uploaded = true;
    }

    void log(String line, boolean notable, boolean newPage) {
        synchronized (console) {
            if (newPage) {
                pageNumber++;
            }
            console.addLast(new LogEntry(++logSeq, pageNumber, line, notable));
            while (console.size() > CONSOLE_MAX) {
                console.removeFirst();
            }
        }
    }

    /** The log of the current page, or of every page kept. */
    String consoleLog(boolean all) {
        StringBuilder sb = new StringBuilder();
        synchronized (console) {
            for (LogEntry e : console) {
                if (all || e.page == pageNumber) {
                    sb.append(e.line).append('\n');
                }
            }
            logReported = logSeq;
        }
        return sb.toString();
    }

    /** Errors, failed requests, downloads and dialogs not reported yet; marks them reported. */
    String takeNotable() {
        StringBuilder sb = new StringBuilder();
        synchronized (console) {
            for (LogEntry e : console) {
                if (e.seq > logReported && e.notable) {
                    sb.append(e.line).append('\n');
                }
            }
            logReported = logSeq;
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ state

    String url() {
        return text("url");
    }

    private String text(String key) {
        JsonElement value = state.get(key);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    boolean loading() {
        return state.has("loading") && state.get("loading").getAsBoolean();
    }

    int viewportWidth() {
        return width;
    }

    int viewportHeight() {
        return height;
    }

    String viewportCss() {
        return width + "×" + height;
    }

    /** For windows. */
    JsonObject view() {
        JsonObject o = state.deepCopy();
        o.addProperty("id", id);
        o.addProperty("conversation", conversation.id);
        o.addProperty("conversationTitle", conversation.title);
        o.addProperty("label", label);
        o.addProperty("ended", ended);
        o.addProperty("w", width);
        o.addProperty("h", height);
        o.addProperty("action", System.currentTimeMillis() - lastActionAt < ACTION_MS ? lastAction : "");
        return o;
    }

    /** What the agent does now, shown over the page for a moment. */
    void action(String what) {
        lastAction = what;
        lastActionAt = System.currentTimeMillis();
        usedAt = lastActionAt;
        browser.changed(0);
        browser.changed(ACTION_MS + 100);
    }

    // ------------------------------------------------------------------ operations

    private JsonElement ask(String method, JsonObject m, long timeoutMs) throws Exception {
        return browser.ask(id, method, m, timeoutMs);
    }

    void load(String url) throws Exception {
        JsonObject m = new JsonObject();
        m.addProperty("url", url);
        state = ask("load", m, 20_000).getAsJsonObject();
    }

    void navigate(String how) throws Exception {
        JsonObject m = new JsonObject();
        m.addProperty("how", how);
        ask("navigate", m, 5000);
    }

    /** Waits until the page stops loading, or the timeout. Returns a load error, if any. */
    String waitForLoad(long timeoutMs, BooleanSupplier abort) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        long idleSince = -1;
        while (System.currentTimeMillis() < end && (abort == null || !abort.getAsBoolean())) {
            if (loading()) {
                idleSince = -1;
            } else if (idleSince < 0) {
                idleSince = System.currentTimeMillis();
            } else if (System.currentTimeMillis() - idleSince >= 300) {
                break;
            }
            Thread.sleep(50);
        }
        String error = text("error");
        return error.isEmpty() ? null : error;
    }

    /** The script's value as JSON; "null" when there is none or it failed. */
    String eval(String script, long timeoutMs) throws Exception {
        try {
            return evalOrThrow(script, timeoutMs);
        } catch (ScriptError e) {
            return "null";
        }
    }

    String evalOrThrow(String script, long timeoutMs) throws Exception {
        JsonObject m = new JsonObject();
        m.addProperty("script", script);
        try {
            return ask("eval", m, timeoutMs).getAsString();
        } catch (Browser.Refused e) {
            throw new ScriptError(e.getMessage());
        }
    }

    /** A real click at a point of the page, in CSS pixels. */
    void tap(double x, double y) throws Exception {
        JsonObject m = new JsonObject();
        m.addProperty("x", x);
        m.addProperty("y", y);
        ask("click", m, 5000);
        Thread.sleep(80); // Until the button is up again.
    }

    void key(String name, int modifiers) throws Exception {
        ask("focus", new JsonObject(), 5000);
        JsonObject m = new JsonObject();
        m.addProperty("key", name);
        m.addProperty("modifiers", modifiers);
        ask("key", m, 5000);
    }

    /** Presses a key by the name pages know it by, such as "ArrowDown" or "Control+a". */
    boolean press(String key) throws Exception {
        int modifiers = 0;
        String name = key;
        for (int plus; (plus = name.indexOf('+')) > 0 && plus < name.length() - 1; ) {
            Integer modifier = MODIFIERS.get(name.substring(0, plus).toLowerCase(Locale.ROOT));
            if (modifier == null) {
                return false;
            }
            modifiers |= modifier;
            name = name.substring(plus + 1);
        }
        String known = KEYS.get(name.toLowerCase(Locale.ROOT));
        if (known == null && !name.matches("F([1-9]|1[0-2])") && name.codePointCount(0, name.length()) != 1) {
            return false;
        }
        key(known == null ? name : known, modifiers);
        return true;
    }

    JsonObject screenshot(int maxWidth) throws Exception {
        JsonObject m = new JsonObject();
        m.addProperty("width", maxWidth);
        return ask("screenshot", m, 15_000).getAsJsonObject();
    }

    void setViewportCss(int w, int h) throws Exception {
        JsonObject m = new JsonObject();
        m.addProperty("w", w);
        m.addProperty("h", h);
        JsonArray size = ask("viewport", m, 5000).getAsJsonArray();
        setViewport(size.get(0).getAsInt(), size.get(1).getAsInt());
    }

    /** Sites also look at the user agent, not only the window size. Reloads when it changes; whether it did. */
    boolean setDesktop(boolean on) throws Exception {
        if (desktop == on) {
            return false;
        }
        desktop = on;
        JsonObject m = new JsonObject();
        m.addProperty("on", on);
        state = ask("desktop", m, 5000).getAsJsonObject();
        return loading();
    }

    /** The next file chooser the page opens gets these files; null for none. */
    void setPendingUploads(List<Path> files) throws Exception {
        uploaded = false;
        JsonObject m = new JsonObject();
        JsonArray list = new JsonArray();
        if (files != null) {
            files.forEach(f -> list.add(f.toString()));
        }
        m.add("files", files == null ? com.google.gson.JsonNull.INSTANCE : list);
        ask("uploads", m, 5000);
    }

    boolean uploadConsumed() {
        return uploaded;
    }

    /** Why this page may not have a file, or null. */
    String refuses(Path file) {
        return browser.refuses(conversation, file);
    }
}
