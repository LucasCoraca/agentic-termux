package com.termux.app.plugins;

import android.content.Context;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.plugin.Plugins;
import com.termux.app.AgentExtensions;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pages of a plugin that the agent screen shows as a part of itself ("view" in plugin.json). The
 * plugin's program prints an address on this device and serves it until its input ends.
 */
public final class PluginView {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern FIELD = Pattern.compile("\\{([a-z_]+)\\}");

    public final String id;
    public final String title;
    /** After the address, for what a tool call is about: "d/{design}/", filled in from its arguments. */
    private final String mPath;
    private final List<String> mCommand = new ArrayList<>();
    private final Map<String, String> mEnv;

    private PluginView(String id, String title, JsonObject o, File dir, Map<String, String> env) {
        this.id = id;
        this.title = title;
        mPath = o.has("path") ? o.get("path").getAsString() : "";
        mEnv = env;
        mCommand.add(o.get("command").getAsString());
        JsonArray args = o.has("args") ? o.getAsJsonArray("args") : new JsonArray();
        for (JsonElement a : args) {
            mCommand.add(a.getAsString().replace("${PLUGIN_DIR}", dir.getPath()));
        }
    }

    /** The views of the plugins that are on and set up. Reads files. */
    public static List<PluginView> all(Context context) {
        List<PluginView> out = new ArrayList<>();
        Plugins plugins = AgentExtensions.get(context).plugins();
        for (Plugins.Installed p : plugins.list()) {
            if (!p.ready()) {
                continue;
            }
            try {
                JsonObject o = JsonParser.parseString(AgentExtensions.readFile(new File(p.dir, "plugin.json"))).getAsJsonObject().getAsJsonObject("view");
                if (o != null) {
                    out.add(new PluginView(p.id, o.has("title") ? o.get("title").getAsString() : p.manifest.name, o, p.dir, plugins.env(p)));
                }
            } catch (IOException | RuntimeException e) {
                // A broken entry only costs the plugin its view.
            }
        }
        return out;
    }

    /** What to show for a tool call, or null when it is not about something this plugin shows. */
    public String pathFor(String tool, String args) {
        if (tool == null || !tool.startsWith("mcp__" + id + "__") || mPath.isEmpty()) {
            return null;
        }
        try {
            JsonObject values = JsonParser.parseString(args == null ? "" : args).getAsJsonObject();
            Matcher m = FIELD.matcher(mPath);
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                String v = values.get(m.group(1)).getAsString();
                if (!NAME.matcher(v).matches()) {
                    return null;
                }
                m.appendReplacement(sb, Matcher.quoteReplacement(v));
            }
            return m.appendTail(sb).toString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Starts the plugin's program. Close its output stream to end it. */
    Process start(Context context) throws IOException {
        ProcessBuilder builder = AgentExtensions.command(context, mCommand, mEnv);
        builder.redirectError(new File("/dev/null"));
        return builder.start();
    }

    /** The address it serves, or null. Waits for it. */
    static String address(Process process) throws IOException {
        String line = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8)).readLine();
        return line != null && line.startsWith("http://127.0.0.1:") ? line.trim() : null;
    }
}
