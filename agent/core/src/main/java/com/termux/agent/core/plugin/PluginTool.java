package com.termux.agent.core.plugin;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.termux.agent.core.tool.CommandResult;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;

import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A plugin's tool: runs its command in the Termux shell, in the conversation's working folder.
 * The command gets the arguments as JSON on stdin and in {@code $TOOL_ARGS}, each top-level
 * argument as {@code $ARG_<NAME>}, the plugin's settings as environment variables, and
 * {@code $PLUGIN_DIR}. What it prints is the result; a non-zero exit is reported as an error.
 */
public final class PluginTool implements Tool {

    private static final int MAX_CHARS = 60000;
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

    private final ToolSpec spec;
    private final PluginManifest.ToolDef def;
    private final Map<String, String> env;

    public PluginTool(PluginManifest plugin, PluginManifest.ToolDef def, Map<String, String> env) {
        this.def = def;
        this.env = env;
        String description = def.description.isEmpty() ? plugin.name : def.description + " (" + plugin.name + " plugin)";
        this.spec = new ToolSpec(plugin.toolName(def), description, def.parameters);
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    public boolean autoApprove() {
        return def.autoApprove;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        if (context.commandRunner() == null) {
            return "Error: no shell available to run the plugin";
        }
        String command = script(args);
        CommandResult r = context.commandRunner().run(command, context.workingDir(), def.timeoutSeconds * 1000,
                context.outputListener(), context.abort());
        if (r.aborted()) {
            return "Error: stopped";
        }
        StringBuilder out = new StringBuilder();
        if (r.timedOut()) {
            out.append("Error: timed out after ").append(def.timeoutSeconds).append("s\n");
        } else if (r.exitCode() != 0) {
            out.append("Error: exit code ").append(r.exitCode()).append('\n');
        }
        out.append(r.stdout());
        if ((r.timedOut() || r.exitCode() != 0) && !r.stderr().isEmpty()) {
            out.append(out.length() > 0 && out.charAt(out.length() - 1) != '\n' ? "\n" : "").append(r.stderr());
        }
        String text = out.toString();
        if (text.trim().isEmpty()) {
            return "(no output)";
        }
        return text.length() > MAX_CHARS ? text.substring(0, MAX_CHARS) + "\n... [truncated]" : text;
    }

    /** The shell script run for these arguments. */
    String script(JsonObject args) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : env.entrySet()) {
            sb.append("export ").append(e.getKey()).append('=').append(quote(e.getValue())).append('\n');
        }
        String json = args == null ? "{}" : args.toString();
        sb.append("export TOOL_ARGS=").append(quote(json)).append('\n');
        if (args != null) {
            for (Map.Entry<String, JsonElement> e : args.entrySet()) {
                if (!ENV_NAME.matcher(e.getKey()).matches() || e.getValue().isJsonNull()) continue;
                String value = e.getValue().isJsonPrimitive() ? e.getValue().getAsString() : e.getValue().toString();
                sb.append("export ARG_").append(e.getKey().toUpperCase(Locale.ROOT)).append('=').append(quote(value)).append('\n');
            }
        }
        sb.append("printf '%s' \"$TOOL_ARGS\" | {\n").append(def.command).append("\n}\n");
        return sb.toString();
    }

    public static String quote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
