package com.termux.agent.core.claudecode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.termux.agent.core.AgentListener;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

class ClaudeCodeEngineTest {

    private static final String[] RUN = {
            "{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"11111111-2222-3333-4444-555555555555\",\"tools\":[\"Bash\"]}",
            "{\"type\":\"stream_event\",\"event\":{\"type\":\"message_start\"},\"parent_tool_use_id\":null}",
            "{\"type\":\"stream_event\",\"event\":{\"type\":\"content_block_start\",\"content_block\":{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"Bash\"}},\"parent_tool_use_id\":null}",
            "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"tool_use\",\"id\":\"t1\",\"name\":\"Bash\",\"input\":{\"command\":\"echo hi\"}}]},\"parent_tool_use_id\":null}",
            "{\"type\":\"user\",\"message\":{\"content\":[{\"type\":\"tool_result\",\"tool_use_id\":\"t1\",\"content\":[{\"type\":\"text\",\"text\":\"hi\"}]}]},\"parent_tool_use_id\":null}",
            "{\"type\":\"stream_event\",\"event\":{\"type\":\"message_start\"},\"parent_tool_use_id\":null}",
            "{\"type\":\"stream_event\",\"event\":{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"It said \"}},\"parent_tool_use_id\":null}",
            "{\"type\":\"stream_event\",\"event\":{\"type\":\"content_block_delta\",\"delta\":{\"type\":\"text_delta\",\"text\":\"hi.\"}},\"parent_tool_use_id\":null}",
            "{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"It said hi.\"}]},\"parent_tool_use_id\":null}",
            "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"It said hi.\",\"session_id\":\"11111111-2222-3333-4444-555555555555\"}",
    };

    private static final class Seen implements AgentListener {
        final List<String> events = new ArrayList<>();

        @Override
        public void onUserMessage(String prompt) {
            events.add("user:" + prompt);
        }

        @Override
        public void onAssistantTextDelta(String delta) {
            events.add("text:" + delta);
        }

        @Override
        public void onToolCallStart(String id, String name) {
            events.add("start:" + id + ":" + name);
        }

        @Override
        public void onToolCallArgsComplete(String id, String toolName, String args) {
            events.add("args:" + id + ":" + args);
        }

        @Override
        public void onToolResult(String toolCallId, String toolName, String result) {
            events.add("result:" + toolName + ":" + result);
        }

        @Override
        public void onComplete(String finalContent) {
            events.add("done:" + finalContent);
        }
    }

    @Test
    void eventsBecomeListenerCalls() {
        Seen seen = new Seen();
        ClaudeCodeEngine.Parser parser = new ClaudeCodeEngine.Parser(seen);
        for (String line : RUN) {
            assertTrue(parser.feed(line));
        }
        assertFalse(parser.feed("npm warn something"));
        assertEquals("11111111-2222-3333-4444-555555555555", parser.sessionId);
        assertTrue(parser.finished);
        assertEquals("It said hi.", parser.finalText());
        // The tool is announced once, and text that was streamed is not repeated when it arrives whole.
        assertEquals(java.util.Arrays.asList("start:t1:Bash", "args:t1:{\"command\":\"echo hi\"}", "result:Bash:hi",
                "text:It said ", "text:hi."), seen.events);
    }

    @Test
    void textWithoutPartialEventsIsStillShown() {
        Seen seen = new Seen();
        ClaudeCodeEngine.Parser parser = new ClaudeCodeEngine.Parser(seen);
        parser.feed("{\"type\":\"assistant\",\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"Whole.\"}]}}");
        assertEquals(java.util.Collections.singletonList("text:Whole."), seen.events);
        assertEquals("Whole.", parser.finalText());
    }

    @Test
    void whatASubAgentDoesIsNotShown() {
        Seen seen = new Seen();
        ClaudeCodeEngine.Parser parser = new ClaudeCodeEngine.Parser(seen);
        parser.feed("{\"type\":\"assistant\",\"parent_tool_use_id\":\"t9\",\"message\":{\"content\":[{\"type\":\"text\",\"text\":\"inner\"}]}}");
        assertTrue(seen.events.isEmpty());
    }

    @Test
    void commandLine() {
        assertEquals("exec claude -p --output-format stream-json --verbose --include-partial-messages"
                + " --permission-mode default", ClaudeCodeEngine.command(null, false, false, ""));
        String c = ClaudeCodeEngine.command("11111111-2222-3333-4444-555555555555", true, true, "sonnet");
        assertTrue(c.contains("--permission-mode bypassPermissions"));
        assertTrue(c.contains("--resume 11111111-2222-3333-4444-555555555555"));
        assertTrue(c.contains("--append-system-prompt \"$AGENT_CLAUDE_SYSTEM\""));
        assertTrue(c.endsWith("--model sonnet"));
        // Nothing that is not a session id or a model name reaches the shell.
        assertFalse(ClaudeCodeEngine.command("x; rm -rf ~", false, false, "a b; c").contains(";"));
    }

    @Test
    void readsTheModelListClaudeCodeReports(@TempDir File dir) throws Exception {
        String answer = "{\"type\":\"control_response\",\"response\":{\"subtype\":\"success\",\"request_id\":\"models\","
                + "\"response\":{\"models\":[{\"value\":\"default\",\"displayName\":\"Default\"},"
                + "{\"value\":\"opus[1m]\"},{\"value\":\"haiku\"}]}}}";
        assertEquals(java.util.Arrays.asList("default", "opus[1m]", "haiku"), ClaudeCodeEngine.modelsIn(answer));
        assertEquals(null, ClaudeCodeEngine.modelsIn("{\"type\":\"system\",\"subtype\":\"init\"}"));
        // The request goes in on standard input, and the answer is read from what comes back.
        Map<String, String> env = fakeClaude(dir, "read line\ncase \"$line\" in *initialize*) cat <<'EOF'\n" + answer + "\nEOF\n;; esac\n");
        assertEquals(java.util.Arrays.asList("default", "opus[1m]", "haiku"), ClaudeCodeEngine.models("/bin/sh", env, 10_000));
        Map<String, String> none = new HashMap<>();
        none.put("PATH", dir.getAbsolutePath() + "/nothing");
        assertTrue(ClaudeCodeEngine.models("/bin/sh", none, 10_000).isEmpty());
    }

    @Test
    void hostToolsAreOfferedOverMcp() throws Exception {
        com.google.gson.JsonObject schema = com.google.gson.JsonParser.parseString(
                "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}}}").getAsJsonObject();
        List<com.termux.agent.core.tool.ToolSpec> specs = new ArrayList<>();
        specs.add(new com.termux.agent.core.tool.ToolSpec("echo", "Says it back.", schema));
        McpToolServer server = new McpToolServer(new McpToolServer.Handler() {
            @Override
            public List<com.termux.agent.core.tool.ToolSpec> tools(String token) {
                return "secret-token".equals(token) ? specs : null;
            }

            @Override
            public McpToolServer.Result call(String token, String name, com.google.gson.JsonObject args, String callId) {
                McpToolServer.Result r = new McpToolServer.Result(name + ":" + args.get("text").getAsString());
                r.images.add("data:image/png;base64,AAAA");
                return r;
            }
        });
        try {
            String url = server.url("secret-token");
            assertTrue(post(url, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\"}}")
                    .contains("\"protocolVersion\":\"2025-06-18\""));
            assertEquals("202", post(url, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"));
            assertTrue(post(url, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}").contains("\"name\":\"echo\""));
            String called = post(url, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"echo\",\"arguments\":{\"text\":\"hi\"}}}");
            assertTrue(called.contains("\"text\":\"echo:hi\""), called);
            assertTrue(called.contains("\"mimeType\":\"image/png\""), called);
            // Without the run's token there is nothing here.
            assertEquals("404", post(url.replace("secret-token", "guess"), "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\"}"));
        } finally {
            server.stop();
        }
        String c = ClaudeCodeEngine.command(null, false, false, "", true);
        assertTrue(c.contains("--mcp-config \"$AGENT_CLAUDE_MCP\" --allowedTools mcp__phone --permission-prompt-tool mcp__phone__approve"), c);
        assertFalse(ClaudeCodeEngine.command(null, true, false, "", true).contains("--permission-prompt-tool"));
    }

    private static String post(String url, String body) throws IOException {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.getOutputStream().write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if (c.getResponseCode() != 200) {
            return String.valueOf(c.getResponseCode());
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        try (java.io.InputStream in = c.getInputStream()) {
            for (int n; (n = in.read(buffer)) >= 0; ) {
                out.write(buffer, 0, n);
            }
        }
        return new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static Map<String, String> fakeClaude(File dir, String script) throws IOException {
        File bin = new File(dir, "claude");
        try (FileWriter w = new FileWriter(bin)) {
            w.write("#!/bin/sh\n" + script);
        }
        assertTrue(bin.setExecutable(true));
        Map<String, String> env = new HashMap<>();
        env.put("PATH", dir.getAbsolutePath() + ":/usr/bin:/bin");
        return env;
    }

    @Test
    void runsTheCommandAndReadsItsAnswer(@TempDir File dir) throws Exception {
        StringBuilder script = new StringBuilder("cat > \"$0.stdin\"\necho \"$@\" > \"$0.args\"\n");
        for (String line : RUN) {
            script.append("cat <<'EOF'\n").append(line).append("\nEOF\n");
        }
        Map<String, String> env = fakeClaude(dir, script.toString());
        Seen seen = new Seen();
        ClaudeCodeEngine.Result result = new ClaudeCodeEngine("/bin/sh", env, dir.getAbsolutePath())
                .run("say hi", null, false, "be brief", "", seen);
        assertEquals("11111111-2222-3333-4444-555555555555", result.sessionId);
        assertEquals("It said hi.", result.text);
        assertEquals("done:It said hi.", seen.events.get(seen.events.size() - 1));
        assertEquals("say hi", new String(java.nio.file.Files.readAllBytes(new File(dir, "claude.stdin").toPath())));
        assertTrue(new String(java.nio.file.Files.readAllBytes(new File(dir, "claude.args").toPath()))
                .contains("--append-system-prompt be brief"));
    }

    @Test
    void theResultEndsTheTurnEvenIfSomethingKeepsThePipeOpen(@TempDir File dir) throws Exception {
        Map<String, String> env = fakeClaude(dir, "cat >/dev/null\ncat <<'EOF'\n" + RUN[RUN.length - 1] + "\nEOF\nsleep 30\n");
        long start = System.currentTimeMillis();
        ClaudeCodeEngine.Result result = new ClaudeCodeEngine("/bin/sh", env, null).run("hi", null, false, "", "", new Seen());
        assertEquals("It said hi.", result.text);
        assertTrue(System.currentTimeMillis() - start < 15_000);
    }

    @Test
    void linesSurviveAReadThatFailsOnce() {
        byte[] data = "one\ntwo\nlast".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.io.InputStream flaky = new java.io.InputStream() {
            int at;
            boolean failed;

            @Override
            public int read() throws IOException {
                if (at == 5 && !failed) {
                    failed = true;
                    throw new IOException("read interrupted by close() on another thread");
                }
                return at < data.length ? data[at++] : -1;
            }
        };
        ClaudeCodeEngine.Lines lines = new ClaudeCodeEngine.Lines(flaky);
        assertEquals("one", lines.next());
        assertEquals("two", lines.next());
        assertEquals("last", lines.next());
        assertEquals(null, lines.next());
    }

    @Test
    void sayWhenItIsNotInstalledOrFails(@TempDir File dir) throws Exception {
        Map<String, String> none = new HashMap<>();
        none.put("PATH", dir.getAbsolutePath());
        IOException missing = assertThrows(IOException.class, () -> new ClaudeCodeEngine("/bin/sh", none, null)
                .run("hi", null, false, "", "", new Seen()));
        assertTrue(missing.getMessage().contains("not installed"), missing.getMessage());

        Map<String, String> env = fakeClaude(dir, "cat >/dev/null\necho 'Invalid API key · Please run /login' >&2\nexit 1\n");
        IOException failed = assertThrows(IOException.class, () -> new ClaudeCodeEngine("/bin/sh", env, null)
                .run("hi", null, false, "", "", new Seen()));
        assertTrue(failed.getMessage().contains("Please run /login"), failed.getMessage());

        Map<String, String> env2 = fakeClaude(dir, "cat >/dev/null\necho '{\"type\":\"result\",\"subtype\":\"error_max_turns\","
                + "\"is_error\":true,\"result\":\"\",\"session_id\":\"abcdefgh\"}'\n");
        IOException error = assertThrows(IOException.class, () -> new ClaudeCodeEngine("/bin/sh", env2, null)
                .run("hi", null, false, "", "", new Seen()));
        assertTrue(error.getMessage().contains("error_max_turns"), error.getMessage());
    }
}
