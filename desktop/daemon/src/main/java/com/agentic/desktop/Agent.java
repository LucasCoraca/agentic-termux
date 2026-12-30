package com.agentic.desktop;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.termux.agent.core.AgentEngine;
import com.termux.agent.core.claudecode.McpToolServer;
import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.context.TokenEstimator;
import com.termux.agent.core.llm.OpenAiClient;
import com.termux.agent.core.memory.MemoryStore;
import com.termux.agent.core.memory.MemoryTool;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.permission.PermissionDecision;
import com.termux.agent.core.session.Session;
import com.termux.agent.core.skill.Skill;
import com.termux.agent.core.skill.SkillLoader;
import com.termux.agent.core.skill.SkillManageTool;
import com.termux.agent.core.skill.SkillTool;
import com.termux.agent.core.tool.AgentTool;
import com.termux.agent.core.tool.CommandOutputListener;
import com.termux.agent.core.tool.ListTool;
import com.termux.agent.core.tool.PathGuard;
import com.termux.agent.core.tool.ReadTool;
import com.termux.agent.core.tool.ShellTool;
import com.termux.agent.core.tool.SubAgentsTool;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolRegistry;
import com.termux.agent.core.tool.WriteTool;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;

/** Runs the agent. Several conversations can be at work at once. */
final class Agent {

    static final double COMPACT_AT = 0.95;
    private static final Set<String> FILE_TOOLS = Set.of("read", "write", "list");
    /** Change nothing by themselves: what a sub-agent does is asked for when it does it. */
    private static final Set<String> HARMLESS = Set.of(AgentTool.NAME, SubAgentsTool.NAME, SkillTool.NAME, MemoryTool.NAME);

    private final Dirs dirs;
    private final Settings settings;
    private final Sandbox sandbox;
    private final Run.Events events;
    private final ExecutorService threads;
    final MemoryStore memory;
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.MINUTES)
            .build();
    private final Map<String, Run> runs = new ConcurrentHashMap<>();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    /** Per conversation: tools the user chose "Always allow" for. */
    private final Map<String, Set<String>> allowed = new ConcurrentHashMap<>();
    private List<Feature> features = List.of();
    private final ClaudeCode claude;

    Agent(Dirs dirs, Settings settings, Sandbox sandbox, Run.Events events, ExecutorService threads) {
        this.dirs = dirs;
        this.settings = settings;
        this.sandbox = sandbox;
        this.events = events;
        this.threads = threads;
        this.claude = new ClaudeCode(dirs, settings, sandbox);
        settings.claudeModels = claude::models;
        this.memory = new MemoryStore(dirs.agent().resolve("memory").toFile());
    }

    void setFeatures(List<Feature> features) {
        this.features = features;
    }

    // ------------------------------------------------------------------ runs

    Run run(String conversationId) {
        return runs.get(conversationId);
    }

    Set<String> running() {
        return new HashSet<>(runs.keySet());
    }

    /** Starts a run, or gives the text to the one going on. */
    void send(Conversation c, String text, List<String> attachments) {
        while (true) {
            synchronized (c) {
                Run current = runs.get(c.id);
                if (current != null) {
                    current.steer(History.withAttachments(text, attachments));
                    return;
                }
            }
            Run run = new Run(c, text, attachments, http, events);
            if (runs.putIfAbsent(c.id, run) == null) {
                start(run, () -> converse(run, text, attachments));
                return;
            }
        }
    }

    java.util.Collection<Run> runs() {
        return runs.values();
    }

    void startRoutine(Conversation c, com.termux.agent.core.routine.Routine routine) {
        Run run = new Run(c, routine.prompt, null, http, events);
        run.routine = routine;
        if (runs.putIfAbsent(c.id, run) == null) {
            start(run, () -> converse(run, Routines.withNote(routine.prompt), List.of()));
        }
    }

    void compact(Conversation c) {
        Run run = new Run(c, "", null, http, events);
        run.compactOnly = true;
        if (runs.putIfAbsent(c.id, run) == null) {
            start(run, () -> converse(run, null, null));
        }
    }

    private void start(Run run, Work work) {
        synchronized (run.conversation) {
            run.setStatus("Working");
            events.changed(run.conversation);
        }
        threads.execute(() -> {
            try {
                work.run();
            } catch (Exception | StackOverflowError e) {
                if (!run.isStopped()) {
                    run.addError(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                }
            } finally {
                synchronized (run.conversation) {
                    runs.remove(run.conversation.id, run);
                    run.finish();
                }
                String unread = run.unread();
                boolean goOn = !unread.isEmpty() && !run.failed && !run.isStopped();
                JsonObject data = new JsonObject();
                data.addProperty("error", run.failed);
                data.addProperty("stopped", run.isStopped() || goOn);
                data.addProperty("unread", goOn ? "" : unread);
                features.forEach(f -> f.ended(run));
                data.addProperty("quiet", run.quiet);
                events.send("finished", run.conversation, data);
                if (goOn) {
                    send(run.conversation, unread, List.of());
                }
            }
        });
    }

    private interface Work {
        void run() throws Exception;
    }

    private void converse(Run run, String text, List<String> attachments) throws Exception {
        if (ClaudeCode.is(settings.active().baseUrl)) {
            converseWithClaude(run, text, attachments);
            return;
        }
        synchronized (run.conversation) {
            run.conversation.claudeSession = null; // It will not have heard this.
        }
        // Before the message is shown: the history it starts from does not have it yet.
        Session session = session(run.conversation);
        if (text != null) {
            run.showPrompt();
        }
        AgentEngine engine;
        try {
            engine = prepare(run, session);
        } catch (Exception e) {
            forget(run.conversation.id); // Read again with the message the model never got.
            throw e;
        }
        run.started(engine);
        if (run.isStopped()) {
            forget(run.conversation.id);
            return;
        }
        if (text == null) {
            engine.compactNow(run);
            return;
        }
        String prompt = text;
        String expanded = SkillLoader.expandCommand(text, skills());
        if (expanded != null) {
            prompt = expanded;
        }
        engine.run(History.withAttachments(prompt, attachments), History.dataUrls(attachments), run);
    }

    private void converseWithClaude(Run run, String text, List<String> attachments) throws Exception {
        if (text == null) {
            throw new IOException("Claude Code looks after its own context: there is nothing to compact here.");
        }
        Conversation c = run.conversation;
        run.showPrompt();
        forget(c.id); // Another model gets what is said now from the saved conversation.
        Settings.Provider p = settings.active();
        Workplace w = workplace(run, false);
        com.termux.agent.core.tool.SecretStore secrets = secrets(run);
        run.seen = FilePreviews.seen(dirs, c.id);
        ClaudeCode.Host host = new ClaudeCode.Host() {
            @Override
            public List<com.termux.agent.core.tool.ToolSpec> tools() {
                return w.tools.specs();
            }

            @Override
            public PermissionDecision approve(String name, JsonObject input) {
                return checkClaude(run, new ToolCall("", name, input.toString()), input);
            }

            @Override
            public McpToolServer.Result call(String name, JsonObject args) {
                Tool tool = w.tools.get(name);
                if (tool == null) {
                    return new McpToolServer.Result("Error: unknown tool: " + name);
                }
                String id = run.going(name);
                ToolCall call = new ToolCall(id, name, args.toString());
                PermissionDecision decision = check(run, call, args, w.protect, w.readable);
                if (!decision.allowed()) {
                    return new McpToolServer.Result("Permission denied: " + decision.reason());
                }
                List<String> images = java.util.Collections.synchronizedList(new ArrayList<>());
                ToolContext context = new ToolContext(c.workDir, w.readable.stream().map(Path::toString).toList(), w.shell,
                        new CommandOutputListener() {
                            @Override
                            public void onOutput(String delta) {
                                run.onCommandOutput(id, name, delta);
                            }

                            @Override
                            public void onError(String delta) {
                                run.onCommandOutput(id, name, delta);
                            }
                        }, run::isStopped)
                        .withImages(true, url -> {
                            images.add(url);
                            run.onToolImage(id, name, url);
                        })
                        .withImageLoader(FilePreviews::dataUrl)
                        .withSecrets(secrets)
                        .withCallId(id);
                McpToolServer.Result result = new McpToolServer.Result(AgentEngine.runStandalone(tool, call, args, context, secrets));
                result.images.addAll(images);
                return result;
            }
        };
        Settings.Data data = settings.data();
        String system = Prompt.build("You are the agent of a desktop app on the user's Linux computer. Besides your own tools you have the "
                + "app's, named mcp__phone__<tool> (memory, conversations, calendar, notifications, alarm, routines, secrets, "
                + "skill, browser, desktop, shell and more). Where the notes below name a tool, such as memory, that is "
                + "mcp__phone__memory. Use your own tools for files and commands. Passwords and keys the user saved are used as "
                + "{{secret:NAME}}, which only the app's tools fill in: for a command that needs one, use mcp__phone__shell "
                + "instead of your own Bash.\n" + data.systemPrompt, c.workDir, w.protect,
                data.memory ? memory.promptSection(run.routine == null) : "", w.skills, name -> w.tools.get(name) != null) + w.sections;
        String expanded = SkillLoader.expandCommand(text, w.skills);
        claude.run(run, History.withAttachments(expanded == null ? text : expanded, attachments), p.model, system, w.readable,
                w.shell.environment, host);
    }

    /** Looking things up, which a routine may do unwatched. */
    private static final Set<String> CLAUDE_READ_TOOLS = Set.of("Read", "Glob", "Grep", "LS", "WebFetch", "WebSearch", "TodoWrite",
            "ToolSearch", "Skill");

    /** Whether Claude Code may use a tool of its own. */
    private PermissionDecision checkClaude(Run run, ToolCall call, JsonObject args) {
        if (!Secrets.used(call).isEmpty()) {
            return PermissionDecision.deny("only mcp__phone__shell and the app's other tools fill in {{secret:NAME}}. Use those");
        }
        if (run.routine != null && CLAUDE_READ_TOOLS.contains(call.name())) {
            return PermissionDecision.allow();
        }
        return check(run, call, args, false, List.of());
    }

    private com.termux.agent.core.tool.SecretStore secrets(Run run) {
        return features.stream().map(f -> f.secrets(run)).filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    /** What a run has to work with, whoever does the thinking. */
    private static final class Workplace {
        final ToolRegistry tools = new ToolRegistry();
        final List<Path> readable = new ArrayList<>();
        final StringBuilder sections = new StringBuilder();
        List<Skill> skills;
        ShellRunner shell;
        boolean protect;
    }

    private AgentEngine prepare(Run run, Session session) throws Exception {
        Conversation c = run.conversation;
        checkFolder(c);
        Settings.Provider p = settings.active();
        String baseUrl;
        String model;
        synchronized (settings) {
            baseUrl = p.baseUrl;
            model = p.model;
        }
        if (model.isEmpty()) {
            List<String> models = settings.fetchModels(p.id);
            model = p.model;
            if (model.isEmpty()) {
                throw new IOException(models.isEmpty() ? "No model server answers at " + baseUrl
                        + ". Start one there, or add a provider in Settings."
                        : "Choose a model first: click the name under the title.");
            }
        }
        String key = settings.key(p);
        Settings.ModelInfo info = settings.detectSoon(p, model);
        Settings.Data data = settings.data();
        Workplace w = workplace(run, true);
        AgentConfig config = AgentConfig.builder()
                .baseUrl(baseUrl)
                .apiKey(key)
                .model(model)
                .systemPrompt(Prompt.build(data.systemPrompt, c.workDir, w.protect,
                        data.memory ? memory.promptSection(run.routine == null) : "", w.skills, name -> w.tools.get(name) != null) + w.sections)
                .workingDir(c.workDir)
                .extraDirs(w.readable.stream().map(Path::toString).toList())
                .extraBody(settings.reasoningBody(p, model))
                .contextWindow(data.contextWindow > 0 ? data.contextWindow : info.contextWindow)
                .vision(settings.canSee(info))
                .compactThreshold(data.autoCompact ? COMPACT_AT : 2.0)
                .build();
        AgentEngine engine = new AgentEngine(config, new OpenAiClient(run.http, config), w.tools, w.shell,
                (call, args) -> check(run, call, args, w.protect, w.readable), session);
        engine.setSecrets(secrets(run));
        FilePreviews.connect(engine);
        run.seen = FilePreviews.seen(dirs, c.id);
        engine.setSubAgentHooks(new AgentEngine.SubAgentHooks() {
            @Override
            public void onSubAgentStart(String id, String title) {
                features.forEach(f -> f.subAgentStarted(run, id, title));
            }

            @Override
            public void onSubAgentEnd(String id) {
                features.forEach(f -> f.subAgentEnded(run, id));
            }

            @Override
            public void onSubAgentState(String id, String title, String callId, String state) {
                run.subAgentState(callId, id, state);
            }
        });
        return engine;
    }

    private static void checkFolder(Conversation c) throws IOException {
        if (!Files.isDirectory(Path.of(c.workDir))) {
            throw new IOException("The folder " + c.workDir + " no longer exists. Choose another one for this conversation.");
        }
    }

    /** @param all false without the tools Claude Code has itself */
    private Workplace workplace(Run run, boolean all) throws IOException {
        Conversation c = run.conversation;
        checkFolder(c);
        Workplace w = new Workplace();
        Settings.Data data = settings.data();
        w.protect = data.sandbox;
        w.skills = skills();

        w.readable.add(dirs.attachments());
        for (File root : skillRoots()) {
            w.readable.add(root.toPath());
        }
        synchronized (c) {
            for (Conversation.Item item : c.items) {
                for (String path : item.attachments == null ? List.<String>of() : item.attachments) {
                    w.readable.add(Path.of(path));
                }
            }
        }
        for (String path : run.attachments()) {
            w.readable.add(Path.of(path));
        }
        features.forEach(f -> w.readable.addAll(f.readable()));

        ToolRegistry tools = w.tools;
        tools.add(new ShellTool());
        if (all) {
            tools.add(new ReadTool());
            tools.add(new WriteTool());
            tools.add(new ListTool());
            tools.add(new AgentTool());
            tools.add(new SubAgentsTool());
        }
        boolean routine = run.routine != null; // Changes nothing that outlasts it.
        if (!routine) {
            tools.add(new SkillManageTool(dirs.agent().resolve("skills").toFile()));
        }
        if (!w.skills.isEmpty()) {
            tools.add(new SkillTool(w.skills));
        }
        if (data.memory && !routine) {
            tools.add(new MemoryTool(memory));
        }
        for (Feature feature : features) {
            feature.tools(tools, run);
            String section = feature.prompt(run);
            if (!section.isEmpty()) {
                w.sections.append("\n\n").append(section);
            }
        }
        w.shell = new ShellRunner(w.protect ? sandbox : null, dirs.cache.resolve("tmp").resolve(c.id), w.readable);
        features.forEach(f -> w.shell.environment.putAll(f.shellEnv()));
        return w;
    }

    private Session session(Conversation c) {
        return sessions.computeIfAbsent(c.id, id -> {
            Session session = new Session(id);
            synchronized (c) {
                History.restore(c.items, session);
            }
            return session;
        });
    }

    /** Forgets what the model has seen; it is rebuilt from the saved conversation when needed. */
    void forget(String conversationId) {
        sessions.remove(conversationId);
    }

    void removed(String conversationId) {
        sessions.remove(conversationId);
        allowed.remove(conversationId);
    }

    /** Rough size of the conversation for the model, before its server counted it. */
    long estimate(Conversation c) {
        Session session = sessions.get(c.id);
        if (session == null) {
            session = new Session(c.id);
            History.restore(c.items, session);
        }
        return session.size() == 0 && session.summary().isEmpty() ? 0 : TokenEstimator.session(session, 0);
    }

    // ------------------------------------------------------------------ permission

    private PermissionDecision check(Run run, ToolCall call, JsonObject args, boolean protect, List<Path> readable) {
        Conversation c = run.conversation;
        if (protect && FILE_TOOLS.contains(call.name()) && args.has("path") && args.get("path").isJsonPrimitive()) {
            String refused = refuses(c, args.get("path").getAsString(), "write".equals(call.name()), readable);
            if (refused != null) {
                return PermissionDecision.deny(refused);
            }
        }
        for (Feature feature : features) {
            PermissionDecision decision = feature.decide(run, call, args);
            if (decision != null) {
                return decision;
            }
        }
        return run.ask(call, args, () -> {
            synchronized (c) {
                return Conversation.FREE.equals(c.mode) || HARMLESS.contains(call.name()) || harmless(call.name())
                        || allowed.getOrDefault(c.id, Set.of()).contains(call.name());
            }
        });
    }

    boolean harmless(String tool) {
        return features.stream().anyMatch(f -> f.harmless(tool));
    }

    private String refuses(Conversation c, String path, boolean write, List<Path> readable) {
        try {
            List<String> extra = readable.stream().map(Path::toString).toList();
            Path real = PathGuard.resolve(c.workDir, extra, path);
            for (Path shown : readable) {
                if (!write && Files.exists(shown) && real.startsWith(shown.toRealPath())) {
                    return null;
                }
            }
            if (real.startsWith(Path.of(c.workDir).toRealPath()) && sandbox.refuses(Path.of(c.workDir).toRealPath(), true) != null) {
                return null; // The user chose to work in a hidden folder.
            }
            return sandbox.refuses(real, write);
        } catch (IOException | RuntimeException e) {
            return null; // The tool itself says what is wrong with the path.
        }
    }

    void answer(Conversation c, int request, String decision, JsonElement value) {
        Run run = runs.get(c.id);
        if (run == null) {
            return;
        }
        synchronized (c) {
            String tool = run.answer(request, !"deny".equals(decision), value);
            if (tool != null && "always".equals(decision)) {
                allowed.computeIfAbsent(c.id, id -> ConcurrentHashMap.newKeySet()).add(tool);
            }
        }
    }

    // ------------------------------------------------------------------ skills

    private List<File> skillRoots() {
        List<File> roots = new ArrayList<>(List.of(dirs.home.resolve(".claude/skills").toFile(), dirs.agent().resolve("skills").toFile()));
        features.forEach(f -> roots.addAll(f.skillRoots()));
        return roots;
    }

    List<Skill> skills() {
        return SkillLoader.load(skillRoots());
    }

    void close() {
        runs.values().forEach(Run::stop);
        claude.close();
    }
}
