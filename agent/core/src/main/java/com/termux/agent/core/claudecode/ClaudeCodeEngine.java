package com.termux.agent.core.claudecode;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.AgentListener;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Runs a turn with Claude Code instead of the built-in engine: it starts the user's own
 * {@code claude} command, as they installed it and signed in to it, hands it the message and
 * turns the events it prints into the same listener calls the built-in engine makes. Claude Code
 * does the thinking and runs its own tools; nothing here reads or touches its sign-in.
 */
public final class ClaudeCodeEngine {

    /** What a finished turn leaves behind. */
    public static final class Result {
        /** Claude Code's name for the conversation; pass it to the next turn to continue it. */
        public final String sessionId;
        public final String text;

        Result(String sessionId, String text) {
            this.sessionId = sessionId;
            this.text = text;
        }
    }

    private final String shellPath;
    private final Map<String, String> env;
    private final String workDir;
    private volatile Process process;
    private volatile boolean cancelled;

    public ClaudeCodeEngine(String shellPath, Map<String, String> env, String workDir) {
        this.shellPath = shellPath;
        this.env = env == null ? new HashMap<String, String>() : env;
        this.workDir = workDir;
    }

    public void cancel() {
        cancelled = true;
        Process p = process;
        if (p != null) {
            p.destroy();
        }
    }

    public boolean isCancelled() {
        return cancelled;
    }

    /** The command line for a turn; the message goes in on standard input. */
    static String command(String sessionId, boolean free, boolean systemPrompt, String model) {
        return command(sessionId, free, systemPrompt, model, false);
    }

    /** The name the host's tools go by in Claude Code: mcp__phone__&lt;tool&gt;. */
    public static final String MCP_SERVER = "phone";
    /** The host's tool that Claude Code asks before using one of its own tools. */
    public static final String APPROVE_TOOL = "approve";

    static String command(String sessionId, boolean free, boolean systemPrompt, String model, boolean hostTools) {
        StringBuilder sb = new StringBuilder("exec claude -p --output-format stream-json --verbose --include-partial-messages");
        sb.append(" --permission-mode ").append(free ? "bypassPermissions" : "default");
        if (hostTools) {
            // The host's tools decide for themselves whom to ask, so Claude Code lets them through;
            // for its own tools it asks the host, unless everything is allowed anyway.
            sb.append(" --mcp-config \"$AGENT_CLAUDE_MCP\" --allowedTools mcp__").append(MCP_SERVER);
            if (!free) {
                sb.append(" --permission-prompt-tool mcp__").append(MCP_SERVER).append("__").append(APPROVE_TOOL);
            }
        }
        if (sessionId != null && sessionId.matches("[A-Za-z0-9-]{8,64}")) {
            sb.append(" --resume ").append(sessionId);
        }
        if (systemPrompt) {
            sb.append(" --append-system-prompt \"$AGENT_CLAUDE_SYSTEM\"");
        }
        if (model != null && model.matches("[A-Za-z0-9._\\[\\]-]{1,80}")) {
            sb.append(" --model ").append(model);
        }
        return sb.toString();
    }

    /**
     * Runs one turn and returns when Claude Code has finished.
     *
     * @param sessionId the earlier turn's session, or null to start a conversation
     * @param free true to let it run every tool without asking
     * @param systemPrompt added to Claude Code's own instructions, may be empty
     * @param model a Claude Code model name or alias, or empty for its default
     */
    public Result run(String prompt, String sessionId, boolean free, String systemPrompt, String model,
                      AgentListener listener) throws Exception {
        return run(prompt, sessionId, free, systemPrompt, model, null, listener);
    }

    /** @param mcpUrl the address of the host's tools (see {@link McpToolServer}), or null for none */
    public Result run(String prompt, String sessionId, boolean free, String systemPrompt, String model, String mcpUrl,
                      AgentListener listener) throws Exception {
        boolean hasSystem = systemPrompt != null && !systemPrompt.trim().isEmpty();
        ProcessBuilder pb = new ProcessBuilder(shellPath, "-c", command(sessionId, free, hasSystem, model, mcpUrl != null));
        pb.environment().putAll(env);
        if (mcpUrl != null) {
            JsonObject server = new JsonObject();
            server.addProperty("type", "http");
            server.addProperty("url", mcpUrl);
            JsonObject servers = new JsonObject();
            servers.add(MCP_SERVER, server);
            JsonObject config = new JsonObject();
            config.add("mcpServers", servers);
            pb.environment().put("AGENT_CLAUDE_MCP", config.toString());
            // The tools are on this device, and one of them may wait for the user.
            pb.environment().put("NO_PROXY", "127.0.0.1,localhost");
            pb.environment().put("no_proxy", "127.0.0.1,localhost");
            pb.environment().put("MCP_TOOL_TIMEOUT", "3600000");
        }
        if (hasSystem) {
            pb.environment().put("AGENT_CLAUDE_SYSTEM", systemPrompt);
        }
        if (workDir != null && !workDir.isEmpty() && new File(workDir).isDirectory()) {
            pb.directory(new File(workDir));
        }
        final Process p = pb.start();
        process = p;
        if (cancelled) {
            p.destroy();
        }
        final StringBuilder errors = new StringBuilder();
        Thread stderr = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
                for (String line; (line = r.readLine()) != null; ) {
                    synchronized (errors) {
                        if (errors.length() < 4000) {
                            errors.append(line).append('\n');
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }, "claude-code-stderr");
        stderr.setDaemon(true);
        stderr.start();
        try (OutputStream in = p.getOutputStream()) {
            in.write(prompt.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // It ended before reading: the exit code below says why.
        }
        Parser parser = new Parser(listener);
        List<String> stray = new ArrayList<>();
        Lines lines = new Lines(p.getInputStream());
        for (String line; (line = lines.next()) != null; ) {
            if (!parser.feed(line) && !line.trim().isEmpty() && stray.size() < 20) {
                stray.add(line.trim());
            }
            if (parser.finished) {
                break; // The result is the last word; what it left running may hold the pipe open.
            }
        }
        int exit = exitOf(p, parser.finished ? 5000 : 20000);
        stderr.join(2000);
        process = null;
        if (cancelled) {
            listener.onComplete(parser.finalText());
            return new Result(parser.sessionId != null ? parser.sessionId : sessionId, parser.finalText());
        }
        String said;
        synchronized (errors) {
            said = (errors.toString().trim() + "\n" + String.join("\n", stray)).trim();
        }
        if (exit == 127 || said.contains("claude: not found") || said.contains("claude: command not found")
                || said.contains("claude: inaccessible or not found")) {
            throw new IOException("Claude Code is not installed in Termux: the command \"claude\" was not found."
                    + " Install it in the terminal, sign in with \"claude auth login\", and try again.");
        }
        if (!parser.finished) {
            throw new IOException("Claude Code stopped without an answer (exit " + exit + ")"
                    + (said.isEmpty() ? "." : ": " + tail(said)));
        }
        if (parser.error) {
            throw new IOException("Claude Code: " + (parser.result.isEmpty() ? parser.resultKind : parser.result));
        }
        String text = parser.finalText();
        if ((text == null || text.trim().isEmpty()) && !parser.result.isEmpty()) {
            // Nothing was streamed: the answer is only in the result.
            text = parser.result;
            listener.onAssistantTextDelta(text);
        }
        listener.onComplete(text);
        return new Result(parser.sessionId, text);
    }

    /**
     * Asks the installed Claude Code which models it offers this account, the way its own SDK
     * does. Empty when it is not installed or does not answer in time.
     */
    public static List<String> models(String shellPath, Map<String, String> env, long timeoutMillis) {
        List<String> out = new ArrayList<>();
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(shellPath, "-c",
                    "exec claude -p --input-format stream-json --output-format stream-json --verbose 2>/dev/null");
            if (env != null) {
                pb.environment().putAll(env);
            }
            final Process started = pb.start();
            p = started;
            Thread watchdog = new Thread(() -> {
                try {
                    Thread.sleep(timeoutMillis);
                } catch (InterruptedException e) {
                    return;
                }
                started.destroy();
            }, "claude-code-models");
            watchdog.setDaemon(true);
            watchdog.start();
            OutputStream in = started.getOutputStream();
            in.write("{\"type\":\"control_request\",\"request_id\":\"models\",\"request\":{\"subtype\":\"initialize\"}}\n"
                    .getBytes(StandardCharsets.UTF_8));
            in.flush();
            Lines lines = new Lines(started.getInputStream());
            for (String line; (line = lines.next()) != null; ) {
                List<String> found = modelsIn(line);
                if (found != null) {
                    out.addAll(found);
                    break;
                }
            }
            watchdog.interrupt();
        } catch (IOException | RuntimeException ignored) {
            // Not installed, or an older Claude Code that does not answer this.
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
        return out;
    }

    /** The model names in Claude Code's answer to "initialize", or null when the line is not that answer. */
    static List<String> modelsIn(String line) {
        try {
            JsonElement e = JsonParser.parseString(line);
            if (!e.isJsonObject() || !"control_response".equals(Parser.str(e.getAsJsonObject(), "type"))) {
                return null;
            }
            List<String> out = new ArrayList<>();
            JsonElement response = e.getAsJsonObject().get("response");
            JsonElement inner = response != null && response.isJsonObject() ? response.getAsJsonObject().get("response") : null;
            JsonElement models = inner != null && inner.isJsonObject() ? inner.getAsJsonObject().get("models") : null;
            if (models != null && models.isJsonArray()) {
                for (JsonElement m : models.getAsJsonArray()) {
                    String value = m.isJsonObject() ? Parser.str(m.getAsJsonObject(), "value") : "";
                    if (!value.isEmpty() && !out.contains(value)) {
                        out.add(value);
                    }
                }
            }
            return out;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The exit code, giving the process a moment to end by itself before it is ended. */
    private static int exitOf(Process p, long patienceMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + patienceMillis;
        while (true) {
            try {
                return p.exitValue();
            } catch (IllegalThreadStateException running) {
                if (System.currentTimeMillis() > deadline) {
                    p.destroy();
                    return -1;
                }
                Thread.sleep(50);
            }
        }
    }

    /**
     * Reads a process's output a line at a time. On Android, when the process ends while a read
     * is waiting, the read fails with "interrupted by close()" and the rest of the output is
     * handed over in memory: reading again gets it, so such a failure is not the end.
     */
    static final class Lines {
        private final InputStreamReader reader;
        private final StringBuilder pending = new StringBuilder();
        private final char[] buffer = new char[8192];
        private boolean ended;

        Lines(java.io.InputStream in) {
            reader = new InputStreamReader(in, StandardCharsets.UTF_8);
        }

        /** The next line, or null at the end of the output. */
        String next() {
            while (true) {
                int newline = pending.indexOf("\n");
                if (newline >= 0) {
                    String line = pending.substring(0, newline);
                    pending.delete(0, newline + 1);
                    return line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
                }
                if (ended) {
                    if (pending.length() == 0) {
                        return null;
                    }
                    String last = pending.toString();
                    pending.setLength(0);
                    return last;
                }
                int failures = 0;
                while (true) {
                    try {
                        int n = reader.read(buffer);
                        if (n < 0) {
                            ended = true;
                        } else {
                            pending.append(buffer, 0, n);
                        }
                        break;
                    } catch (IOException e) {
                        if (++failures > 3) {
                            ended = true;
                            break;
                        }
                    }
                }
            }
        }
    }

    private static String tail(String text) {
        return text.length() > 600 ? "…" + text.substring(text.length() - 600) : text;
    }

    /** Turns the lines Claude Code prints (one JSON object each) into listener calls. */
    static final class Parser {
        private final AgentListener listener;
        private final Set<String> started = new HashSet<>();
        private final Map<String, String> toolNames = new HashMap<>();
        private final StringBuilder lastText = new StringBuilder();
        private boolean streamedText;
        private int step;
        String sessionId;
        String result = "";
        String resultKind = "";
        boolean finished;
        boolean error;

        Parser(AgentListener listener) {
            this.listener = listener;
        }

        String finalText() {
            return !result.isEmpty() ? result : lastText.toString().trim();
        }

        /** @return false when the line was not one of Claude Code's events */
        boolean feed(String line) {
            JsonObject o;
            try {
                JsonElement e = JsonParser.parseString(line);
                if (!e.isJsonObject()) {
                    return false;
                }
                o = e.getAsJsonObject();
            } catch (RuntimeException e) {
                return false;
            }
            String type = str(o, "type");
            if (o.has("session_id") && !str(o, "session_id").isEmpty()) {
                sessionId = str(o, "session_id");
            }
            // What a sub-agent of Claude Code's does is its own business; its tool call shows the outcome.
            boolean inner = o.has("parent_tool_use_id") && !o.get("parent_tool_use_id").isJsonNull();
            if ("stream_event".equals(type) && !inner && o.has("event") && o.get("event").isJsonObject()) {
                streamEvent(o.getAsJsonObject("event"));
            } else if ("assistant".equals(type) && !inner) {
                assistant(content(o));
            } else if ("user".equals(type) && !inner) {
                toolResults(content(o));
            } else if ("result".equals(type)) {
                finished = true;
                resultKind = str(o, "subtype");
                result = str(o, "result");
                error = o.has("is_error") && o.get("is_error").isJsonPrimitive() && o.get("is_error").getAsBoolean();
            }
            return !type.isEmpty();
        }

        private void streamEvent(JsonObject event) {
            String kind = str(event, "type");
            if ("message_start".equals(kind)) {
                streamedText = false;
                lastText.setLength(0);
                listener.onStep(++step);
            } else if ("content_block_start".equals(kind) && event.has("content_block")
                    && event.get("content_block").isJsonObject()) {
                JsonObject block = event.getAsJsonObject("content_block");
                if ("tool_use".equals(str(block, "type"))) {
                    startTool(str(block, "id"), str(block, "name"));
                }
            } else if ("content_block_delta".equals(kind) && event.has("delta") && event.get("delta").isJsonObject()) {
                JsonObject delta = event.getAsJsonObject("delta");
                String deltaKind = str(delta, "type");
                if ("text_delta".equals(deltaKind)) {
                    streamedText = true;
                    lastText.append(str(delta, "text"));
                    listener.onAssistantTextDelta(str(delta, "text"));
                } else if ("thinking_delta".equals(deltaKind)) {
                    listener.onReasoningDelta(str(delta, "thinking"));
                }
            }
        }

        private void assistant(JsonArray blocks) {
            for (JsonElement e : blocks) {
                if (!e.isJsonObject()) {
                    continue;
                }
                JsonObject block = e.getAsJsonObject();
                String kind = str(block, "type");
                if ("text".equals(kind) && !streamedText) {
                    // No partial events came (an older Claude Code): the text arrives whole.
                    lastText.setLength(0);
                    lastText.append(str(block, "text"));
                    listener.onAssistantTextDelta(str(block, "text"));
                } else if ("tool_use".equals(kind)) {
                    String id = str(block, "id");
                    startTool(id, str(block, "name"));
                    listener.onToolCallArgsComplete(id, str(block, "name"),
                            block.has("input") ? block.get("input").toString() : "{}");
                }
            }
        }

        private void startTool(String id, String name) {
            if (started.add(id)) {
                toolNames.put(id, name);
                listener.onToolCallStart(id, name);
            }
        }

        private void toolResults(JsonArray blocks) {
            for (JsonElement e : blocks) {
                if (!e.isJsonObject() || !"tool_result".equals(str(e.getAsJsonObject(), "type"))) {
                    continue;
                }
                JsonObject block = e.getAsJsonObject();
                String id = str(block, "tool_use_id");
                StringBuilder text = new StringBuilder();
                JsonElement content = block.get("content");
                if (content != null && content.isJsonPrimitive()) {
                    text.append(content.getAsString());
                } else if (content != null && content.isJsonArray()) {
                    for (JsonElement part : content.getAsJsonArray()) {
                        if (part.isJsonObject() && "text".equals(str(part.getAsJsonObject(), "type"))) {
                            text.append(text.length() == 0 ? "" : "\n").append(str(part.getAsJsonObject(), "text"));
                        }
                    }
                }
                String name = toolNames.get(id);
                listener.onToolResult(id, name == null ? "" : name, text.toString());
            }
        }

        private static JsonArray content(JsonObject o) {
            if (o.has("message") && o.get("message").isJsonObject()) {
                JsonElement c = o.getAsJsonObject("message").get("content");
                if (c != null && c.isJsonArray()) {
                    return c.getAsJsonArray();
                }
            }
            return new JsonArray();
        }

        static String str(JsonObject o, String key) {
            JsonElement e = o.get(key);
            return e != null && e.isJsonPrimitive() ? e.getAsString() : "";
        }
    }
}
