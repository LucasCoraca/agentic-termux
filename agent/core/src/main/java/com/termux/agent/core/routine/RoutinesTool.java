package com.termux.agent.core.routine;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;

import java.util.List;

/** Lets the agent set up tasks it will do later or regularly, without being asked each time. */
public final class RoutinesTool implements Tool {

    public static final String NAME = "routines";

    private static final String DESCRIPTION = "Tasks you do on a schedule without being asked each time: reminders,"
            + " a morning briefing, checking something regularly. Use it when the user wants something done later"
            + " or repeatedly. Actions: \"list\"; \"create\" (name, prompt, schedule); \"update\" (id, plus any of"
            + " name, prompt, schedule); \"pause\", \"resume\", \"delete\" (id). Schedule formats: " + Schedule.FORMATS
            + ". Times are in the phone's time zone; the current time is in the system prompt."
            + " Each run is a new conversation that knows nothing of this one, so write the prompt as complete"
            + " instructions: what to check, where, and what to tell the user. For a plain reminder the prompt is"
            + " just what to remind them of. The run's final message reaches the user as a notification by itself:"
            + " never tell a run to send a notification or a message. If a"
            + " run can find nothing worth telling, say in the prompt to answer exactly " + Routine.STATUS_SILENT_REPLY
            + ", which sends no notification. A run has your memory and skills and can read files, read the"
            + " calendar and the phone's notifications and use the browser, but cannot run shell commands, write"
            + " files, add calendar events, set alarms or use saved passwords unless the user allows"
            + " every tool for that routine in Settings → Routines, so do not plan routines around those. Creating"
            + " or changing a routine is shown to the user first.";

    private final RoutineStore store;
    private final ToolSpec spec = new ToolSpec(NAME, DESCRIPTION, parameters());

    public RoutinesTool(RoutineStore store) {
        this.store = store;
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    /** True for the actions that only look. */
    public static boolean readOnly(JsonObject args) {
        return "list".equals(string(args, "action"));
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        String action = string(args, "action");
        long now = System.currentTimeMillis();
        try {
            if ("list".equals(action)) {
                List<Routine> all = store.list();
                if (all.isEmpty()) {
                    return "There are no routines.";
                }
                StringBuilder sb = new StringBuilder("Routines (now: " + RoutineStore.time(now) + "):\n");
                for (Routine r : all) {
                    sb.append(describe(r)).append('\n');
                }
                return sb.toString().trim();
            }
            if ("create".equals(action)) {
                Routine r = store.create(string(args, "name"), string(args, "prompt"), string(args, "schedule"), now);
                return "Created. " + describe(r);
            }
            Routine target = store.find(string(args, "id"));
            if (target == null) {
                return "Error: no routine has the id \"" + string(args, "id") + "\". Use action \"list\" to see them.";
            }
            if ("update".equals(action)) {
                Routine r = store.update(target.id, optional(args, "name"), optional(args, "prompt"), optional(args, "schedule"), now);
                return "Updated. " + describe(r);
            }
            if ("pause".equals(action) || "resume".equals(action)) {
                store.setEnabled(target.id, "resume".equals(action), now);
                return ("resume".equals(action) ? "Resumed. " : "Paused. ") + describe(store.get(target.id));
            }
            if ("delete".equals(action)) {
                store.delete(target.id);
                return "Deleted the routine \"" + target.name + "\".";
            }
            return "Error: action must be \"list\", \"create\", \"update\", \"pause\", \"resume\" or \"delete\".";
        } catch (IllegalArgumentException e) {
            return "Error: " + e.getMessage();
        }
    }

    static String describe(Routine r) {
        StringBuilder sb = new StringBuilder();
        sb.append("- ").append(r.name).append(" (id ").append(r.id).append("): ").append(r.schedule);
        sb.append(r.enabled ? "; next run " + RoutineStore.time(r.nextRunAt)
                : r.failures >= RoutineStore.MAX_FAILURES ? "; paused after failing " + r.failures + " times" : "; paused");
        if (r.lastRunAt > 0) {
            sb.append("; last run ").append(RoutineStore.time(r.lastRunAt)).append(" (").append(r.lastStatus).append(')');
        }
        if (r.allTools()) {
            sb.append("; may use every tool");
        }
        sb.append("\n  Prompt: ").append(r.prompt.replace("\n", "\n  "));
        return sb.toString();
    }

    private static String string(JsonObject args, String key) {
        return args != null && args.has(key) && !args.get(key).isJsonNull() ? args.get(key).getAsString() : "";
    }

    private static String optional(JsonObject args, String key) {
        String value = string(args, key);
        return value.trim().isEmpty() ? null : value;
    }

    private static JsonObject parameters() {
        JsonObject props = new JsonObject();
        JsonObject action = text("What to do.");
        JsonArray actions = new JsonArray();
        for (String a : new String[] {"list", "create", "update", "pause", "resume", "delete"}) {
            actions.add(a);
        }
        action.add("enum", actions);
        props.add("action", action);
        props.add("id", text("The routine's id, from \"list\" (update, pause, resume, delete)."));
        props.add("name", text("A short name the user will recognise, e.g. \"Morning briefing\"."));
        props.add("prompt", text("Complete instructions for the run: it starts with no knowledge of this conversation."));
        props.add("schedule", text("When to run, e.g. \"daily at 7am\", \"in 30m\", \"every 2h\", \"0 9 * * 1-5\"."));
        JsonArray required = new JsonArray();
        required.add("action");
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
}
