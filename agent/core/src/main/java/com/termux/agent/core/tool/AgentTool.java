package com.termux.agent.core.tool;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Starts a sub-agent: a separate agent with the same model and tools but a fresh, empty context,
 * which works on one task the main agent writes for it and returns only its final report. Its
 * tool calls go through the same permission prompts, and each one is shown as a line of this
 * tool's output. Sub-agents cannot start sub-agents. The work itself is done by
 * {@link com.termux.agent.core.SubAgents}.
 */
public final class AgentTool implements Tool {

    public static final String NAME = "agent";

    /** Added to the system prompt of every sub-agent. */
    public static final String SUB_AGENT_PROMPT = "## You are a sub-agent\n"
            + "The main agent delegated one task to you. Only your final message goes back to it: it does not "
            + "see your tool calls or their output, and there is no user to answer questions. Work on the task "
            + "with your tools, make reasonable assumptions (and say which), then end with a complete, "
            + "self-contained report: what you did, what you found (with exact paths, commands, names and "
            + "numbers), and anything left undone.\n"
            + "While you work you may get a message marked [Message from the main agent] or [Message from the "
            + "user]. Follow it: it is newer than the task, and wins where the two differ.";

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
                        + "same response run at the same time: to split independent work, ask for them together. "
                        + "By default the call waits for the report. With background true it returns at once and "
                        + "the sub-agent keeps working while you do other things: watch it, send it new "
                        + "instructions, wait for it or stop it with the subagents tool; its report reaches you "
                        + "as a message when it finishes.",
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
        boolean background = args.has("background") && args.get("background").isJsonPrimitive()
                && args.get("background").getAsBoolean();
        if (background) {
            return context.subAgents().startInBackground(title, prompt, context.callId(), context.outputListener());
        }
        return context.subAgents().run(title, prompt, context.callId(), context.outputListener());
    }

    /** Marks this thread as running the sub-agent with that title, for its permission prompts. */
    public static void enter(String title) {
        CURRENT.set(title);
    }

    public static void leave() {
        CURRENT.remove();
    }

    /** " ls -la", " notes.md"…: the most telling argument of a call, short. */
    public static String brief(String args) {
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
        JsonObject background = new JsonObject();
        background.addProperty("type", "boolean");
        background.addProperty("description", "true: do not wait for the report; go on working and manage the "
                + "sub-agent with the subagents tool. Default false.");
        props.add("background", background);
        root.add("properties", props);
        com.google.gson.JsonArray required = new com.google.gson.JsonArray();
        required.add("description");
        required.add("prompt");
        root.add("required", required);
        return root;
    }
}
