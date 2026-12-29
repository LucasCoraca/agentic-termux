package com.termux.agent.core.claudecode;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.tool.ToolSpec;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Offers tools to Claude Code over MCP (JSON-RPC in HTTP POSTs) on this device only. Each run
 * gets an address ending in a token nobody else knows, which says whose tools are meant.
 */
public final class McpToolServer {

    /** What a tool call gives back. */
    public static final class Result {
        public final String text;
        /** Images the tool wants the model to see, as data: URLs. */
        public final List<String> images = new ArrayList<>();
        public boolean error;

        public Result(String text) {
            this.text = text == null ? "" : text;
        }
    }

    /** The tools behind the server. */
    public interface Handler {
        /** The tools of the run with this token, or null when there is no such run. */
        List<ToolSpec> tools(String token);

        Result call(String token, String name, JsonObject args, String callId) throws Exception;
    }

    private final Handler handler;
    private ServerSocket server;

    public McpToolServer(Handler handler) {
        this.handler = handler;
    }

    /** Starts listening if it is not already; returns the port, or -1. */
    public synchronized int start() {
        if (server != null && !server.isClosed()) {
            return server.getLocalPort();
        }
        try {
            final ServerSocket s = new ServerSocket(0, 50, InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
            server = s;
            Thread accept = new Thread(() -> {
                while (!s.isClosed()) {
                    try {
                        final Socket client = s.accept();
                        Thread t = new Thread(() -> serve(client), "mcp-tools");
                        t.setDaemon(true);
                        t.start();
                    } catch (IOException e) {
                        break;
                    }
                }
            }, "mcp-tools-accept");
            accept.setDaemon(true);
            accept.start();
            return s.getLocalPort();
        } catch (IOException e) {
            return -1;
        }
    }

    public synchronized void stop() {
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) {
            }
            server = null;
        }
    }

    /** The address to give Claude Code for a run. */
    public String url(String token) {
        return "http://127.0.0.1:" + start() + "/mcp/" + token;
    }

    private void serve(Socket client) {
        try {
            client.setSoTimeout(60_000);
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();
            // One connection may carry several requests.
            while (true) {
                String head = readHead(in);
                if (head == null) {
                    return;
                }
                String[] lines = head.split("\r\n");
                String[] first = lines[0].split(" ");
                int length = 0;
                for (String line : lines) {
                    int colon = line.indexOf(':');
                    if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase("content-length")) {
                        length = Integer.parseInt(line.substring(colon + 1).trim());
                    }
                }
                byte[] body = new byte[Math.max(0, Math.min(length, 32 * 1024 * 1024))];
                for (int read = 0; read < body.length; ) {
                    int n = in.read(body, read, body.length - read);
                    if (n < 0) {
                        return;
                    }
                    read += n;
                }
                String path = first.length > 1 ? first[1] : "";
                String token = path.startsWith("/mcp/") ? path.substring(5).replaceAll("[?#].*", "") : "";
                if (first.length < 2 || !"POST".equals(first[0])) {
                    // No stream to open, nothing to delete: only requests are served.
                    respond(out, 405, "Method Not Allowed", "");
                    continue;
                }
                List<ToolSpec> tools = token.isEmpty() ? null : handler.tools(token);
                if (tools == null) {
                    respond(out, 404, "Not Found", "");
                    continue;
                }
                client.setSoTimeout(0); // A tool may wait for the user for a long time.
                String answer = answer(token, tools, new String(body, StandardCharsets.UTF_8));
                client.setSoTimeout(60_000);
                if (answer == null) {
                    respond(out, 202, "Accepted", "");
                } else {
                    respond(out, 200, "OK", answer);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // The other side went away.
        } finally {
            try {
                client.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        while (head.size() < 65536) {
            int b = in.read();
            if (b < 0) {
                return null;
            }
            head.write(b);
            matched = b == "\r\n\r\n".charAt(matched) ? matched + 1 : (b == '\r' ? 1 : 0);
            if (matched == 4) {
                return new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
            }
        }
        return null;
    }

    private static void respond(OutputStream out, int code, String reason, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        out.write(("HTTP/1.1 " + code + " " + reason + "\r\nContent-Type: application/json\r\nContent-Length: "
                + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    /** The answer to one JSON-RPC message, or null when it wants none (a notification). */
    String answer(String token, List<ToolSpec> tools, String body) {
        JsonObject request;
        try {
            request = JsonParser.parseString(body).getAsJsonObject();
        } catch (RuntimeException e) {
            return error(null, -32700, "Parse error");
        }
        JsonElement id = request.get("id");
        String method = request.has("method") && request.get("method").isJsonPrimitive() ? request.get("method").getAsString() : "";
        JsonObject params = request.has("params") && request.get("params").isJsonObject() ? request.getAsJsonObject("params") : new JsonObject();
        if (id == null || id.isJsonNull()) {
            return null;
        }
        JsonObject result = new JsonObject();
        switch (method) {
            case "initialize": {
                result.addProperty("protocolVersion", params.has("protocolVersion") && params.get("protocolVersion").isJsonPrimitive()
                        ? params.get("protocolVersion").getAsString() : "2025-03-26");
                JsonObject capabilities = new JsonObject();
                capabilities.add("tools", new JsonObject());
                result.add("capabilities", capabilities);
                JsonObject info = new JsonObject();
                info.addProperty("name", "agentic-termux");
                info.addProperty("version", "1");
                result.add("serverInfo", info);
                break;
            }
            case "ping":
                break;
            case "tools/list": {
                JsonArray list = new JsonArray();
                for (ToolSpec spec : tools) {
                    JsonObject tool = new JsonObject();
                    tool.addProperty("name", spec.name());
                    tool.addProperty("description", spec.description());
                    tool.add("inputSchema", spec.parameters());
                    list.add(tool);
                }
                result.add("tools", list);
                break;
            }
            case "tools/call": {
                String name = params.has("name") && params.get("name").isJsonPrimitive() ? params.get("name").getAsString() : "";
                JsonObject args = params.has("arguments") && params.get("arguments").isJsonObject()
                        ? params.getAsJsonObject("arguments") : new JsonObject();
                Result r;
                try {
                    r = handler.call(token, name, args, "mcp-" + id.getAsString());
                } catch (Exception e) {
                    r = new Result("Error: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
                    r.error = true;
                }
                JsonArray content = new JsonArray();
                JsonObject text = new JsonObject();
                text.addProperty("type", "text");
                text.addProperty("text", r.text);
                content.add(text);
                for (String url : r.images) {
                    int comma = url.indexOf(',');
                    if (url.startsWith("data:") && comma > 0 && url.substring(0, comma).endsWith(";base64")) {
                        JsonObject image = new JsonObject();
                        image.addProperty("type", "image");
                        image.addProperty("mimeType", url.substring(5, comma - 7));
                        image.addProperty("data", url.substring(comma + 1));
                        content.add(image);
                    }
                }
                result.add("content", content);
                result.addProperty("isError", r.error);
                break;
            }
            default:
                return error(id, -32601, "Method not found: " + method);
        }
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", id);
        response.add("result", result);
        return response.toString();
    }

    private static String error(JsonElement id, int code, String message) {
        JsonObject error = new JsonObject();
        error.addProperty("code", code);
        error.addProperty("message", message);
        JsonObject response = new JsonObject();
        response.addProperty("jsonrpc", "2.0");
        response.add("id", id == null ? com.google.gson.JsonNull.INSTANCE : id);
        response.add("error", error);
        return response.toString();
    }
}
