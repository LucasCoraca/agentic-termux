package com.termux.agent.core.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.ToolCall;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class OpenAiClientTest {

    private final Gson gson = new Gson();

    @Test
    void parsesStreamingTextAndToolCalls() throws Exception {
        StringBuilder sse = new StringBuilder();
        sse.append("data: ").append(gson.toJson(textChunk("Hel"))).append("\n\n");
        sse.append("data: ").append(gson.toJson(textChunk("lo"))).append("\n\n");
        sse.append("data: ").append(gson.toJson(toolCallChunk(0, "call_1", "shell", "{\"command\":"))).append("\n\n");
        sse.append("data: ").append(gson.toJson(toolCallChunk(0, null, null, "\"echo hi\"}"))).append("\n\n");
        sse.append("data: ").append(gson.toJson(finishChunk("tool_calls"))).append("\n\n");
        sse.append("data: [DONE]\n\n");

        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] bytes = sse.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            AgentConfig config = AgentConfig.builder()
                    .baseUrl("http://127.0.0.1:" + port + "/v1")
                    .apiKey("key")
                    .build();
            OkHttpClient httpClient = new OkHttpClient.Builder()
                    .readTimeout(5, TimeUnit.SECONDS)
                    .build();
            OpenAiClient client = new OpenAiClient(httpClient, config);
            LlmRequest request = new LlmRequest(
                    "model",
                    Collections.singletonList(Message.user("hi")),
                    Collections.emptyList(),
                    0.2,
                    "auto");
            StringBuilder text = new StringBuilder();
            List<String> toolStarts = new ArrayList<>();
            LlmResponse response = client.chat(request, new LlmStreamListener() {
                @Override
                public void onTextDelta(String delta) {
                    text.append(delta);
                }

                @Override
                public void onToolCallStart(String id, String name) {
                    toolStarts.add(name);
                }
            });
            assertEquals("Hello", response.content());
            assertEquals("Hello", text.toString());
            assertEquals(1, response.toolCalls().size());
            ToolCall call = response.toolCalls().get(0);
            assertEquals("call_1", call.id());
            assertEquals("shell", call.name());
            assertEquals("{\"command\":\"echo hi\"}", call.arguments());
            assertEquals("tool_calls", response.finishReason());
            assertEquals("shell", toolStarts.get(0));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sendsExtraBodyFields() throws Exception {
        StringBuilder sse = new StringBuilder();
        sse.append("data: ").append(gson.toJson(textChunk("ok"))).append("\n\n");
        sse.append("data: [DONE]\n\n");
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = exchange.getRequestBody().read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            requestBody.set(out.toString("UTF-8"));
            byte[] bytes = sse.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            JsonObject chatTemplate = new JsonObject();
            chatTemplate.addProperty("enable_thinking", false);
            JsonObject extraBody = new JsonObject();
            extraBody.add("chat_template_kwargs", chatTemplate);
            AgentConfig config = AgentConfig.builder()
                    .baseUrl("http://127.0.0.1:" + port + "/v1")
                    .extraBody(extraBody)
                    .build();
            OkHttpClient httpClient = new OkHttpClient.Builder()
                    .readTimeout(5, TimeUnit.SECONDS)
                    .build();
            OpenAiClient client = new OpenAiClient(httpClient, config);
            LlmRequest request = new LlmRequest(
                    "model",
                    Collections.singletonList(Message.user("hi")),
                    Collections.emptyList(),
                    0.2,
                    "auto",
                    extraBody);
            client.chat(request, new LlmStreamListener() {
            });
            assertTrue(requestBody.get().contains("chat_template_kwargs"));
            assertTrue(requestBody.get().contains("enable_thinking"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void streamsReasoningContent() throws Exception {
        StringBuilder sse = new StringBuilder();
        sse.append("data: ").append(gson.toJson(reasoningChunk("Let me "))).append("\n\n");
        sse.append("data: ").append(gson.toJson(reasoningChunk("think."))).append("\n\n");
        sse.append("data: ").append(gson.toJson(textChunk("Done"))).append("\n\n");
        sse.append("data: [DONE]\n\n");

        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] bytes = sse.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            AgentConfig config = AgentConfig.builder()
                    .baseUrl("http://127.0.0.1:" + port + "/v1")
                    .build();
            OkHttpClient httpClient = new OkHttpClient.Builder()
                    .readTimeout(5, TimeUnit.SECONDS)
                    .build();
            OpenAiClient client = new OpenAiClient(httpClient, config);
            LlmRequest request = new LlmRequest(
                    "model",
                    Collections.singletonList(Message.user("hi")),
                    Collections.emptyList(),
                    0.2,
                    "auto");
            StringBuilder reasoning = new StringBuilder();
            StringBuilder text = new StringBuilder();
            LlmResponse response = client.chat(request, new LlmStreamListener() {
                @Override
                public void onReasoningDelta(String delta) {
                    reasoning.append(delta);
                }

                @Override
                public void onTextDelta(String delta) {
                    text.append(delta);
                }
            });
            assertEquals("Let me think.", reasoning.toString());
            assertEquals("Done", text.toString());
            assertEquals("Done", response.content());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sendsOpencodeSessionHeader() throws Exception {
        String sse = "data: " + gson.toJson(textChunk("ok")) + "\n\ndata: [DONE]\n\n";
        AtomicReference<String> header = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            header.set(exchange.getRequestHeaders().getFirst("x-opencode-session"));
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            AgentConfig config = AgentConfig.builder()
                    .baseUrl("http://127.0.0.1:" + port + "/v1")
                    .build();
            OpenAiClient client = new OpenAiClient(new OkHttpClient(), config);
            LlmRequest request = new LlmRequest(
                    "model",
                    Collections.singletonList(Message.user("hi")),
                    Collections.emptyList(),
                    0.2,
                    "auto",
                    new JsonObject(),
                    "conv-123");
            client.chat(request, new LlmStreamListener() {});
            assertEquals("conv-123", header.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void omitsEmptyAssistantMessagesFromRequest() throws Exception {
        StringBuilder sse = new StringBuilder();
        sse.append("data: ").append(gson.toJson(textChunk("ok"))).append("\n\n");
        sse.append("data: [DONE]\n\n");
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = exchange.getRequestBody().read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            requestBody.set(out.toString("UTF-8"));
            byte[] bytes = sse.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            AgentConfig config = AgentConfig.builder()
                    .baseUrl("http://127.0.0.1:" + port + "/v1")
                    .build();
            OkHttpClient httpClient = new OkHttpClient.Builder()
                    .readTimeout(5, TimeUnit.SECONDS)
                    .build();
            OpenAiClient client = new OpenAiClient(httpClient, config);
            List<Message> messages = new ArrayList<>();
            messages.add(Message.user("hi"));
            messages.add(Message.assistant("", Collections.emptyList()));
            messages.add(Message.user("again"));
            LlmRequest request = new LlmRequest(
                    "model",
                    messages,
                    Collections.emptyList(),
                    0.2,
                    "auto");
            client.chat(request, new LlmStreamListener() {
            });
            JsonObject body = JsonParser.parseString(requestBody.get()).getAsJsonObject();
            JsonArray sent = body.getAsJsonArray("messages");
            assertEquals(2, sent.size());
            assertEquals("user", sent.get(0).getAsJsonObject().get("role").getAsString());
            assertEquals("user", sent.get(1).getAsJsonObject().get("role").getAsString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sendsContentForEmptyToolAndUserMessages() throws Exception {
        StringBuilder sse = new StringBuilder();
        sse.append("data: ").append(gson.toJson(textChunk("ok"))).append("\n\n");
        sse.append("data: [DONE]\n\n");
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = exchange.getRequestBody().read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            requestBody.set(out.toString("UTF-8"));
            byte[] bytes = sse.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            AgentConfig config = AgentConfig.builder()
                    .baseUrl("http://127.0.0.1:" + port + "/v1")
                    .build();
            OkHttpClient httpClient = new OkHttpClient.Builder()
                    .readTimeout(5, TimeUnit.SECONDS)
                    .build();
            OpenAiClient client = new OpenAiClient(httpClient, config);
            List<Message> messages = new ArrayList<>();
            messages.add(Message.user("hi"));
            messages.add(Message.assistant("", Collections.singletonList(
                    new com.termux.agent.core.message.ToolCall("c1", "browser", "{}"))));
            messages.add(Message.toolResult("c1", ""));
            messages.add(Message.user(""));
            client.chat(new LlmRequest("model", messages, Collections.emptyList(), 0.2, "auto"),
                    new LlmStreamListener() {
                    });
            JsonArray sent = JsonParser.parseString(requestBody.get()).getAsJsonObject().getAsJsonArray("messages");
            assertEquals(4, sent.size());
            assertEquals(false, sent.get(1).getAsJsonObject().has("content"));
            assertEquals("(no output)", sent.get(2).getAsJsonObject().get("content").getAsString());
            assertEquals("", sent.get(3).getAsJsonObject().get("content").getAsString());
        } finally {
            server.stop(0);
        }
    }

    private JsonObject reasoningChunk(String reasoning) {
        JsonObject delta = new JsonObject();
        delta.addProperty("reasoning_content", reasoning);
        return chunkWithDelta(delta);
    }

    private JsonObject textChunk(String content) {
        JsonObject delta = new JsonObject();
        delta.addProperty("content", content);
        return chunkWithDelta(delta);
    }

    private JsonObject toolCallChunk(int index, String id, String name, String args) {
        JsonObject delta = new JsonObject();
        JsonArray toolCalls = new JsonArray();
        JsonObject toolCall = new JsonObject();
        toolCall.addProperty("index", index);
        if (id != null) {
            toolCall.addProperty("id", id);
        }
        if (name != null || args != null) {
            JsonObject function = new JsonObject();
            if (name != null) {
                function.addProperty("name", name);
            }
            if (args != null) {
                function.addProperty("arguments", args);
            }
            toolCall.add("function", function);
        }
        toolCalls.add(toolCall);
        delta.add("tool_calls", toolCalls);
        return chunkWithDelta(delta);
    }

    private JsonObject finishChunk(String finishReason) {
        JsonObject delta = new JsonObject();
        JsonObject choice = new JsonObject();
        choice.add("delta", delta);
        choice.addProperty("finish_reason", finishReason);
        JsonArray choices = new JsonArray();
        choices.add(choice);
        JsonObject chunk = new JsonObject();
        chunk.add("choices", choices);
        return chunk;
    }

    private JsonObject chunkWithDelta(JsonObject delta) {
        JsonObject choice = new JsonObject();
        choice.add("delta", delta);
        JsonArray choices = new JsonArray();
        choices.add(choice);
        JsonObject chunk = new JsonObject();
        chunk.add("choices", choices);
        return chunk;
    }
}
