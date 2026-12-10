package com.termux.agent.core.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import com.termux.agent.core.tool.ToolRegistry;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class McpClientTest {

    private static List<String> fakeServerCommand() {
        String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        return Arrays.asList(java, "-cp", System.getProperty("java.class.path"), FakeMcpServer.class.getName());
    }

    @Test
    void stdioHandshakeListAndCall() throws Exception {
        McpClient client = new McpClient("fake", new StdioTransport(fakeServerCommand(), null, null));
        try {
            client.connect(20_000);
            assertTrue(client.isConnected());
            assertEquals("fake 1.0", client.serverInfo());
            assertEquals("Use echo to repeat things.", client.instructions());
            List<McpClient.ToolInfo> tools = client.listTools(10_000);
            assertEquals(2, tools.size());
            JsonObject args = new JsonObject();
            args.addProperty("text", "hi");
            assertEquals("echo: hi", client.callTool("echo", args, 10_000, null));
            assertEquals("Error: boom", client.callTool("fail", args, 10_000, null));
            assertEquals("Error: boom", client.callTool("nope", args, 10_000, null));
        } finally {
            client.close();
        }
    }

    @Test
    void hubRegistersPrefixedTools() {
        McpHub hub = new McpHub(c -> new StdioTransport(c.command, null, null));
        McpServerConfig config = new McpServerConfig("my server", McpServerConfig.Type.STDIO, fakeServerCommand(),
                null, null, null, true);
        hub.sync(Collections.singletonList(config), 20_000);
        try {
            ToolRegistry registry = new ToolRegistry();
            assertEquals(2, hub.registerTools(registry));
            McpTool echo = (McpTool) registry.get("mcp__my_server__echo");
            assertNotNull(echo);
            assertFalse(echo.spec().parameters().has("$schema"));
            assertEquals("my_server", McpTool.serverOf(echo.spec().name()));
            assertEquals(McpHub.State.CONNECTED, hub.statuses().get(0).state);
            assertTrue(hub.instructions().contains("Use echo"));
        } finally {
            hub.closeAll();
        }
    }

    @Test
    void hubReportsFailures() {
        McpHub hub = new McpHub(c -> new StdioTransport(c.command, null, null));
        hub.sync(Collections.singletonList(new McpServerConfig("bad", McpServerConfig.Type.STDIO,
                Collections.singletonList("/nonexistent/binary"), null, null, null, true)), 5_000);
        McpHub.Status status = hub.statuses().get(0);
        assertEquals(McpHub.State.FAILED, status.state);
        assertFalse(status.detail.isEmpty());
        hub.closeAll();
    }

    @Test
    void streamableHttpWithSseReplyAndSession() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final String[] seenSession = new String[1];
        server.createContext("/mcp", exchange -> {
            String body = read(exchange.getRequestBody());
            JsonObject msg = JsonParser.parseString(body).getAsJsonObject();
            if (!msg.has("id")) {
                exchange.sendResponseHeaders(202, -1);
                exchange.close();
                return;
            }
            String method = msg.get("method").getAsString();
            if (!"initialize".equals(method)) {
                seenSession[0] = exchange.getRequestHeaders().getFirst("Mcp-Session-Id");
            }
            JsonObject reply = FakeMcpServer.handle(msg);
            if ("tools/call".equals(method)) {
                // Reply as an SSE stream with a progress notification first.
                exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                String events = "event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}\n\n"
                        + "event: message\ndata: " + reply + "\n\n";
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(events.getBytes(StandardCharsets.UTF_8));
                }
                return;
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            if ("initialize".equals(method)) {
                exchange.getResponseHeaders().add("Mcp-Session-Id", "sess-42");
            }
            byte[] bytes = reply.toString().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        OkHttpClient http = new OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        McpClient client = new McpClient("web", new HttpTransport(http, url, Collections.<String, String>emptyMap(), false));
        try {
            client.connect(10_000);
            assertEquals(2, client.listTools(10_000).size());
            JsonObject args = new JsonObject();
            args.addProperty("text", "über");
            assertEquals("echo: über", client.callTool("echo", args, 10_000, null));
            assertEquals("sess-42", seenSession[0]);
        } finally {
            client.close();
            server.stop(0);
        }
    }

    @Test
    void httpErrorsBecomeExceptions() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            read(exchange.getRequestBody());
            byte[] bytes = "unauthorized".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(401, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        McpClient client = new McpClient("web", new HttpTransport(new OkHttpClient(), url,
                Collections.<String, String>emptyMap(), false));
        try {
            IOException e = assertThrows(IOException.class, () -> client.connect(10_000));
            assertTrue(e.getMessage().contains("401"), e.getMessage());
        } finally {
            client.close();
            server.stop(0);
        }
    }

    @Test
    void parsesConfigFormats() {
        List<McpServerConfig> list = McpServerConfig.parseFile("{\"mcpServers\":{"
                + "\"fs\":{\"command\":\"npx\",\"args\":[\"-y\",\"pkg\"],\"env\":{\"A\":\"1\"}},"
                + "\"web\":{\"url\":\"https://x.test/mcp\",\"headers\":{\"Authorization\":\"Bearer t\"}},"
                + "\"old\":{\"url\":\"https://x.test/sse\"},"
                + "\"off\":{\"command\":\"x\",\"disabled\":true}}}");
        assertEquals(4, list.size());
        assertEquals(McpServerConfig.Type.STDIO, list.get(0).type);
        assertEquals(Arrays.asList("npx", "-y", "pkg"), list.get(0).command);
        assertEquals("1", list.get(0).env.get("A"));
        assertEquals(McpServerConfig.Type.HTTP, list.get(1).type);
        assertEquals("Bearer t", list.get(1).headers.get("Authorization"));
        assertEquals(McpServerConfig.Type.SSE, list.get(2).type);
        assertFalse(list.get(3).enabled);

        List<McpServerConfig> opencode = McpServerConfig.parseFile("{\"mcp\":{\"a\":{\"type\":\"local\",\"command\":[\"node\",\"s.js\"],\"enabled\":false},"
                + "\"b\":{\"type\":\"remote\",\"url\":\"https://y.test\"}}}");
        assertEquals(Arrays.asList("node", "s.js"), opencode.get(0).command);
        assertFalse(opencode.get(0).enabled);
        assertEquals(McpServerConfig.Type.HTTP, opencode.get(1).type);

        assertThrows(IllegalArgumentException.class, () -> McpServerConfig.parseFile("{\"mcpServers\":{\"x\":{}}}"));
        assertThrows(IllegalArgumentException.class, () -> McpServerConfig.parseFile("not json"));
        assertTrue(McpServerConfig.parseFile("  ").isEmpty());
    }

    @Test
    void longToolNamesStayValid() {
        String name = McpTool.toolName("a-really-long-server-name-for-testing", "and_an_even_longer_tool_name_that_goes_on");
        assertTrue(name.length() <= 64, name);
        assertTrue(name.matches("[A-Za-z0-9_-]+"), name);
    }

    private static String read(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) != -1) {
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    @Test
    public void imageContentGoesToTheModel() {
        com.google.gson.JsonObject result = com.google.gson.JsonParser.parseString(
                "{\"content\":[{\"type\":\"text\",\"text\":\"page\"},{\"type\":\"image\",\"mimeType\":\"image/png\",\"data\":\"AAA=\"}]}")
                .getAsJsonObject();
        java.util.List<String> images = new java.util.ArrayList<>();
        assertEquals("page\n[image attached]", McpClient.renderResult(result, images::add));
        assertEquals(java.util.Collections.singletonList("data:image/png;base64,AAA="), images);
        assertEquals("page\n[image image/png omitted]", McpClient.renderResult(result));
    }
}
