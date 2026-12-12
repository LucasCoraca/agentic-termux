package com.termux.agent.core.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.termux.agent.core.SubAgents;
import java.util.ArrayList;
import java.util.List;

/**
 * Lets the main agent manage the sub-agents it started with the agent tool: see what each is
 * doing, send one new instructions while it works, wait for reports, or stop one.
 */
public final class SubAgentsTool implements Tool {

    public static final String NAME = "subagents";
    private static final int DEFAULT_WAIT = 120;

    private final ToolSpec spec = new ToolSpec(NAME,
            "Manage the sub-agents you started with the agent tool. action is one of: "
                    + "list (every sub-agent and its state); "
                    + "status (id: what it is doing now: its last steps, its latest text, whether it is stuck in a "
                    + "loop; for a finished one, its report); "
                    + "send (id, message: give it new instructions or a correction while it works; it reads them "
                    + "before its next step. Sent to one that already finished, it starts again with its earlier "
                    + "context); "
                    + "wait (optional id or ids, optional timeout in seconds, default " + DEFAULT_WAIT + ", at most "
                    + "600: pause until a background sub-agent finishes and get its report); "
                    + "stop (id: end it and get what it had done). "
                    + "Ids look like sub-3 and are given when a sub-agent starts. Reports of background sub-agents "
                    + "also reach you by themselves as messages, so check on one only when you have a reason to: "
                    + "it runs long, or you learned something that changes its task.",
            parameters());

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) {
        SubAgents subAgents = context.subAgents();
        if (subAgents == null) {
            return "Error: sub-agents are not available here.";
        }
        String action = string(args, "action").toLowerCase(java.util.Locale.ROOT);
        String id = string(args, "id");
        switch (action) {
            case "":
            case "list":
                return subAgents.list();
            case "status":
                return subAgents.status(id);
            case "send":
            case "message":
                if (id.isEmpty()) {
                    return "Error: id is required: which sub-agent to send the message to.\n" + subAgents.list();
                }
                return subAgents.send(id, string(args, "message"));
            case "wait": {
                List<String> ids = new ArrayList<>();
                if (!id.isEmpty()) {
                    ids.add(id);
                }
                if (args.has("ids") && args.get("ids").isJsonArray()) {
                    for (JsonElement e : args.get("ids").getAsJsonArray()) {
                        if (e.isJsonPrimitive() && !ids.contains(e.getAsString())) {
                            ids.add(e.getAsString());
                        }
                    }
                }
                int timeout = DEFAULT_WAIT;
                try {
                    if (args.has("timeout") && args.get("timeout").isJsonPrimitive()) {
                        timeout = (int) args.get("timeout").getAsDouble();
                    }
                } catch (RuntimeException ignored) {
                    // Not a number: keep the default.
                }
                return subAgents.await(ids, timeout, context.abort());
            }
            case "stop":
                if (id.isEmpty()) {
                    return "Error: id is required: which sub-agent to stop.\n" + subAgents.list();
                }
                return subAgents.stop(id);
            default:
                return "Error: unknown action \"" + action + "\". Use list, status, send, wait or stop.";
        }
    }

    private static String string(JsonObject args, String key) {
        if (args == null || !args.has(key) || !args.get(key).isJsonPrimitive()) {
            return "";
        }
        return args.get(key).getAsString().trim();
    }

    private static JsonObject parameters() {
        JsonObject root = new JsonObject();
        root.addProperty("type", "object");
        JsonObject props = new JsonObject();
        JsonObject action = new JsonObject();
        action.addProperty("type", "string");
        JsonArray actions = new JsonArray();
        for (String a : new String[] {"list", "status", "send", "wait", "stop"}) {
            actions.add(a);
        }
        action.add("enum", actions);
        props.add("action", action);
        JsonObject id = new JsonObject();
        id.addProperty("type", "string");
        id.addProperty("description", "The sub-agent's id, such as sub-3.");
        props.add("id", id);
        JsonObject ids = new JsonObject();
        ids.addProperty("type", "array");
        JsonObject item = new JsonObject();
        item.addProperty("type", "string");
        ids.add("items", item);
        ids.addProperty("description", "For wait: several sub-agents to wait for; the first to finish ends the wait.");
        props.add("ids", ids);
        JsonObject message = new JsonObject();
        message.addProperty("type", "string");
        message.addProperty("description", "For send: the instructions or correction for the sub-agent.");
        props.add("message", message);
        JsonObject timeout = new JsonObject();
        timeout.addProperty("type", "integer");
        timeout.addProperty("description", "For wait: the most seconds to wait.");
        props.add("timeout", timeout);
        root.add("properties", props);
        JsonArray required = new JsonArray();
        required.add("action");
        root.add("required", required);
        return root;
    }
}
