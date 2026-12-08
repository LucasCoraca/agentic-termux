package com.termux.agent.core.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class ContextWindowDetectorTest {

    private static JsonObject json(String s) {
        return JsonParser.parseString(s).getAsJsonObject();
    }

    private static ContextWindowDetector.Result detectWith(Map<String, String> routes, String model, boolean modelsDev) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/", exchange -> {
            String body = routes.get(exchange.getRequestURI().getPath());
            byte[] bytes = (body == null ? "not found" : body).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(body == null ? 404 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            OkHttpClient http = new OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build();
            return new ContextWindowDetector(http, modelsDev ? base + "/registry.json" : null)
                    .detect(base + "/v1", "key", model);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void llamaCppPropsPerSlot() throws Exception {
        ContextWindowDetector.Result r = detectWith(Map.of(
                "/props", "{\"default_generation_settings\":{\"n_ctx\":65536},\"total_slots\":2}",
                "/v1/models", "{\"data\":[{\"id\":\"m\",\"meta\":{\"n_ctx_train\":262144}}]}"), "m", false);
        assertEquals(32768, r.tokens);
        assertEquals("llama.cpp /props", r.source);
    }

    @Test
    void vllmMaxModelLen() throws Exception {
        ContextWindowDetector.Result r = detectWith(Map.of(
                "/v1/models", "{\"data\":[{\"id\":\"other\",\"max_model_len\":1},{\"id\":\"qwen\",\"max_model_len\":40960}]}"),
                "qwen", false);
        assertEquals(40960, r.tokens);
    }

    @Test
    void openRouterTopProviderAndPrefix() {
        assertEquals(200000, ContextWindowDetector.fromModelsList(json(
                "{\"data\":[{\"id\":\"anthropic/claude-x\",\"top_provider\":{\"context_length\":200000}}]}"),
                "claude-x"));
    }

    @Test
    void llamaCppTrainContextIsLastResort() {
        assertEquals(131072, ContextWindowDetector.fromModelsList(json(
                "{\"data\":[{\"id\":\"m\",\"meta\":{\"n_ctx_train\":131072}}]}"), "m"));
    }

    @Test
    void ollamaNumCtxBeatsModelInfo() {
        assertEquals(8192, ContextWindowDetector.ollamaShow(json(
                "{\"parameters\":\"temperature 0.7\\nnum_ctx 8192\",\"model_info\":{\"llama.context_length\":131072}}")));
        assertEquals(131072, ContextWindowDetector.ollamaShow(json(
                "{\"model_info\":{\"qwen2.context_length\":131072}}")));
    }

    @Test
    void modelsDevFallbackPrefersMatchingHost() throws Exception {
        ContextWindowDetector.Result r = detectWith(Map.of(
                "/v1/models", "{\"data\":[{\"id\":\"glm-5\"}]}",
                "/registry.json", "{\"a\":{\"api\":\"https://elsewhere.example/v1\",\"models\":{\"glm-5\":{\"limit\":{\"context\":1000}}}},"
                        + "\"b\":{\"api\":\"http://127.0.0.1/v1\",\"models\":{\"glm-5\":{\"limit\":{\"context\":204800}}}}}"),
                "glm-5", true);
        assertEquals(204800, r.tokens);
        assertEquals("models.dev", r.source);
    }

    @Test
    void nothingReported() throws Exception {
        assertNull(detectWith(Map.of("/v1/models", "{\"data\":[]}"), "m", false));
    }
}
