package com.termux.agent.core.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One MCP server entry. The file format is the common {@code mcpServers} JSON used by Claude
 * Desktop / Claude Code / Cursor:
 * <pre>
 * { "mcpServers": {
 *     "fs":   { "command": "npx", "args": ["-y", "@modelcontextprotocol/server-filesystem", "~"] },
 *     "docs": { "type": "http", "url": "https://example.com/mcp", "headers": {"Authorization": "Bearer …"} },
 *     "old":  { "type": "sse",  "url": "https://example.com/sse" }
 * } }
 * </pre>
 * Also accepted: opencode's {@code "mcp"} key with {@code "type": "local"|"remote"} and a
 * {@code command} array, and {@code "disabled": true} / {@code "enabled": false}.
 */
public final class McpServerConfig {

    public enum Type { STDIO, HTTP, SSE }

    public final String name;
    public final Type type;
    /** For STDIO: program and arguments. */
    public final List<String> command;
    public final Map<String, String> env;
    /** For HTTP/SSE. */
    public final String url;
    public final Map<String, String> headers;
    public final boolean enabled;

    public McpServerConfig(String name, Type type, List<String> command, Map<String, String> env,
                           String url, Map<String, String> headers, boolean enabled) {
        this.name = name;
        this.type = type;
        this.command = command == null ? Collections.<String>emptyList() : Collections.unmodifiableList(new ArrayList<>(command));
        this.env = env == null ? Collections.<String, String>emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(env));
        this.url = url;
        this.headers = headers == null ? Collections.<String, String>emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(headers));
        this.enabled = enabled;
    }

    /** A short human description: the command line or URL. */
    public String target() {
        if (type == Type.STDIO) {
            StringBuilder sb = new StringBuilder();
            for (String part : command) {
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(part);
            }
            return sb.toString();
        }
        return url;
    }

    /** Parses a config file. Throws IllegalArgumentException with a readable message. */
    public static List<McpServerConfig> parseFile(String json) {
        List<McpServerConfig> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) {
            return out;
        }
        JsonElement root;
        try {
            root = JsonParser.parseString(json);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("mcp.json is not valid JSON: " + e.getMessage());
        }
        if (!root.isJsonObject()) {
            throw new IllegalArgumentException("mcp.json must be a JSON object");
        }
        JsonObject obj = root.getAsJsonObject();
        JsonObject servers = null;
        if (obj.has("mcpServers") && obj.get("mcpServers").isJsonObject()) {
            servers = obj.getAsJsonObject("mcpServers");
        } else if (obj.has("mcp") && obj.get("mcp").isJsonObject()) {
            servers = obj.getAsJsonObject("mcp");
        } else if (obj.has("servers") && obj.get("servers").isJsonObject()) {
            servers = obj.getAsJsonObject("servers");
        }
        if (servers == null) {
            throw new IllegalArgumentException("mcp.json needs an \"mcpServers\" object");
        }
        for (Map.Entry<String, JsonElement> e : servers.entrySet()) {
            if (!e.getValue().isJsonObject()) {
                throw new IllegalArgumentException("server \"" + e.getKey() + "\" must be an object");
            }
            out.add(parseServer(e.getKey(), e.getValue().getAsJsonObject()));
        }
        return out;
    }

    public static McpServerConfig parseServer(String name, JsonObject s) {
        String typeName = str(s, "type", "").toLowerCase(java.util.Locale.ROOT);
        String url = str(s, "url", null);
        if (url == null) {
            url = str(s, "serverUrl", null);
        }
        Type type;
        if (typeName.equals("sse")) {
            type = Type.SSE;
        } else if (typeName.equals("http") || typeName.equals("streamable-http") || typeName.equals("streamablehttp")
                || typeName.equals("remote")) {
            type = Type.HTTP;
        } else if (typeName.equals("stdio") || typeName.equals("local")) {
            type = Type.STDIO;
        } else {
            type = url != null ? (url.replaceAll("/+$", "").endsWith("/sse") ? Type.SSE : Type.HTTP) : Type.STDIO;
        }
        List<String> command = new ArrayList<>();
        JsonElement cmd = s.get("command");
        if (cmd != null && cmd.isJsonArray()) {
            for (JsonElement part : cmd.getAsJsonArray()) {
                command.add(part.getAsString());
            }
        } else if (cmd != null && cmd.isJsonPrimitive()) {
            command.add(cmd.getAsString());
        }
        JsonElement args = s.get("args");
        if (args != null && args.isJsonArray()) {
            for (JsonElement part : ((JsonArray) args)) {
                command.add(part.getAsString());
            }
        }
        if (type == Type.STDIO && command.isEmpty()) {
            throw new IllegalArgumentException("server \"" + name + "\" needs a \"command\" or a \"url\"");
        }
        if (type != Type.STDIO && (url == null || url.isEmpty())) {
            throw new IllegalArgumentException("server \"" + name + "\" needs a \"url\"");
        }
        Map<String, String> env = map(s.has("env") ? s.get("env") : s.get("environment"));
        Map<String, String> headers = map(s.get("headers"));
        boolean enabled = !(s.has("disabled") && s.get("disabled").getAsBoolean())
                && !(s.has("enabled") && !s.get("enabled").getAsBoolean());
        return new McpServerConfig(name, type, command, env, url, headers, enabled);
    }

    private static String str(JsonObject o, String key, String def) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : def;
    }

    private static Map<String, String> map(JsonElement e) {
        Map<String, String> out = new LinkedHashMap<>();
        if (e != null && e.isJsonObject()) {
            for (Map.Entry<String, JsonElement> entry : e.getAsJsonObject().entrySet()) {
                out.put(entry.getKey(), entry.getValue().isJsonPrimitive() ? entry.getValue().getAsString() : entry.getValue().toString());
            }
        }
        return out;
    }
}
