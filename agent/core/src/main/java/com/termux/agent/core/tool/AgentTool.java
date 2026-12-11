package com.termux.agent.core.tool;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.AgentEngine;
import com.termux.agent.core.AgentListener;

/**
 * Starts a sub-agent: a separate agent with the same model and tools but a fresh, empty context,
 * which works on one task the main agent writes for it and returns only its final report. Its
 * tool calls go through the same permission prompts, and each one is shown as a line of this
 * tool's output. Sub-agents cannot start sub-agents.
 */
public final class AgentTool implements Tool {

    public static final String NAME = "agent";
    private static final int MAX_REPORT = 30_000;

    /** Added to the system prompt of every sub-agent. */
    public static final String SUB_AGENT_PROMPT = "## You are a sub-agent\n"
            + "The main agent delegated one task to you. Only your final message goes back to it: it does not "
            + "see your tool calls or their output, and there is no user to answer questions. Work on the task "
            + "with your tools, make reasonable assumptions (and say which), then end with a complete, "
            + "self-contained report: what you did, what you found (with exact paths, commands, names and "
            + "numbers), and anything left undone.";

    private final ToolSpec spec;
    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    /** The title of the sub-agent running on this thread (null for the main agent), for prompts. */
    public static String currentTitle() {
        return CURRENT.get();
    }

    public AgentTool() {
        this.spec = new ToolSpec(NAME,
                "Start a sub-agent: a separate agent with your tools (and its own browser) and a fresh, empty context. It works on the "
                        + "task you give it, step by step, and returns only its final report. Use it for "
                        + "self-contained work that takes many steps or would fill your context with output "
                        + "(researching, searching many files, investigating a problem, a side task), so you "
                        + "get back just the result. It knows nothing of this conversation: put everything it "
                        + "needs in prompt (the goal, relevant paths and facts, constraints, and what to report). "
                        + "It cannot ask you questions or start sub-agents itself. Several agent calls in the "
                        + "same response run at the same time: to split independent work, ask for them together.",
                parameters());
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        String prompt = string(args, "prompt");
        if (prompt.isEmpty()) {
            return "Error: prompt is required: the full task for the sub-agent.";
        }
        if (context.subAgents() == null) {
            return "Error: sub-agents are not available here.";
        }
        String title = string(args, "description");
        final AgentEngine child = context.subAgents().apply(title);
        final CommandOutputListener out = context.outputListener();
        final int[] calls = {0};
        AgentListener listener = new AgentListener() {
            @Override
            public void onToolCallArgsComplete(String id, String toolName, String toolArgs) {
                calls[0]++;
                emit(out, "• " + toolName + brief(toolArgs) + "\n");
            }

            @Override
            public void onToolResult(String toolCallId, String toolName, String result) {
                if (result != null && (result.startsWith("Error") || result.startsWith("Permission denied"))) {
                    emit(out, "  ✗ " + firstLine(result, 120) + "\n");
                }
            }

            @Override
            public void onRetry(int attempt, int maxAttempts, long delayMs, Throwable error) {
                emit(out, "  retrying (" + attempt + "/" + maxAttempts + ")…\n");
            }
        };
        // Stop with the main agent: Stop cancels the run that is waiting on this tool.
        final java.util.function.BooleanSupplier abort = context.abort();
        final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
        Thread watcher = null;
        if (abort != null) {
            watcher = new Thread(() -> {
                while (!done.get()) {
                    if (abort.getAsBoolean()) {
                        child.cancel();
                        return;
                    }
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }, "sub-agent-stop");
            watcher.setDaemon(true);
            watcher.start();
        }
        String report;
        try {
            emit(out, "Sub-agent started\n");
            CURRENT.set(title.isEmpty() ? "Sub-agent" : title);
            report = child.run(prompt, listener);
        } catch (RuntimeException e) {
            return "Error: the sub-agent failed: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            CURRENT.remove();
            child.finishSubAgent();
            done.set(true);
            if (watcher != null) {
                watcher.interrupt();
            }
        }
        if (child.isCancelled()) {
            return "The sub-agent was stopped by the user before it finished.";
        }
        emit(out, "Sub-agent finished: " + calls[0] + (calls[0] == 1 ? " tool call\n" : " tool calls\n"));
        if (report == null || report.trim().isEmpty()) {
            return "The sub-agent finished without a report.";
        }
        if (report.length() > MAX_REPORT) {
            report = report.substring(0, MAX_REPORT) + "\n[report cut at " + MAX_REPORT + " characters]";
        }
        return "Report from the sub-agent (" + calls[0] + (calls[0] == 1 ? " tool call" : " tool calls") + "):\n\n" + report;
    }

    private static void emit(CommandOutputListener out, String text) {
        if (out != null) {
            out.onOutput(text);
        }
    }

    /** " ls -la", " notes.md"…: the most telling argument of a call, short. */
    static String brief(String args) {
        try {
            JsonElement parsed = JsonParser.parseString(args == null ? "" : args);
            if (!parsed.isJsonObject()) {
                return "";
            }
            JsonObject o = parsed.getAsJsonObject();
            String[] keys = {"command", "path", "url", "query", "action", "description", "name", "prompt", "text"};
            for (String key : keys) {
                if (o.has(key) && o.get(key).isJsonPrimitive()) {
                    String v = o.get(key).getAsString().replace('\n', ' ').trim();
                    if (key.equals("action") && o.has("url") && o.get("url").isJsonPrimitive()) {
                        v += " " + o.get("url").getAsString();
                    }
                    return v.isEmpty() ? "" : " " + (v.length() > 90 ? v.substring(0, 89) + "…" : v);
                }
            }
        } catch (RuntimeException ignored) {
            // Not JSON: show nothing.
        }
        return "";
    }

    private static String firstLine(String s, int max) {
        int nl = s.indexOf('\n');
        String line = nl >= 0 ? s.substring(0, nl) : s;
        return line.length() > max ? line.substring(0, max - 1) + "…" : line;
    }

    private static String string(JsonObject args, String key) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) {
            return "";
        }
        return args.get(key).getAsString().trim();
    }

    private static JsonObject parameters() {
        JsonObject root = new JsonObject();
        root.addProperty("type", "object");
        JsonObject props = new JsonObject();
        JsonObject description = new JsonObject();
        description.addProperty("type", "string");
        description.addProperty("description", "A short title for the task (3 to 6 words), shown to the user.");
        props.add("description", description);
        JsonObject prompt = new JsonObject();
        prompt.addProperty("type", "string");
        prompt.addProperty("description", "The complete task for the sub-agent: goal, context it needs, and what to report back.");
        props.add("prompt", prompt);
        root.add("properties", props);
        com.google.gson.JsonArray required = new com.google.gson.JsonArray();
        required.add("description");
        required.add("prompt");
        root.add("required", required);
        return root;
    }
}
