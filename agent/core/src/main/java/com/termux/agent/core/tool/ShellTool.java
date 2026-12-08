package com.termux.agent.core.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

public final class ShellTool implements Tool {

    private final ToolSpec spec;

    public ShellTool() {
        this.spec = new ToolSpec("shell", "Run a shell command in the agent working directory.", parameters());
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        String command = requireString(args, "command");
        if (context.commandRunner() == null) {
            throw new IllegalStateException("no command runner configured");
        }
        int timeoutMillis = 120000;
        if (args.has("timeout_ms") && !args.get("timeout_ms").isJsonNull()) {
            timeoutMillis = args.get("timeout_ms").getAsInt();
        }
        CommandResult result = context.commandRunner().run(command, context.workingDir(), timeoutMillis, context.outputListener(), context.abort());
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

    private static JsonObject parameters() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject properties = new JsonObject();
        JsonObject command = new JsonObject();
        command.addProperty("type", "string");
        command.addProperty("description", "Shell command to execute.");
        properties.add("command", command);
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
