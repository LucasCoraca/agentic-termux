package com.termux.agent.core.mcp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolSpec;

import java.util.Locale;
import java.util.Map;

/** Exposes one MCP server tool to the agent as {@code mcp__<server>__<tool>}. */
public final class McpTool implements Tool {

    public static final String PREFIX = "mcp__";
    static final long CALL_TIMEOUT_MS = 10 * 60 * 1000L;

    private final McpClient client;
    private final String remoteName;
    private final ToolSpec spec;

    public McpTool(McpClient client, McpClient.ToolInfo info) {
        this.client = client;
        this.remoteName = info.name;
        String description = info.description == null ? "" : info.description.trim();
        if (description.length() > 1024) {
            description = description.substring(0, 1024) + "…";
        }
        this.spec = new ToolSpec(toolName(client.name(), info.name),
                "[MCP server \"" + client.name() + "\"] " + description,
                cleanSchema(info.inputSchema));
    }

    /** OpenAI-compatible function name: ^[a-zA-Z0-9_-]{1,64}$. */
    public static String toolName(String server, String tool) {
        String name = PREFIX + sanitize(server) + "__" + sanitize(tool);
        if (name.length() > 64) {
            String hash = Integer.toHexString((server + "/" + tool).hashCode() & 0xfffffff);
            name = name.substring(0, 63 - hash.length()) + "_" + hash;
        }
        return name;
    }

    /** "server name" for an mcp__ tool name, or null. */
    public static String serverOf(String toolName) {
        if (toolName == null || !toolName.startsWith(PREFIX)) {
            return null;
        }
        int end = toolName.indexOf("__", PREFIX.length());
        return end < 0 ? null : toolName.substring(PREFIX.length(), end);
    }

    static String sanitize(String s) {
        String out = s.replaceAll("[^A-Za-z0-9_-]", "_");
        return out.isEmpty() ? "_" : out;
    }

    static JsonObject cleanSchema(JsonObject schema) {
        JsonObject copy = schema == null ? new JsonObject() : schema.deepCopy();
        copy.remove("$schema");
        if (!copy.has("type")) {
            copy.addProperty("type", "object");
        }
        if ("object".equals(copy.get("type").isJsonPrimitive() ? copy.get("type").getAsString().toLowerCase(Locale.ROOT) : "")
                && !copy.has("properties")) {
            copy.add("properties", new JsonObject());
        }
        return copy;
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    public String remoteName() {
        return remoteName;
    }

    public McpClient client() {
        return client;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        if (!client.isConnected()) {
            return "Error: MCP server \"" + client.name() + "\" is not connected.";
        }
        JsonObject clean = new JsonObject();
        if (args != null) {
            for (Map.Entry<String, JsonElement> e : args.entrySet()) {
                if (!e.getValue().isJsonNull()) {
                    clean.add(e.getKey(), e.getValue());
                }
            }
        }
        try {
            return client.callTool(remoteName, clean, CALL_TIMEOUT_MS, context == null ? null : context.abort(),
                    context != null && context.vision() ? context::attachImage : null);
        } catch (java.io.IOException e) {
            return "Error: MCP call to " + client.name() + "/" + remoteName + " failed: " + e.getMessage();
        }
    }
}
