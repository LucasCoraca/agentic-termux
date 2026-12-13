package com.termux.agent.core.memory;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;

/** Lets the agent edit what it remembers between conversations. */
public final class MemoryTool implements Tool {

    public static final String NAME = "memory";

    private static final String DESCRIPTION = "Save, change or drop something you remember between conversations."
            + " What is saved is shown to you at the start of every conversation (the Memory section of the system"
            + " prompt). Two places: target \"user\" for the user (name, work, preferences, how they want you to"
            + " act, corrections they gave you) and target \"memory\" for your own notes (facts about this phone and"
            + " its setup, what works here and what does not, lessons learned). Actions: \"add\" (content),"
            + " \"replace\" (old_text: a few words only that entry contains; content: the new entry) and \"remove\""
            + " (old_text). One short fact per entry, written so it still makes sense months from now (use dates,"
            + " not \"tomorrow\"). Space is small: when a save does not fit you are told, and you must merge or"
            + " remove entries first. Save right away when you learn something lasting; never save passwords or"
            + " keys, the progress of the current task, or things you can look up again.";

    private final MemoryStore store;
    private final ToolSpec spec = new ToolSpec(NAME, DESCRIPTION, parameters());

    public MemoryTool(MemoryStore store) {
        this.store = store;
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        String action = string(args, "action");
        String target = string(args, "target");
        if (!MemoryStore.isTarget(target)) {
            return "Error: target must be \"user\" or \"memory\".";
        }
        try {
            String done;
            if ("add".equals(action)) {
                store.add(target, string(args, "content"));
                done = "Saved.";
            } else if ("replace".equals(action)) {
                store.replace(target, string(args, "old_text"), string(args, "content"));
                done = "Replaced.";
            } else if ("remove".equals(action)) {
                store.remove(target, string(args, "old_text"));
                done = "Removed.";
            } else {
                return "Error: action must be \"add\", \"replace\" or \"remove\".";
            }
            return done + " " + store.describe(target);
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage() + "\n\n" + store.describe(target);
        }
    }

    private static String string(JsonObject args, String key) {
        return args != null && args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsString() : "";
    }

    private static JsonObject parameters() {
        JsonObject props = new JsonObject();
        props.add("action", enumOf("What to do.", "add", "replace", "remove"));
        props.add("target", enumOf("\"user\": about the user. \"memory\": your own notes.", "user", "memory"));
        props.add("content", text("The entry to save (add, replace)."));
        props.add("old_text", text("A few words that only the entry to change contains (replace, remove)."));
        JsonArray required = new JsonArray();
        required.add("action");
        required.add("target");
        JsonObject params = new JsonObject();
        params.addProperty("type", "object");
        params.add("properties", props);
        params.add("required", required);
        return params;
    }

    private static JsonObject text(String description) {
        JsonObject o = new JsonObject();
        o.addProperty("type", "string");
        o.addProperty("description", description);
        return o;
    }

    private static JsonObject enumOf(String description, String... values) {
        JsonObject o = text(description);
        JsonArray array = new JsonArray();
        for (String v : values) {
            array.add(v);
        }
        o.add("enum", array);
        return o;
    }
}
