package com.termux.agent.core.plugin;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * A plugin's {@code plugin.json}: what it installs, the settings it asks for, and what it gives
 * the agent (tools, MCP servers, skills, instructions, environment for the shell).
 *
 * <pre>
 * {
 *   "id": "slack", "name": "Slack", "version": "1.0.0",
 *   "description": "Read and post Slack messages.", "author": "…", "homepage": "https://…",
 *   "icon": "icon.png",
 *   "packages": ["curl", "jq"],                   // Termux packages, installed with what they need
 *   "install": "…",                               // then run once, in the plugin's folder
 *   "uninstall": "…",                             // optional, before the folder is deleted
 *   "config": [{"key": "SLACK_BOT_TOKEN", "label": "Bot token", "type": "secret", "required": true,
 *               "help": "…"}],
 *   "tools": [{"name": "send_message", "description": "…", "parameters": {JSON schema},
 *              "command": "sh \"$PLUGIN_DIR/send.sh\"", "approval": "ask", "timeout": 60}],
 *   "mcpServers": {"name": {"command": "…", "args": ["…"], "env": {"TOKEN": "${SLACK_BOT_TOKEN}"}}},
 *   "skills": "skills",                           // a folder of skills (SKILL.md)
 *   "prompt": "Instructions added to the agent's system prompt.",
 *   "shellEnv": ["GH_TOKEN"]                      // settings exported to every shell command
 * }
 * </pre>
 */
public final class PluginManifest {

    public static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,39}");
    private static final Pattern TOOL = Pattern.compile("[A-Za-z0-9_-]{1,40}");
    private static final Pattern PACKAGE = Pattern.compile("[a-z0-9][a-z0-9+._-]{0,80}");
    private static final Pattern KEY = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

    public enum FieldType { TEXT, SECRET, NUMBER, BOOLEAN, CHOICE }

    public static final class Field {
        public final String key;
        public final String label;
        public final FieldType type;
        public final boolean required;
        public final String defaultValue;
        public final String help;
        public final List<String> options;

        Field(String key, String label, FieldType type, boolean required, String defaultValue, String help, List<String> options) {
            this.key = key;
            this.label = label;
            this.type = type;
            this.required = required;
            this.defaultValue = defaultValue;
            this.help = help;
            this.options = options;
        }
    }

    public static final class ToolDef {
        public final String name;
        public final String description;
        public final JsonObject parameters;
        public final String command;
        /** True if the agent may call it without asking (it only reads). */
        public final boolean autoApprove;
        public final int timeoutSeconds;

        ToolDef(String name, String description, JsonObject parameters, String command, boolean autoApprove, int timeoutSeconds) {
            this.name = name;
            this.description = description;
            this.parameters = parameters;
            this.command = command;
            this.autoApprove = autoApprove;
            this.timeoutSeconds = timeoutSeconds;
        }
    }

    public final String id;
    public final String name;
    public final String version;
    public final String description;
    public final String author;
    public final String homepage;
    public final String icon;
    /** Termux packages to install (with upgrades of the installed packages they depend on). */
    public final List<String> packages;
    public final String install;
    public final String uninstall;
    public final List<Field> config;
    public final List<ToolDef> tools;
    /** The "mcpServers" object as written; ${KEY} is replaced by settings when used. */
    public final JsonObject mcpServers;
    public final String skills;
    public final String prompt;
    public final List<String> shellEnv;

    private PluginManifest(JsonObject o) {
        id = str(o, "id", "");
        if (!ID.matcher(id).matches()) {
            throw new IllegalArgumentException("\"id\" must be lowercase letters, digits and dashes (got \"" + id + "\")");
        }
        name = str(o, "name", id);
        version = str(o, "version", "0");
        description = str(o, "description", "");
        author = str(o, "author", "");
        homepage = str(o, "homepage", "");
        icon = str(o, "icon", "");
        install = str(o, "install", "");
        List<String> pkgs = new ArrayList<>();
        for (JsonElement e : array(o, "packages")) {
            String name = e.getAsString();
            if (!PACKAGE.matcher(name).matches()) {
                throw new IllegalArgumentException("package name \"" + name + "\" is not valid");
            }
            pkgs.add(name);
        }
        packages = Collections.unmodifiableList(pkgs);
        uninstall = str(o, "uninstall", "");
        skills = str(o, "skills", "");
        prompt = str(o, "prompt", "");
        List<Field> fields = new ArrayList<>();
        for (JsonElement e : array(o, "config")) {
            JsonObject f = e.getAsJsonObject();
            String key = str(f, "key", "");
            if (!KEY.matcher(key).matches()) {
                throw new IllegalArgumentException("config key \"" + key + "\" must be a valid environment variable name");
            }
            FieldType type;
            try {
                type = FieldType.valueOf(str(f, "type", "text").toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException ex) {
                type = FieldType.TEXT;
            }
            List<String> options = new ArrayList<>();
            for (JsonElement opt : array(f, "options")) options.add(opt.getAsString());
            fields.add(new Field(key, str(f, "label", key), type, f.has("required") && f.get("required").getAsBoolean(),
                    str(f, "default", ""), str(f, "help", ""), Collections.unmodifiableList(options)));
        }
        config = Collections.unmodifiableList(fields);
        List<ToolDef> toolDefs = new ArrayList<>();
        for (JsonElement e : array(o, "tools")) {
            JsonObject t = e.getAsJsonObject();
            String toolName = str(t, "name", "");
            if (!TOOL.matcher(toolName).matches()) {
                throw new IllegalArgumentException("tool name \"" + toolName + "\" must be letters, digits, _ or -");
            }
            String command = str(t, "command", "");
            if (command.isEmpty()) {
                throw new IllegalArgumentException("tool \"" + toolName + "\" needs a \"command\"");
            }
            JsonObject params = t.has("parameters") && t.get("parameters").isJsonObject()
                    ? t.getAsJsonObject("parameters") : emptySchema();
            int timeout = t.has("timeout") ? Math.max(1, Math.min(3600, t.get("timeout").getAsInt())) : 120;
            toolDefs.add(new ToolDef(toolName, str(t, "description", ""), params, command,
                    "auto".equals(str(t, "approval", "ask")), timeout));
        }
        tools = Collections.unmodifiableList(toolDefs);
        mcpServers = o.has("mcpServers") && o.get("mcpServers").isJsonObject() ? o.getAsJsonObject("mcpServers") : new JsonObject();
        List<String> env = new ArrayList<>();
        for (JsonElement e : array(o, "shellEnv")) env.add(e.getAsString());
        shellEnv = Collections.unmodifiableList(env);
    }

    /** Parses plugin.json; throws IllegalArgumentException with a readable message. */
    public static PluginManifest parse(String json) {
        JsonElement root;
        try {
            root = JsonParser.parseString(json);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("plugin.json is not valid JSON: " + e.getMessage());
        }
        if (!root.isJsonObject()) {
            throw new IllegalArgumentException("plugin.json must be a JSON object");
        }
        try {
            return new PluginManifest(root.getAsJsonObject());
        } catch (IllegalStateException | ClassCastException | UnsupportedOperationException e) {
            throw new IllegalArgumentException("plugin.json has a value of the wrong type: " + e.getMessage());
        }
    }

    /** The tool's name as the model sees it: {@code <plugin id>__<tool>}. */
    public String toolName(ToolDef tool) {
        return id.replace('-', '_') + "__" + tool.name;
    }

    /** Whether setup has anything to run. */
    public boolean hasSetup() {
        return !packages.isEmpty() || !install.isEmpty();
    }

    public Field field(String key) {
        for (Field f : config) {
            if (f.key.equals(key)) return f;
        }
        return null;
    }

    static JsonObject emptySchema() {
        JsonObject o = new JsonObject();
        o.addProperty("type", "object");
        o.add("properties", new JsonObject());
        return o;
    }

    static String str(JsonObject o, String key, String def) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : def;
    }

    static JsonArray array(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonArray() ? e.getAsJsonArray() : new JsonArray();
    }
}
