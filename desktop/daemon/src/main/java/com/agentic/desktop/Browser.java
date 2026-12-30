package com.agentic.desktop;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.tool.ToolRegistry;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The agent's web browser. The pages are in a process of their own ({@code browser_host.py}),
 * which is started for the first page and ends with the last one. It draws on a display only it
 * has, so it works with no window open; windows that want to watch connect to it.
 *
 * <p>A conversation's browser stays after a run, so the next message can go on with the page. It
 * is closed with the conversation, by the user, or after half an hour of no one using it. A
 * sub-agent's goes when the sub-agent is done, or when the user stops looking at it.
 */
final class Browser implements Feature {

    /** The page process said no; the message says why. */
    static final class Refused extends Exception {
        Refused(String message) {
            super(message);
        }
    }

    private static final long UNUSED_MS = TimeUnit.MINUTES.toMillis(30);

    private final Host host;
    private final Gson gson = new GsonBuilder().serializeNulls().create();
    private final Map<String, BrowserPage> pages = new LinkedHashMap<>();
    /** Sub-agents' tasks, to name their browsers. */
    private final Map<String, String> titles = new ConcurrentHashMap<>();
    private final Map<Integer, CompletableFuture<JsonElement>> waiting = new ConcurrentHashMap<>();
    private final AtomicInteger ids = new AtomicInteger();
    private final AtomicBoolean telling = new AtomicBoolean();
    private final boolean available;
    private final Path socket;
    private Process process;
    private BufferedWriter out;
    private volatile Path downloads;

    Browser(Host host) {
        this.host = host;
        this.socket = host.dirs().runtime.resolve("browser");
        this.available = ui() != null && hasWebKit();
        host.method("browser.list", p -> list());
        host.method("browser.navigate", p -> {
            BrowserPage page = page(p.get("browser").getAsString());
            String how = p.get("how").getAsString();
            if (how.equals("open")) {
                page.load(normalizeUrl(p.get("url").getAsString()));
            } else {
                page.navigate(how);
            }
            return JsonNull.INSTANCE;
        });
        host.method("browser.open", p -> {
            if (!available) {
                throw new IllegalStateException("The browser needs the package gir1.2-webkit-6.0");
            }
            BrowserPage page = page(host.store().get(p.get("conversation").getAsString()), null);
            page.load(normalizeUrl(p.get("url").getAsString()));
            changed(0);
            return new com.google.gson.JsonPrimitive(page.id);
        });
        host.method("browser.close", p -> {
            close(p.get("browser").getAsString());
            return JsonNull.INSTANCE;
        });
        host.timer().scheduleWithFixedDelay(this::closeUnused, 1, 1, TimeUnit.MINUTES);
    }

    /** The folder with the Python code, next to the launcher. */
    private static Path ui() {
        String launcher = System.getenv("AGENTIC_LAUNCHER");
        Path ui = launcher == null ? null : Path.of(launcher).resolveSibling("../ui").normalize();
        return ui != null && Files.isDirectory(ui) ? ui : null;
    }

    private static boolean hasWebKit() {
        for (String lib : new String[]{"/usr/lib", "/usr/lib64"}) {
            if (Files.exists(Path.of(lib, "girepository-1.0/WebKit-6.0.typelib"))) {
                return true;
            }
            try (DirectoryStream<Path> dirs = Files.newDirectoryStream(Path.of(lib), "*-linux-gnu*")) {
                for (Path dir : dirs) {
                    if (Files.exists(dir.resolve("girepository-1.0/WebKit-6.0.typelib"))) {
                        return true;
                    }
                }
            } catch (IOException ignored) {
                // Not this layout.
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ feature

    @Override
    public void tools(ToolRegistry registry, Run run) {
        if (available && host.settings().data().browser) {
            registry.add(new BrowserTool(this, run));
        }
    }

    @Override
    public boolean harmless(String tool) {
        return tool.equals(BrowserTool.NAME);
    }

    @Override
    public void view(JsonObject settings) {
        settings.addProperty("browserAvailable", available);
        settings.addProperty("browserSocket", socket.toString());
    }

    @Override
    public void subAgentStarted(Run run, String agentId, String title) {
        titles.put(key(run.conversation, agentId), title);
    }

    @Override
    public void subAgentEnded(Run run, String agentId) {
        String id = key(run.conversation, agentId);
        titles.remove(id);
        BrowserPage page;
        synchronized (pages) {
            page = pages.get(id);
        }
        if (page != null) {
            page.ended = true;
            if (!page.watched) {
                close(id);
            }
            changed(0);
        }
    }

    @Override
    public void ended(Run run) {
        synchronized (pages) {
            pages.values().stream().filter(p -> p.conversation.id.equals(run.conversation.id))
                    .forEach(p -> p.usedAt = System.currentTimeMillis());
        }
    }

    @Override
    public void removed(String conversationId) {
        closeWhere(p -> p.conversation.id.equals(conversationId));
    }

    private void closeUnused() {
        long before = System.currentTimeMillis() - UNUSED_MS;
        closeWhere(p -> !p.watched && p.usedAt < before && host.agent().run(p.conversation.id) == null);
    }

    private void closeWhere(java.util.function.Predicate<BrowserPage> which) {
        java.util.List<String> ids;
        synchronized (pages) {
            ids = pages.values().stream().filter(which).map(p -> p.id).toList();
        }
        ids.forEach(this::close);
    }

    @Override
    public synchronized void close() {
        if (process != null) {
            try {
                out.close(); // Its sign to end.
            } catch (IOException ignored) {
                // Gone already.
            }
            process.destroy();
        }
    }

    // ------------------------------------------------------------------ browsers

    private static String key(Conversation c, String agentId) {
        return agentId == null ? c.id : c.id + "/" + agentId;
    }

    /** The browser of the agent that runs here, made on first use. */
    BrowserPage page(Run run, String agentId) {
        return page(run.conversation, agentId);
    }

    private BrowserPage page(Conversation c, String agentId) {
        String id = key(c, agentId);
        synchronized (pages) {
            return pages.computeIfAbsent(id, k -> new BrowserPage(this, id, c,
                    agentId == null ? null : titles.getOrDefault(id, "Sub-agent")));
        }
    }

    private BrowserPage page(String id) {
        synchronized (pages) {
            BrowserPage page = pages.get(id);
            if (page == null) {
                throw new IllegalArgumentException("This browser is closed");
            }
            return page;
        }
    }

    void close(String id) {
        boolean last;
        synchronized (pages) {
            if (pages.remove(id) == null) {
                return;
            }
            last = pages.isEmpty();
        }
        synchronized (this) {
            if (process != null) {
                try {
                    JsonObject m = new JsonObject();
                    m.addProperty("b", id);
                    m.addProperty("m", "closed");
                    send(m);
                    if (last) {
                        out.close();
                    }
                } catch (IOException ignored) {
                    // Gone already.
                }
            }
            if (last) {
                process = null;
            }
        }
        changed(0);
    }

    private JsonArray list() {
        JsonArray list = new JsonArray();
        synchronized (pages) {
            for (BrowserPage page : pages.values()) {
                if (!page.url().isEmpty()) {
                    list.add(page.view());
                }
            }
        }
        return list;
    }

    /** Tells windows, at most ten times a second: a loading page changes all the time. */
    void changed(long afterMs) {
        if (afterMs > 0) {
            host.timer().schedule(() -> changed(0), afterMs, TimeUnit.MILLISECONDS);
        } else if (telling.compareAndSet(false, true)) {
            host.timer().schedule(() -> {
                telling.set(false);
                JsonObject o = new JsonObject();
                o.add("list", list());
                host.broadcast("browsers", o);
            }, 100, TimeUnit.MILLISECONDS);
        }
    }

    /** Why a page may not have a file, or null: the same as for commands in the shell. */
    String refuses(Conversation c, Path file) {
        if (!host.settings().data().sandbox) {
            return null;
        }
        try {
            Path real = file.toRealPath();
            Path work = Path.of(c.workDir).toRealPath();
            if (real.startsWith(work) && !host.dirs().home.toRealPath().startsWith(work)) {
                return null;
            }
            Dirs dirs = host.dirs();
            for (Path own : new Path[]{dirs.config, dirs.data, dirs.cache, dirs.runtime}) {
                if (Files.exists(own) && real.startsWith(own.toRealPath())) {
                    return "the agent's own files are protected";
                }
            }
            return host.sandbox().refuses(real, false);
        } catch (IOException e) {
            return null; // The browser says that it is not there.
        }
    }

    // ------------------------------------------------------------------ the process

    /** Asks the page process for something and waits for the answer. */
    JsonElement ask(String page, String method, JsonObject m, long timeoutMs) throws Exception {
        int id = ids.incrementAndGet();
        CompletableFuture<JsonElement> answer = new CompletableFuture<>();
        waiting.put(id, answer);
        try {
            m.addProperty("id", id);
            m.addProperty("b", page);
            m.addProperty("m", method);
            synchronized (this) {
                start();
                send(m);
            }
            return answer.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new IllegalStateException("the page did not answer in time (busy or frozen?)");
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception x ? x : e;
        } finally {
            waiting.remove(id);
        }
    }

    private void send(JsonObject m) throws IOException {
        out.write(gson.toJson(m));
        out.write('\n');
        out.flush();
    }

    private void start() throws IOException {
        if (process != null && process.isAlive()) {
            return;
        }
        Path profile = host.dirs().data.resolve("browser");
        Dirs.makePrivate(host.dirs().data);
        Dirs.makePrivate(profile);
        ProcessBuilder builder = new ProcessBuilder("python3", "-c",
                "import sys; from agentic.browser_host import main; main(*sys.argv[1:])",
                socket.toString(), profile.toString(), downloads());
        builder.environment().put("PYTHONPATH", ui().toString());
        builder.redirectError(ProcessBuilder.Redirect.INHERIT);
        builder.directory(new File("/"));
        process = builder.start();
        out = new BufferedWriter(process.outputWriter(StandardCharsets.UTF_8));
        Process started = process;
        host.threads().execute(() -> read(started));
    }

    private void read(Process from) {
        try (BufferedReader in = from.inputReader(StandardCharsets.UTF_8)) {
            for (String line; (line = in.readLine()) != null; ) {
                handle(JsonParser.parseString(line).getAsJsonObject());
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("browser: " + e);
            from.destroy();
        }
        synchronized (this) {
            if (process != from && process != null) {
                return;
            }
            process = null;
        }
        // It crashed, or ended with the last page. Whatever pages there were are gone.
        waiting.values().forEach(w -> w.completeExceptionally(new IllegalStateException(
                "the browser ended unexpectedly; open the page again")));
        synchronized (pages) {
            for (Iterator<BrowserPage> it = pages.values().iterator(); it.hasNext(); ) {
                it.next();
                it.remove();
            }
        }
        changed(0);
    }

    private void handle(JsonObject o) throws IOException {
        if (o.has("id")) {
            CompletableFuture<JsonElement> answer = o.get("id").isJsonNull() ? null : waiting.get(o.get("id").getAsInt());
            if (answer != null) {
                if (o.has("error")) {
                    answer.completeExceptionally(new Refused(o.get("error").getAsString()));
                } else {
                    answer.complete(o.get("result"));
                }
            }
            return;
        }
        BrowserPage page;
        synchronized (pages) {
            page = pages.get(o.get("b").getAsString());
        }
        String event = o.get("event").getAsString();
        if (event.equals("file")) {
            String reason = page == null ? "closed" : refuses(page.conversation, Path.of(o.get("path").getAsString()));
            JsonObject m = new JsonObject();
            m.addProperty("m", "allowed");
            m.add("question", o.get("question"));
            m.addProperty("reason", reason);
            synchronized (this) {
                send(m);
            }
            return;
        }
        if (page == null) {
            return;
        }
        switch (event) {
            case "state" -> {
                o.remove("event");
                o.remove("b");
                page.setState(o);
                changed(0);
            }
            case "log" -> page.log(o.get("line").getAsString(), o.get("notable").getAsBoolean(), o.get("page").getAsBoolean());
            case "viewport" -> {
                page.setViewport(o.get("w").getAsInt(), o.get("h").getAsInt());
                changed(0);
            }
            case "uploaded" -> page.uploaded();
            case "watched" -> {
                page.watched = o.get("on").getAsBoolean();
                page.usedAt = System.currentTimeMillis();
                if (page.ended && !page.watched) {
                    close(page.id);
                }
            }
            default -> { }
        }
    }

    /** The user's downloads folder, whatever it is called in their language. */
    String downloads() {
        if (downloads == null) {
            Path found = host.dirs().home.resolve("Downloads");
            try {
                Process p = new ProcessBuilder("xdg-user-dir", "DOWNLOAD").redirectErrorStream(true).start();
                String text = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                Path said = text.startsWith("/") ? Path.of(text) : found;
                found = said.equals(host.dirs().home) ? found : said; // The home folder itself means none is set.
            } catch (IOException ignored) {
                // Not installed.
            }
            downloads = found;
        }
        return downloads.toString();
    }

    /** "example.com" → https, "localhost:8000" → http, "/tmp/x.html" → file, words → a search. */
    static String normalizeUrl(String raw) {
        String url = raw == null ? "" : raw.trim();
        if (url.isEmpty()) {
            return "about:blank";
        }
        if (url.matches("(?i)^[a-z][a-z0-9+.-]*:.*") && !url.matches("(?i)^(localhost|[a-z0-9.-]+\\.[a-z]+|[0-9.]+):\\d+.*")) {
            return url;
        }
        if (url.startsWith("/")) {
            return Path.of(url).toUri().toString();
        }
        if (url.matches("(?i)^(localhost|127\\.|10\\.|192\\.168\\.|0\\.0\\.0\\.0).*")) {
            return "http://" + url;
        }
        if (url.contains(" ") || !url.contains(".") && !url.contains(":")) {
            return "https://duckduckgo.com/?q=" + URLEncoder.encode(url, StandardCharsets.UTF_8);
        }
        return "https://" + url;
    }
}
