package com.termux.agent.core.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.message.Message;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class VisionTest {

    private static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    @Test
    void readsVisionFromModelMetadata() {
        // llama-swap / OpenRouter
        assertEquals(Boolean.TRUE, ContextWindowDetector.visionFromEntry(json(
                "{\"id\":\"q-vision\",\"architecture\":{\"input_modalities\":[\"text\",\"image\",\"video\"]}}")));
        assertEquals(Boolean.FALSE, ContextWindowDetector.visionFromEntry(json(
                "{\"id\":\"q\",\"architecture\":{\"input_modalities\":[\"text\"]},\"capabilities\":{\"function_calling\":true}}")));
        // models.dev / OpenCode
        assertEquals(Boolean.TRUE, ContextWindowDetector.visionFromEntry(json(
                "{\"id\":\"m\",\"modalities\":{\"input\":[\"text\",\"image\",\"pdf\"],\"output\":[\"text\"]}}")));
        assertEquals(Boolean.FALSE, ContextWindowDetector.visionFromEntry(json(
                "{\"id\":\"m\",\"modalities\":{\"input\":[\"text\"],\"output\":[\"text\"]}}")));
        // capabilities flag
        assertEquals(Boolean.TRUE, ContextWindowDetector.visionFromEntry(json(
                "{\"id\":\"m\",\"capabilities\":{\"vision\":true}}")));
        assertNull(ContextWindowDetector.visionFromEntry(json("{\"id\":\"m\"}")));
        // llama.cpp /props and Ollama /api/show
        assertEquals(Boolean.TRUE, ContextWindowDetector.visionFromProps(json("{\"modalities\":{\"vision\":true}}")));
        assertEquals(Boolean.FALSE, ContextWindowDetector.visionFromOllama(json("{\"capabilities\":[\"completion\",\"tools\"]}")));
        assertEquals(Boolean.TRUE, ContextWindowDetector.visionFromOllama(json("{\"capabilities\":[\"completion\",\"vision\"]}")));
    }

    @Test
    void guessesFromWellKnownNames() {
        assertEquals(Boolean.TRUE, ContextWindowDetector.visionFromName("Qwen2.5-VL-7B-Instruct"));
        assertEquals(Boolean.TRUE, ContextWindowDetector.visionFromName("openai/gpt-4o-mini"));
        assertEquals(Boolean.TRUE, ContextWindowDetector.visionFromName("glm-4.5v"));
        assertEquals(Boolean.TRUE, ContextWindowDetector.visionFromName("gemma3:12b"));
        assertNull(ContextWindowDetector.visionFromName("qwen4-35b-fast"));
        assertNull(ContextWindowDetector.visionFromName("deepseek-v4"));
    }

    @Test
    void sendsImagePartsOnlyWhenVisionIsOn() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (InputStream in = exchange.getRequestBody()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                body.set(new String(out.toByteArray(), StandardCharsets.UTF_8));
            }
            byte[] bytes = "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            OkHttpClient http = new OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build();
            Message msg = Message.user("what is this?", Collections.singletonList("data:image/jpeg;base64,AAAA"));
            LlmRequest request = new LlmRequest("m", Collections.singletonList(msg), Collections.emptyList(), 0.2, "auto");

            new OpenAiClient(http, AgentConfig.builder().baseUrl(base).vision(true).build())
                    .chat(request, new LlmStreamListener() {
                    });
            JsonArray parts = json(body.get()).getAsJsonArray("messages").get(0).getAsJsonObject().getAsJsonArray("content");
            assertEquals("text", parts.get(0).getAsJsonObject().get("type").getAsString());
            assertEquals("what is this?", parts.get(0).getAsJsonObject().get("text").getAsString());
            assertEquals("image_url", parts.get(1).getAsJsonObject().get("type").getAsString());
            assertEquals("data:image/jpeg;base64,AAAA",
                    parts.get(1).getAsJsonObject().getAsJsonObject("image_url").get("url").getAsString());

            new OpenAiClient(http, AgentConfig.builder().baseUrl(base).vision(false).build())
                    .chat(request, new LlmStreamListener() {
                    });
            String content = json(body.get()).getAsJsonArray("messages").get(0).getAsJsonObject().get("content").getAsString();
            assertTrue(content.startsWith("what is this?"));
            assertTrue(content.contains("no image input"));
        } finally {
            server.stop(0);
        }
    }
}
