package com.termux.agent.core.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/** A JSON-RPC client for one MCP server: handshake, tool listing and tool calls. */
public final class McpClient implements Closeable {

    public static final String PROTOCOL_VERSION = "2025-06-18";
    private static final int MAX_RESULT_CHARS = 60_000;

    /** A tool advertised by the server. */
    public static final class ToolInfo {
        public final String name;
        public final String description;
        public final JsonObject inputSchema;

        ToolInfo(String name, String description, JsonObject inputSchema) {
            this.name = name;
            this.description = description;
            this.inputSchema = inputSchema;
        }
    }

    private static final class Pending {
        JsonObject response;
        String failure;

        synchronized void complete(JsonObject r, String f) {
            response = r;
            failure = f;
            notifyAll();
        }

        synchronized boolean done() {
            return response != null || failure != null;
        }
    }

    private final String name;
    private final McpTransport transport;
    private final AtomicLong nextId = new AtomicLong(1);
    private final Map<Long, Pending> pending = new ConcurrentHashMap<>();
    private volatile boolean connected;
    private volatile String closedReason;
    private volatile boolean toolsChanged;
    private String serverName = "";
    private String serverVersion = "";
    private String instructions = "";

    public McpClient(String name, McpTransport transport) {
        this.name = name;
        this.transport = transport;
    }

    public String name() {
        return name;
    }

    public boolean isConnected() {
        return connected && closedReason == null;
    }

    /** True after the server announced notifications/tools/list_changed. */
    public boolean toolsChanged() {
        return toolsChanged;
    }

    public String serverInfo() {
        return serverName + (serverVersion.isEmpty() ? "" : " " + serverVersion);
    }

    /** Usage notes the server sent in its initialize result (may be empty). */
    public String instructions() {
        return instructions;
    }

    public void connect(long timeoutMs) throws IOException {
        transport.start(new McpTransport.Receiver() {
            @Override
            public void onMessage(JsonObject message) {
                handle(message);
            }

            @Override
            public void onClosed(String reason) {
                closedReason = reason == null ? "closed" : reason;
                connected = false;
                for (Pending p : pending.values()) {
                    p.complete(null, closedReason);
                }
            }
        });
        JsonObject params = new JsonObject();
        params.addProperty("protocolVersion", PROTOCOL_VERSION);
        params.add("capabilities", new JsonObject());
        JsonObject client = new JsonObject();
        client.addProperty("name", "agentic-termux");
        client.addProperty("version", "0.1.0");
        params.add("clientInfo", client);
        JsonObject result = request("initialize", params, timeoutMs, null);
        if (result.has("protocolVersion") && transport instanceof HttpTransport) {
            ((HttpTransport) transport).setProtocolVersion(result.get("protocolVersion").getAsString());
        }
        if (result.has("serverInfo") && result.get("serverInfo").isJsonObject()) {
            JsonObject info = result.getAsJsonObject("serverInfo");
            serverName = info.has("name") ? info.get("name").getAsString() : "";
            serverVersion = info.has("version") ? info.get("version").getAsString() : "";
        }
        if (result.has("instructions") && result.get("instructions").isJsonPrimitive()) {
            instructions = result.get("instructions").getAsString();
        }
        JsonObject note = new JsonObject();
        note.addProperty("jsonrpc", "2.0");
        note.addProperty("method", "notifications/initialized");
        transport.send(note);
        connected = true;
    }

    public List<ToolInfo> listTools(long timeoutMs) throws IOException {
        toolsChanged = false;
        List<ToolInfo> tools = new ArrayList<>();
        String cursor = null;
        for (int page = 0; page < 20; page++) {
            JsonObject params = new JsonObject();
            if (cursor != null) {
                params.addProperty("cursor", cursor);
            }
            JsonObject result = request("tools/list", params, timeoutMs, null);
            JsonElement list = result.get("tools");
            if (list != null && list.isJsonArray()) {
                for (JsonElement e : (JsonArray) list) {
                    if (!e.isJsonObject()) {
                        continue;
                    }
                    JsonObject t = e.getAsJsonObject();
                    if (!t.has("name")) {
                        continue;
                    }
                    String description = t.has("description") && t.get("description").isJsonPrimitive()
                            ? t.get("description").getAsString() : "";
                    if (description.isEmpty() && t.has("title") && t.get("title").isJsonPrimitive()) {
                        description = t.get("title").getAsString();
                    }
                    JsonObject schema = t.has("inputSchema") && t.get("inputSchema").isJsonObject()
                            ? t.getAsJsonObject("inputSchema") : new JsonObject();
                    tools.add(new ToolInfo(t.get("name").getAsString(), description, schema));
                }
            }
            JsonElement next = result.get("nextCursor");
            if (next == null || !next.isJsonPrimitive() || next.getAsString().isEmpty()) {
                break;
            }
            cursor = next.getAsString();
        }
        return tools;
    }

    /** Calls a tool and renders its content blocks as text. Tool-level errors start with "Error:". */
    public String callTool(String tool, JsonObject args, long timeoutMs, BooleanSupplier abort) throws IOException {
        return callTool(tool, args, timeoutMs, abort, null);
    }

    /** Like {@link #callTool(String, JsonObject, long, BooleanSupplier)}; images go to {@code images} as data: URLs. */
    public String callTool(String tool, JsonObject args, long timeoutMs, BooleanSupplier abort,
                           java.util.function.Consumer<String> images) throws IOException {
        JsonObject params = new JsonObject();
        params.addProperty("name", tool);
        params.add("arguments", args == null ? new JsonObject() : args);
        JsonObject result = request("tools/call", params, timeoutMs, abort);
        return renderResult(result, images);
    }

    static String renderResult(JsonObject result) {
        return renderResult(result, null);
    }

    static String renderResult(JsonObject result, java.util.function.Consumer<String> images) {
        StringBuilder sb = new StringBuilder();
        JsonElement content = result.get("content");
        if (content != null && content.isJsonArray()) {
            for (JsonElement e : (JsonArray) content) {
                if (!e.isJsonObject()) {
                    continue;
                }
                JsonObject block = e.getAsJsonObject();
                String type = block.has("type") ? block.get("type").getAsString() : "";
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                switch (type) {
                    case "text":
                        sb.append(block.has("text") ? block.get("text").getAsString() : "");
                        break;
                    case "image":
                        if (images != null && block.has("data") && block.get("data").isJsonPrimitive()) {
                            String mime = block.has("mimeType") ? block.get("mimeType").getAsString() : "image/png";
                            images.accept("data:" + mime + ";base64," + block.get("data").getAsString());
                            sb.append("[image attached]");
                            break;
                        }
                        // fall through
                    case "audio":
                        sb.append('[').append(type).append(' ')
                                .append(block.has("mimeType") ? block.get("mimeType").getAsString() : "")
                                .append(" omitted]");
                        break;
                    case "resource": {
                        JsonObject res = block.has("resource") && block.get("resource").isJsonObject()
                                ? block.getAsJsonObject("resource") : new JsonObject();
                        if (res.has("text")) {
                            sb.append(res.get("text").getAsString());
                        } else {
                            sb.append("[resource ").append(res.has("uri") ? res.get("uri").getAsString() : "").append(']');
                        }
                        break;
                    }
                    case "resource_link":
                        sb.append("[resource ").append(block.has("uri") ? block.get("uri").getAsString() : "")
                                .append(block.has("name") ? " " + block.get("name").getAsString() : "").append(']');
                        break;
                    default:
                        sb.append(block.toString());
                        break;
                }
            }
        }
        if (sb.length() == 0 && result.has("structuredContent")) {
            sb.append(result.get("structuredContent").toString());
        }
        String text = sb.toString();
        if (text.length() > MAX_RESULT_CHARS) {
            text = text.substring(0, MAX_RESULT_CHARS) + "\n… (output truncated, " + text.length() + " chars total)";
        }
        boolean isError = result.has("isError") && result.get("isError").isJsonPrimitive() && result.get("isError").getAsBoolean();
        if (isError) {
            return "Error: " + (text.isEmpty() ? "the tool reported an error" : text);
        }
        return text.isEmpty() ? "(no output)" : text;
    }

    private JsonObject request(String method, JsonObject params, long timeoutMs, BooleanSupplier abort) throws IOException {
        if (closedReason != null) {
            throw new IOException(describe(closedReason));
        }
        long id = nextId.getAndIncrement();
        JsonObject msg = new JsonObject();
        msg.addProperty("jsonrpc", "2.0");
        msg.addProperty("id", id);
        msg.addProperty("method", method);
        msg.add("params", params);
        Pending p = new Pending();
        pending.put(id, p);
        try {
            transport.send(msg);
            long deadline = System.currentTimeMillis() + timeoutMs;
            synchronized (p) {
                while (!p.done()) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) {
                        cancel(id, "timeout");
                        throw new IOException(method + " timed out after " + timeoutMs / 1000 + "s");
                    }
                    if (abort != null && abort.getAsBoolean()) {
                        cancel(id, "cancelled by user");
                        throw new IOException("cancelled");
                    }
                    try {
                        p.wait(Math.min(left, 250));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        cancel(id, "interrupted");
                        throw new IOException("interrupted");
                    }
                }
            }
            if (p.failure != null) {
                throw new IOException(describe(p.failure));
            }
            JsonObject response = p.response;
            if (response.has("error") && response.get("error").isJsonObject()) {
                JsonObject err = response.getAsJsonObject("error");
                throw new IOException((err.has("message") ? err.get("message").getAsString() : err.toString()));
            }
            JsonElement result = response.get("result");
            return result != null && result.isJsonObject() ? result.getAsJsonObject() : new JsonObject();
        } finally {
            pending.remove(id);
        }
    }

    private String describe(String reason) {
        String extra = transport.diagnostics();
        return extra == null || extra.isEmpty() ? reason : reason + ": " + extra;
    }

    private void cancel(long id, String reason) {
        try {
            JsonObject params = new JsonObject();
            params.addProperty("requestId", id);
            params.addProperty("reason", reason);
            JsonObject note = new JsonObject();
            note.addProperty("jsonrpc", "2.0");
            note.addProperty("method", "notifications/cancelled");
            note.add("params", params);
            transport.send(note);
        } catch (IOException ignored) {
        }
    }

    private void handle(JsonObject message) {
        JsonElement id = message.get("id");
        if (message.has("method")) {
            String method = message.get("method").getAsString();
            if (id == null || id.isJsonNull()) {
                if ("notifications/tools/list_changed".equals(method)) {
                    toolsChanged = true;
                }
                return;
            }
            // A request from the server. We support ping; everything else is "not supported".
            JsonObject reply = new JsonObject();
            reply.addProperty("jsonrpc", "2.0");
            reply.add("id", id);
            if ("ping".equals(method)) {
                reply.add("result", new JsonObject());
            } else if ("roots/list".equals(method)) {
                JsonObject roots = new JsonObject();
                roots.add("roots", new JsonArray());
                reply.add("result", roots);
            } else {
                JsonObject err = new JsonObject();
                err.addProperty("code", -32601);
                err.addProperty("message", "Method not supported by client: " + method);
                reply.add("error", err);
            }
            try {
                transport.send(reply);
            } catch (IOException ignored) {
            }
            return;
        }
        if (id == null || !id.isJsonPrimitive()) {
            return;
        }
        long key;
        try {
            key = id.getAsLong();
        } catch (RuntimeException e) {
            return;
        }
        Pending p = pending.get(key);
        if (p != null) {
            p.complete(message, null);
        }
    }

    @Override
    public void close() {
        connected = false;
        if (closedReason == null) {
            closedReason = "closed";
        }
        transport.close();
        for (Pending p : pending.values()) {
            p.complete(null, "closed");
        }
    }
}
