package com.termux.agent.core.llm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.message.Message;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;

class SpeedTest {

    private static LlmResponse stream(String[] events, long gapMs) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                for (String e : events) {
                    out.write(("data: " + e + "\n\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    try {
                        Thread.sleep(gapMs);
                    } catch (InterruptedException ignored) {
                    }
                }
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        try {
            OkHttpClient http = new OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build();
            AgentConfig config = AgentConfig.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1").build();
            LlmRequest request = new LlmRequest("m", Collections.singletonList(Message.user("hi")), Collections.emptyList(), 0.2, "auto");
            return new OpenAiClient(http, config).chat(request, new LlmStreamListener() {
            });
        } finally {
            server.stop(0);
        }
    }

    private static String text(String t) {
        return "{\"choices\":[{\"delta\":{\"content\":\"" + t + "\"}}]}";
    }

    @Test
    void usesLlamaCppTimingsWhenPresent() throws Exception {
        LlmResponse r = stream(new String[]{
                text("a"), text("b"),
                "{\"choices\":[],\"usage\":{\"completion_tokens\":2,\"prompt_tokens\":5},"
                        + "\"timings\":{\"predicted_n\":2,\"predicted_per_second\":70.5}}",
        }, 0);
        assertEquals(70.5, r.tokensPerSecond(), 1e-9);
        assertEquals(2, r.outputTokens());
    }

    @Test
    void measuresSpeedFromChunksOtherwise() throws Exception {
        // 6 chunks 50 ms apart: about 20 tokens/s.
        LlmResponse r = stream(new String[]{text("a"), text("b"), text("c"), text("d"), text("e"), text("f")}, 50);
        assertTrue(r.tokensPerSecond() > 10 && r.tokensPerSecond() < 25, "tok/s = " + r.tokensPerSecond());
    }
}
