package com.termux.agent.core.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

public final class TermuxApiTool implements Tool {

    private static final Pattern COMMAND_PATTERN = Pattern.compile("termux-[a-z0-9-]+");

    private final ToolSpec spec;

    public TermuxApiTool() {
        this.spec = new ToolSpec(
                "termux_api",
                "Run a Termux:API command such as termux-battery-status or termux-notification. Requires the Termux:API package and app.",
                parameters());
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        String command = requireString(args, "command");
        if (!COMMAND_PATTERN.matcher(command).matches()) {
            throw new IllegalArgumentException("command must be a termux-* command");
        }
        if (context.commandRunner() == null) {
            throw new IllegalStateException("no command runner configured");
        }
        int timeoutMillis = 120000;
        if (args.has("timeout_ms") && !args.get("timeout_ms").isJsonNull()) {
            timeoutMillis = args.get("timeout_ms").getAsInt();
        }
        List<String> parts = new ArrayList<>();
        parts.add(command);
        if (args.has("args") && !args.get("args").isJsonNull()) {
            JsonArray arr = args.getAsJsonArray("args");
            for (JsonElement element : arr) {
                parts.add(quote(element.getAsString()));
            }
        }
        CommandResult result = context.commandRunner().run(String.join(" ", parts), context.workingDir(), timeoutMillis, context.outputListener(), context.abort());
        StringBuilder sb = new StringBuilder();
        sb.append("exit_code: ").append(result.exitCode());
        if (result.timedOut()) {
            sb.append(" (timed out)");
        }
        if (result.aborted()) {
            sb.append(" (cancelled)");
        }
        sb.append('\n');
        if (!result.stdout().isEmpty()) {
            sb.append("stdout:\n").append(result.stdout()).append('\n');
        }
        if (!result.stderr().isEmpty()) {
            sb.append("stderr:\n").append(result.stderr()).append('\n');
        }
        return sb.toString();
    }

    private static String quote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static JsonObject parameters() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject properties = new JsonObject();
        JsonObject command = new JsonObject();
        command.addProperty("type", "string");
        command.addProperty("description", "Termux:API command name, for example termux-battery-status.");
        properties.add("command", command);
        JsonObject args = new JsonObject();
        args.addProperty("type", "array");
        JsonObject items = new JsonObject();
        items.addProperty("type", "string");
        args.add("items", items);
        args.addProperty("description", "Optional command arguments.");
        properties.add("args", args);
        JsonObject timeout = new JsonObject();
        timeout.addProperty("type", "integer");
        timeout.addProperty("description", "Optional timeout in milliseconds.");
        properties.add("timeout_ms", timeout);
        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("command");
        schema.add("required", required);
        schema.addProperty("additionalProperties", false);
        return schema;
    }

    private static String requireString(JsonObject args, String key) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) {
            throw new IllegalArgumentException("missing required argument: " + key);
        }
        return args.get(key).getAsString();
    }
}
