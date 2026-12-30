package com.agentic.desktop;

import com.agentic.desktop.Conversation.Item;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.memory.MemoryStore;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The background process: runs the agent and keeps the conversations, so closing the window does
 * not stop the work. Windows talk to it over a Unix socket, one JSON object per line: requests
 * {@code {id, method, params}} are answered with {@code {id, result}} or {@code {id, error}}, and
 * {@code {event, conversation, ...}} says what changed. Ends by itself when it is not needed.
 */
public final class Main implements Run.Events, Feature.Host {

    private final Dirs dirs;
    private final Settings settings;
    private final Store store;
    private final Sandbox sandbox;
    private final Agent agent;
    private final Notifier notifier;
    private final Gson gson = new Gson();
    private final Map<String, Feature.Method> methods = new ConcurrentHashMap<>();
    private final List<Feature> features;
    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private final ExecutorService threads = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "agent");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "timer");
        t.setDaemon(true);
        return t;
    });

    private Main(Dirs dirs) throws IOException {
        this.dirs = dirs;
        this.settings = new Settings(dirs.config, dirs.cache);
        this.store = new Store(dirs.data);
        this.sandbox = new Sandbox(dirs);
        Files.createDirectories(dirs.attachments());
        Dirs.makePrivate(dirs.cache);
        this.notifier = new Notifier(System.getenv("AGENTIC_LAUNCHER"), System.getenv("AGENTIC_ICON"));
        this.agent = new Agent(dirs, settings, sandbox, this, threads);
        this.features = List.of(new OpenUi(this), new Browser(this), new Background(this), new FilePreviews(this), new Secrets(this),
                new Routines(this), new Extensions(this), new Desktop(this));
        agent.setFeatures(features);
    }

    // ------------------------------------------------------------------ for features

    @Override
    public Dirs dirs() {
        return dirs;
    }

    @Override
    public Settings settings() {
        return settings;
    }

    @Override
    public Store store() {
        return store;
    }

    @Override
    public Sandbox sandbox() {
        return sandbox;
    }

    @Override
    public Agent agent() {
        return agent;
    }

    @Override
    public Notifier notifier() {
        return notifier;
    }

    @Override
    public ExecutorService threads() {
        return threads;
    }

    @Override
    public ScheduledExecutorService timer() {
        return timer;
    }

    @Override
    public void method(String name, Feature.Method method) {
        methods.put(name, method);
    }

    @Override
    public void broadcast(String event, JsonObject data) {
        data.addProperty("event", event);
        broadcast(data);
    }

    public static void main(String[] args) throws Exception {
        Dirs dirs = Dirs.fromEnvironment();
        Dirs.makePrivate(dirs.runtime);
        // One at a time: two windows opened together may both have tried to start it.
        FileChannel lockFile = FileChannel.open(dirs.runtime.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = lockFile.tryLock();
        if (lock == null) {
            return;
        }
        Files.createDirectories(dirs.agent().resolve("skills")); // The file tools fail when it is missing.
        Path socket = dirs.runtime.resolve("socket");
        Files.deleteIfExists(socket);
        Main main = new Main(dirs);
        try (ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            server.bind(UnixDomainSocketAddress.of(socket));
            main.serve(server, Long.getLong("agentic.idleSeconds", 30));
        }
    }

    private void serve(ServerSocketChannel server, long idleSeconds) throws IOException {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            agent.close();
            features.forEach(Feature::close);
            store.flush();
        }));
        timer.scheduleWithFixedDelay(store::flush, 2, 2, TimeUnit.SECONDS);
        long[] idleSince = {System.nanoTime()};
        timer.scheduleWithFixedDelay(() -> {
            if (!clients.isEmpty() || !agent.running().isEmpty() || features.stream().anyMatch(Feature::busy)) {
                idleSince[0] = System.nanoTime();
            } else if (System.nanoTime() - idleSince[0] > TimeUnit.SECONDS.toNanos(idleSeconds)) {
                System.exit(0);
            }
        }, 1, 1, TimeUnit.SECONDS);
        while (true) {
            Client client = new Client(server.accept());
            clients.add(client);
            client.start();
        }
    }

    // ------------------------------------------------------------------ events

    private void broadcast(JsonObject message) {
        String line = gson.toJson(message);
        for (Client client : clients) {
            client.out.add(line);
        }
    }

    @Override
    public void send(String event, Conversation c, JsonObject data) {
        data.addProperty("event", event);
        data.addProperty("conversation", c.id);
        broadcast(data);
        if (event.equals("finished")) {
            sendHeader(c);
            String last = "";
            synchronized (c) {
                if (!c.items.isEmpty() && c.items.get(c.items.size() - 1).content != null) {
                    last = c.items.get(c.items.size() - 1).content;
                }
            }
            if (!data.get("stopped").getAsBoolean() && !data.get("quiet").getAsBoolean() && !isWatched(c)) {
                boolean error = data.get("error").getAsBoolean();
                notifier.show(c.id, error ? "Agent stopped with an error" : c.title, last.isEmpty() ? "Done" : last);
            }
        }
    }

    @Override
    public void changed(Conversation c) {
        store.changed(c);
        sendHeader(c);
    }

    private void sendHeader(Conversation c) {
        JsonObject o = new JsonObject();
        o.addProperty("event", "conversation");
        synchronized (c) {
            o.add("header", header(c.header()));
        }
        broadcast(o);
    }

    private JsonObject header(JsonObject header) {
        JsonObject o = header.deepCopy();
        Run run = agent.run(o.get("id").getAsString());
        o.addProperty("running", run != null);
        o.addProperty("waiting", run != null && run.isWaiting());
        return o;
    }

    @Override
    public void waiting(Conversation c, String question) {
        sendHeader(c);
        if (!isWatched(c)) {
            notifier.show(c.id, "Agent needs permission", question + ": " + c.title);
        }
    }

    @Override
    public boolean isWatched(Conversation c) {
        return clients.stream().anyMatch(client -> c.id.equals(client.watching));
    }

    // ------------------------------------------------------------------ requests

    private final class Client {
        private final SocketChannel channel;
        final BlockingQueue<String> out = new LinkedBlockingQueue<>();
        /** The conversation in the window that has the focus. */
        volatile String watching;

        Client(SocketChannel channel) {
            this.channel = channel;
        }

        void start() {
            threads.execute(this::read);
            threads.execute(this::write);
        }

        private void read() {
            try (BufferedReader in = new BufferedReader(new InputStreamReader(Channels.newInputStream(channel), StandardCharsets.UTF_8))) {
                for (String line; (line = in.readLine()) != null; ) {
                    JsonObject request = JsonParser.parseString(line).getAsJsonObject();
                    String method = request.get("method").getAsString();
                    if (isSlow(method) || methods.containsKey(method)) {
                        threads.execute(() -> handle(request));
                    } else {
                        handle(request);
                    }
                }
            } catch (IOException | RuntimeException e) {
                // The window is gone.
            } finally {
                clients.remove(this);
                out.add("");
            }
        }

        private void write() {
            // Straight to the channel: the JDK's stream wrappers hold one lock for both directions.
            try (channel) {
                for (String line; !(line = out.take()).isEmpty(); ) {
                    ByteBuffer bytes = StandardCharsets.UTF_8.encode(line + "\n");
                    while (bytes.hasRemaining()) {
                        channel.write(bytes);
                    }
                }
            } catch (IOException | InterruptedException e) {
                clients.remove(this);
            }
        }

        private void handle(JsonObject request) {
            JsonElement id = request.get("id");
            try {
                JsonObject params = request.has("params") ? request.getAsJsonObject("params") : new JsonObject();
                call(request.get("method").getAsString(), params, result -> reply(id, "result", result));
            } catch (Exception e) {
                reply(id, "error", gson.toJsonTree(e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        }

        private void reply(JsonElement id, String key, JsonElement value) {
            JsonObject o = new JsonObject();
            o.add("id", id);
            o.add(key, value);
            out.add(gson.toJson(o));
        }

        /** Answers through {@code reply}, inside the lock that keeps the answer in step with events. */
        private void call(String method, JsonObject p, java.util.function.Consumer<JsonElement> reply) throws Exception {
            JsonElement result = JsonNull.INSTANCE;
            switch (method) {
                case "hello" -> {
                    JsonObject o = new JsonObject();
                    // A window that finds another build installed than this one starts that instead.
                    o.addProperty("build", System.getProperty("agentic.build", ""));
                    o.add("settings", settingsView());
                    o.add("conversations", headers(store.list()));
                    result = o;
                }
                case "search" -> result = headers(store.search(string(p, "query")));
                case "watch" -> {
                    watching = string(p, "conversation");
                    notifier.dismiss(watching);
                }
                case "conversation.create" -> {
                    Path dir = Path.of(string(p, "workDir"));
                    Files.createDirectories(dir);
                    Conversation c = store.create(dir.toString(), string(p, "mode"));
                    synchronized (settings) {
                        settings.data().lastWorkDir = c.workDir;
                        settings.save();
                    }
                    result = header(c.header());
                }
                case "conversation.open" -> {
                    Conversation c = store.get(string(p, "conversation"));
                    synchronized (c) {
                        reply.accept(open(c));
                    }
                    trim(c.id);
                    return;
                }
                case "conversation.update" -> {
                    Conversation c = store.get(string(p, "conversation"));
                    synchronized (c) {
                        if (p.has("mode")) {
                            c.mode = string(p, "mode");
                            Run run = agent.run(c.id);
                            if (run != null && Conversation.FREE.equals(c.mode)) {
                                run.answer(null, true);
                            }
                        }
                        if (p.has("title") && !string(p, "title").isBlank()) {
                            c.title = string(p, "title").trim();
                        }
                        if (p.has("workDir")) {
                            idle(c);
                            c.workDir = string(p, "workDir");
                        }
                        changed(c);
                    }
                }
                case "conversation.delete" -> deleteConversation(string(p, "conversation"));
                case "conversation.clear" -> {
                    Conversation c = store.get(string(p, "conversation"));
                    synchronized (c) {
                        idle(c);
                        c.items.clear();
                        c.title = "";
                        agent.forget(c.id);
                        c.claudeSession = null;
                        changed(c);
                        JsonObject data = new JsonObject();
                        data.addProperty("from", 0);
                        Main.this.send("item.truncate", c, data);
                    }
                }
                case "conversation.rollback" -> {
                    Conversation c = store.get(string(p, "conversation"));
                    synchronized (c) {
                        idle(c);
                        int index = p.get("index").getAsInt();
                        Item item = c.items.get(index);
                        c.items.subList(index, c.items.size()).clear();
                        agent.forget(c.id);
                        c.claudeSession = null;
                        changed(c);
                        JsonObject data = new JsonObject();
                        data.addProperty("from", index);
                        Main.this.send("item.truncate", c, data);
                        result = gson.toJsonTree(item);
                    }
                }
                case "run.send" -> {
                    Conversation c = store.get(string(p, "conversation"));
                    List<String> attachments = new ArrayList<>();
                    if (p.has("attachments")) {
                        p.getAsJsonArray("attachments").forEach(e -> attachments.add(e.getAsString()));
                    }
                    String text = string(p, "text");
                    synchronized (c) {
                        c.titleFrom(text.isBlank() && !attachments.isEmpty()
                                ? Path.of(attachments.get(0)).getFileName().toString() : text);
                        c.updatedAt = System.currentTimeMillis();
                    }
                    agent.send(c, text, attachments);
                }
                case "run.stop" -> {
                    Run run = agent.run(string(p, "conversation"));
                    if (run != null) {
                        run.stop();
                    }
                }
                case "run.compact" -> agent.compact(store.get(string(p, "conversation")));
                case "run.answer" -> agent.answer(store.get(string(p, "conversation")),
                        p.get("request").getAsInt(), string(p, "decision"), p.get("value"));
                case "subagent.send", "subagent.stop" -> {
                    Run run = agent.run(string(p, "conversation"));
                    String id = string(p, "agent");
                    boolean done = run != null && (method.equals("subagent.stop") ? run.stopSubAgent(id)
                            : run.steerSubAgent(id, string(p, "text")));
                    if (!done) {
                        throw new IllegalStateException("This sub-agent is no longer running");
                    }
                }
                case "settings.set" -> {
                    synchronized (settings) {
                        change(settings.data(), p);
                        settings.save();
                    }
                    settingsChanged();
                }
                case "provider.save" -> {
                    Settings.Provider saved = settings.saveProvider(p);
                    settingsChanged();
                    result = gson.toJsonTree(saved.id);
                }
                case "provider.delete" -> {
                    settings.deleteProvider(string(p, "provider"));
                    settingsChanged();
                }
                case "provider.use" -> {
                    synchronized (settings) {
                        Settings.Provider provider = settings.provider(string(p, "provider"));
                        settings.data().active = provider.id;
                        if (p.has("model")) {
                            provider.model = string(p, "model").trim();
                        }
                        if (p.has("effort")) {
                            provider.effort = string(p, "effort");
                        }
                        settings.save();
                    }
                    settingsChanged();
                }
                case "provider.models" -> {
                    result = gson.toJsonTree(settings.fetchModels(string(p, "provider")));
                    settingsChanged();
                }
                case "model.detect" -> {
                    Settings.Provider active = settings.active();
                    if (!active.model.isEmpty()) {
                        settings.detect(active, active.model, p.has("again"));
                        settingsChanged();
                    }
                }
                case "memory.get" -> {
                    JsonObject o = new JsonObject();
                    for (String target : List.of(MemoryStore.USER, MemoryStore.NOTES)) {
                        JsonObject list = new JsonObject();
                        list.add("entries", gson.toJsonTree(agent.memory.entries(target)));
                        list.addProperty("used", agent.memory.used(target));
                        list.addProperty("limit", MemoryStore.limit(target));
                        o.add(target, list);
                    }
                    result = o;
                }
                case "memory.set" -> {
                    List<String> entries = new ArrayList<>();
                    p.getAsJsonArray("entries").forEach(e -> entries.add(e.getAsString()));
                    agent.memory.setEntries(string(p, "target"), entries);
                }
                default -> {
                    Feature.Method feature = methods.get(method);
                    if (feature == null) {
                        throw new IllegalArgumentException("unknown method: " + method);
                    }
                    result = feature.call(p);
                }
            }
            reply.accept(result);
        }
    }

    /** Asks a server or reads every file: not on the thread that reads the next request. */
    private static boolean isSlow(String method) {
        return Set.of("search", "provider.models", "model.detect", "settings.set").contains(method);
    }

    private JsonObject open(Conversation c) {
        JsonObject o = header(c.header());
        o.add("items", gson.toJsonTree(c.items));
        o.addProperty("used", agent.estimate(c));
        Run run = agent.run(c.id);
        o.add("run", run == null ? JsonNull.INSTANCE : run.state());
        return o;
    }

    @Override
    public void deleteConversation(String id) throws IOException {
        Conversation c = store.get(id);
        synchronized (c) {
            idle(c);
            store.delete(c.id);
        }
        agent.removed(c.id);
        features.forEach(f -> f.removed(c.id));
        notifier.dismiss(c.id);
        deleteTree(dirs.cache.resolve("tmp").resolve(c.id));
        JsonObject o = new JsonObject();
        o.addProperty("event", "conversation.deleted");
        o.addProperty("conversation", c.id);
        broadcast(o);
    }

    private void idle(Conversation c) {
        if (agent.run(c.id) != null) {
            throw new IllegalStateException("Stop the agent first");
        }
    }

    /** Drops conversations no window shows from memory. */
    private void trim(String opened) {
        Set<String> keep = new HashSet<>(agent.running());
        keep.add(opened);
        clients.stream().map(c -> c.watching).filter(Objects::nonNull).forEach(keep::add);
        store.trim(keep);
    }

    @Override
    public void settingsChanged() {
        JsonObject o = new JsonObject();
        o.addProperty("event", "settings");
        o.add("settings", settingsView());
        broadcast(o);
    }

    private JsonObject settingsView() {
        JsonObject o = settings.view();
        o.addProperty("sandboxProblem", sandbox.problem());
        o.addProperty("home", dirs.home.toString());
        o.addProperty("attachments", dirs.attachments().toString());
        o.addProperty("mcpFile", dirs.agent().resolve("mcp.json").toString());
        o.addProperty("skillsDir", dirs.agent().resolve("skills").toString());
        features.forEach(f -> f.view(o));
        return o;
    }

    private static void change(Settings.Data data, JsonObject p) {
        for (String key : p.keySet()) {
            JsonElement value = p.get(key);
            switch (key) {
                case "sandbox" -> data.sandbox = value.getAsBoolean();
                case "autoCompact" -> data.autoCompact = value.getAsBoolean();
                case "defaultFree" -> data.defaultFree = value.getAsBoolean();
                case "memory" -> data.memory = value.getAsBoolean();
                case "openUi" -> data.openUi = value.getAsBoolean();
                case "browser" -> data.browser = value.getAsBoolean();
                case "vision" -> data.vision = value.getAsString();
                case "contextWindow" -> data.contextWindow = Math.max(0, value.getAsInt());
                case "systemPrompt" -> data.systemPrompt = value.getAsString().trim().equals(Prompt.DEFAULT) ? "" : value.getAsString();
                default -> throw new IllegalArgumentException("unknown setting: " + key);
            }
        }
    }

    private JsonArray headers(List<JsonObject> list) {
        JsonArray array = new JsonArray();
        list.forEach(h -> array.add(header(h)));
        return array;
    }

    private static String string(JsonObject p, String key) {
        return p.has(key) && !p.get(key).isJsonNull() ? p.get(key).getAsString() : null;
    }

    /** Never follows links: only what is inside the folder goes. */
    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (var paths = Files.walk(dir)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
