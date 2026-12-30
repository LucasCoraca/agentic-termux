package com.agentic.desktop;

import com.agentic.desktop.Conversation.Item;
import com.google.gson.JsonObject;
import com.termux.agent.core.AgentListener;
import com.termux.agent.core.claudecode.ClaudeCodeEngine;
import com.termux.agent.core.claudecode.McpToolServer;
import com.termux.agent.core.permission.PermissionDecision;
import com.termux.agent.core.tool.CommandOutputListener;
import com.termux.agent.core.tool.CommandResult;
import com.termux.agent.core.tool.ToolSpec;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs turns with the user's own Claude Code instead of a model server. The app installs it as
 * published and opens its own sign-in; it never reads that sign-in.
 *
 * Claude Code has tools of its own for files and commands, which this app cannot check one by one.
 * So with "Protect my files" on, all of it runs in the sandbox. Its settings are in a folder of
 * this app, not in ~/.claude: commands can write there, and what the user starts in a terminal
 * must not run something an agent left behind.
 */
final class ClaudeCode {

    static final String NAME = "Claude Code";
    static final String URL = "claude-code://linux";
    /** Offered until it is installed and can say what it has; "default" leaves the choice to it. */
    private static final List<String> MODELS = List.of("default", "opus", "sonnet", "haiku");
    /** Earlier messages told to a session that was not there for them. */
    private static final int MAX_EARLIER = 20_000;
    private static final String PREFIX = "mcp__" + ClaudeCodeEngine.MCP_SERVER + "__";
    /** The official installer, which checks what it downloads. */
    private static final String INSTALL = """
            set -e
            file=$(mktemp)
            trap 'rm -f "$file"' EXIT
            if command -v curl >/dev/null; then curl -fsSL -o "$file" https://claude.ai/install.sh
            else wget -q -O "$file" https://claude.ai/install.sh; fi
            bash "$file"
            """;
    /** Terminals, and what goes between their name and a command. */
    private static final List<List<String>> TERMINALS = List.of(List.of("xdg-terminal-exec"), List.of("ptyxis", "--"),
            List.of("gnome-terminal", "--"), List.of("kgx", "--"), List.of("konsole", "-e"), List.of("xfce4-terminal", "-x"),
            List.of("kitty"), List.of("alacritty", "-e"), List.of("foot"), List.of("x-terminal-emulator", "-e"), List.of("xterm", "-e"));

    /** The app's side of a run: its tools, and who may use what. */
    interface Host {
        List<ToolSpec> tools();

        McpToolServer.Result call(String name, JsonObject args);

        /** Claude Code wants to use a tool of its own. */
        PermissionDecision approve(String name, JsonObject input);
    }

    private final Dirs dirs;
    private final Settings settings;
    private final Sandbox sandbox;
    private final Map<String, Host> hosts = new ConcurrentHashMap<>();
    private final McpToolServer server = new McpToolServer(new McpToolServer.Handler() {
        @Override
        public List<ToolSpec> tools(String token) {
            Host host = hosts.get(token);
            if (host == null) {
                return null;
            }
            List<ToolSpec> specs = new ArrayList<>(host.tools());
            JsonObject type = new JsonObject();
            type.addProperty("type", "string");
            JsonObject input = new JsonObject();
            input.addProperty("type", "object");
            JsonObject properties = new JsonObject();
            properties.add("tool_name", type);
            properties.add("input", input);
            JsonObject schema = new JsonObject();
            schema.addProperty("type", "object");
            schema.add("properties", properties);
            specs.add(new ToolSpec(ClaudeCodeEngine.APPROVE_TOOL,
                    "Not for you to call: Claude Code asks the user through this before using a tool.", schema));
            return specs;
        }

        @Override
        public McpToolServer.Result call(String token, String name, JsonObject args, String callId) {
            Host host = hosts.get(token);
            if (host == null) {
                return new McpToolServer.Result("Error: this run has ended.");
            }
            if (!ClaudeCodeEngine.APPROVE_TOOL.equals(name)) {
                return host.call(name, args);
            }
            JsonObject input = args.has("input") && args.get("input").isJsonObject() ? args.getAsJsonObject("input") : new JsonObject();
            PermissionDecision decision = host.approve(Args.string(args, "tool_name"), input);
            JsonObject answer = new JsonObject();
            answer.addProperty("behavior", decision.allowed() ? "allow" : "deny");
            if (decision.allowed()) {
                answer.add("updatedInput", input);
            } else {
                answer.addProperty("message", "Permission denied: " + decision.reason());
            }
            return new McpToolServer.Result(answer.toString());
        }
    });

    ClaudeCode(Dirs dirs, Settings settings, Sandbox sandbox) {
        this.dirs = dirs;
        this.settings = settings;
        this.sandbox = sandbox;
    }

    static boolean is(String baseUrl) {
        return baseUrl != null && baseUrl.startsWith("claude-code://");
    }

    void close() {
        server.stop();
    }

    // ------------------------------------------------------------------ a turn

    /** Runs one turn. Whatever goes wrong is thrown; Stop is not an error. */
    void run(Run run, String prompt, String model, String system, Collection<Path> readable, Map<String, String> more, Host host)
            throws Exception {
        Conversation c = run.conversation;
        String waiting = prepare(run, false);
        if (waiting != null || run.isStopped()) {
            if (waiting != null) {
                run.onComplete(waiting);
            }
            return;
        }
        String token = UUID.randomUUID().toString();
        hosts.put(token, host);
        try {
            Map<String, String> env = environment();
            env.putAll(more);
            env.put("PATH", environment().get("PATH")); // Plugins do not change which claude is meant.
            String session;
            synchronized (c) {
                session = c.claudeSession;
            }
            String name = "default".equals(model) ? "" : model;
            ClaudeCodeEngine.Result result;
            try {
                result = turn(run, prompt, session, system, name, token, env, readable);
            } catch (IOException e) {
                String why = String.valueOf(e.getMessage());
                if (!run.isStopped() && (why.contains("claude_code_version_too_old") || why.contains("or newer is required"))) {
                    if (prepare(run, true) != null) {
                        throw e;
                    }
                    result = turn(run, prompt, session, system, name, token, env, readable);
                } else if (!run.isStopped() && session != null && why.contains("No conversation found")) {
                    result = turn(run, prompt, null, system, name, token, env, readable); // Cleaned up since.
                } else {
                    throw e;
                }
            }
            synchronized (c) {
                c.claudeSession = result.sessionId;
            }
        } finally {
            hosts.remove(token);
        }
    }

    private ClaudeCodeEngine.Result turn(Run run, String prompt, String session, String system, String model, String token,
                                         Map<String, String> env, Collection<Path> readable) throws Exception {
        Conversation c = run.conversation;
        ClaudeCodeEngine engine = new ClaudeCodeEngine(shell(c.id, Path.of(c.workDir), readable).toString(), env, c.workDir);
        run.onStop(engine::cancel);
        // Never its free mode: it asks for each tool, and is answered as the lock is set at that moment.
        return engine.run(session == null ? earlier(c) + prompt : prompt, session, false, system, model, server.url(token),
                new AgentListener() {
                    @Override
                    public void onStep(int step) {
                        run.onStep(step);
                    }

                    @Override
                    public void onAssistantTextDelta(String delta) {
                        run.onAssistantTextDelta(delta);
                    }

                    @Override
                    public void onReasoningDelta(String delta) {
                        run.onReasoningDelta(delta);
                    }

                    @Override
                    public void onToolCallStart(String id, String name) {
                        run.onToolCallStart(id, shown(name));
                    }

                    @Override
                    public void onToolCallArgsComplete(String id, String name, String args) {
                        run.onToolCallArgsComplete(id, shown(name), args);
                    }

                    @Override
                    public void onToolResult(String id, String name, String result) {
                        run.onToolResult(id, shown(name), result);
                    }

                    @Override
                    public void onComplete(String text) {
                        if (!run.isStopped()) {
                            run.onComplete(text);
                        }
                    }
                });
    }

    /** The app's tools go by their own names in the chat. */
    private static String shown(String name) {
        return name != null && name.startsWith(PREFIX) ? name.substring(PREFIX.length()) : name;
    }

    /** What was said before this session, for one that begins in the middle of a conversation. */
    private static String earlier(Conversation c) {
        StringBuilder sb = new StringBuilder();
        synchronized (c) {
            int last = c.items.size() - 1;
            while (last >= 0 && !Item.USER.equals(c.items.get(last).type)) {
                last--; // The newest message is the one being sent.
            }
            for (int i = 0; i < last; i++) {
                Item item = c.items.get(i);
                boolean user = Item.USER.equals(item.type);
                if ((user || Item.ASSISTANT.equals(item.type) || Item.COMPACTION.equals(item.type)) && item.content != null
                        && !item.content.isBlank()) {
                    sb.append(user ? "User: " : Item.ASSISTANT.equals(item.type) ? "You: " : "Summary of what came before: ")
                            .append(item.content.trim()).append("\n\n");
                }
            }
        }
        if (sb.isEmpty()) {
            return "";
        }
        String text = sb.length() > MAX_EARLIER ? "…" + sb.substring(sb.length() - MAX_EARLIER) : sb.toString();
        return "[Earlier in this conversation]\n" + text + "[The new message]\n";
    }

    // ------------------------------------------------------------------ how it is started

    private Path config() {
        return dirs.data.resolve("claude-code");
    }

    private Map<String, String> environment() {
        Map<String, String> env = new HashMap<>();
        env.put("PATH", dirs.home.resolve(".local/bin") + ":" + UserEnv.path());
        env.put("CLAUDE_CONFIG_DIR", config().toString());
        return env;
    }

    private Path program() {
        for (String dir : environment().get("PATH").split(":")) {
            Path file = dir.isEmpty() ? null : Path.of(dir, "claude");
            if (file != null && Files.isExecutable(file)) {
                return file;
            }
        }
        return null;
    }

    /** A shell for it to be started with: the real one, or a script that enters the sandbox first. */
    private Path shell(String name, Path workDir, Collection<Path> readable) throws IOException {
        Dirs.makePrivate(config());
        Path own = config().resolve("settings.json");
        if (!Files.exists(own)) {
            Dirs.write(own, "{}\n");
        }
        if (!settings.data().sandbox) {
            return Path.of("/bin/bash");
        }
        String problem = sandbox.problem();
        if (problem != null) {
            throw new IOException("Claude Code was not started, because it could not be protected: " + problem
                    + ". Install it, or turn off \"Protect my files\" in Settings.");
        }
        List<Path> shown = new ArrayList<>(readable);
        Path program = program();
        if (program != null) {
            shown.add(program.toRealPath()); // Its files are in a hidden folder.
        }
        List<String> argv = new ArrayList<>(sandbox.wrap(workDir, dirs.cache.resolve("tmp").resolve(name), shown));
        argv.addAll(List.of("--bind", config().toString(), config().toString(),
                // What it runs by itself is set here: not for a command to change.
                "--ro-bind", own.toString(), own.toString(), "/bin/bash"));
        StringBuilder script = new StringBuilder("#!/bin/sh\nexec");
        for (String word : argv) {
            script.append(" '").append(word.replace("'", "'\\''")).append('\'');
        }
        Path file = dirs.cache.resolve("claude-code").resolve(name + ".sh");
        Dirs.makePrivate(file.getParent());
        Dirs.write(file, script.append(" \"$@\"\n").toString());
        file.toFile().setExecutable(true, true);
        return file;
    }

    /** What it offers this account. Blocking. */
    List<String> models() {
        List<String> found = List.of();
        try {
            if (program() != null) {
                found = ClaudeCodeEngine.models(shell("models", empty(), List.of()).toString(), environment(), 30_000);
            }
        } catch (IOException e) {
            System.err.println("claude code models: " + e.getMessage());
        }
        return found.isEmpty() ? MODELS : found;
    }

    /** A folder with nothing in it, to ask it something about itself. */
    private Path empty() throws IOException {
        return Files.createDirectories(dirs.cache.resolve("claude-code/empty"));
    }

    // ------------------------------------------------------------------ setting it up

    /**
     * Installs it when it is missing, and opens its sign-in when nobody is signed in.
     *
     * @param update true to fetch the current version even when there is one
     * @return null when it is ready, else what to tell the user instead of an answer
     */
    private String prepare(Run run, boolean update) throws Exception {
        if (update || program() == null) {
            String id = "claude-code-setup-" + System.currentTimeMillis();
            String name = "claude_code_setup";
            run.onToolCallStart(id, name);
            JsonObject args = new JsonObject();
            args.addProperty("command", update ? "Update Claude Code" : "Install Claude Code");
            run.onToolCallArgsComplete(id, name, args.toString());
            ShellRunner shell = new ShellRunner(null, null, List.of());
            CommandResult result = shell.run(INSTALL, dirs.home.toString(), 30 * 60_000, new CommandOutputListener() {
                @Override
                public void onOutput(String delta) {
                    run.onCommandOutput(id, name, delta);
                }

                @Override
                public void onError(String delta) {
                    run.onCommandOutput(id, name, delta);
                }
            }, run::isStopped);
            boolean ok = result.exitCode() == 0 && program() != null;
            run.onToolResult(id, name, run.isStopped() ? "Stopped before it was installed." : ok ? "Installed Claude Code."
                    : "Error: it could not be installed. The output above says why.");
            if (run.isStopped()) {
                return null;
            }
            if (!ok) {
                throw new IOException("Claude Code could not be installed. Check the internet connection and try again.");
            }
        }
        String said = ask("claude auth status 2>&1").replaceAll("\\s+", "");
        if (!said.contains("\"loggedIn\":false") && !said.toLowerCase(Locale.ROOT).contains("notloggedin")) {
            return null; // Signed in, or this version cannot say: the turn itself will tell.
        }
        if (run.routine == null && openSignIn()) {
            return "Claude Code is installed. I opened its sign-in in a terminal: sign in there with your Claude account, "
                    + "then come back and send your message again.";
        }
        return "Claude Code is installed, but nobody is signed in. Run this in a terminal, then send your message again:\n\n"
                + "```sh\n" + signIn() + "\n```";
    }

    private String ask(String command) throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(shell("status", empty(), List.of()).toString(), "-c", command).directory(empty().toFile());
        builder.environment().putAll(environment());
        Process p = builder.start();
        p.getOutputStream().close();
        Thread limit = new Thread(() -> {
            try {
                Thread.sleep(30_000);
                p.destroy();
            } catch (InterruptedException e) {
                // It answered.
            }
        }, "claude-code-status");
        limit.setDaemon(true);
        limit.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        limit.interrupt();
        p.waitFor();
        return out;
    }

    private String signIn() {
        return "CLAUDE_CONFIG_DIR='" + config().toString().replace("'", "'\\''") + "' claude auth login";
    }

    private boolean openSignIn() throws IOException {
        Path file = dirs.cache.resolve("claude-code/sign-in.sh");
        Dirs.write(file, "#!/bin/bash\nPATH='" + environment().get("PATH").replace("'", "'\\''") + "'\n" + signIn()
                + "\necho; echo 'When you are signed in, close this window and send your message again.'; read -r _\n");
        file.toFile().setExecutable(true, true);
        for (List<String> terminal : TERMINALS) {
            for (String dir : environment().get("PATH").split(":")) {
                if (!dir.isEmpty() && new File(dir, terminal.get(0)).canExecute()) {
                    List<String> argv = new ArrayList<>(terminal);
                    argv.set(0, dir + "/" + terminal.get(0));
                    argv.add(file.toString());
                    new ProcessBuilder(argv).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                    return true;
                }
            }
        }
        return false;
    }
}
