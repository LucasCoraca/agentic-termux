package com.termux.agent.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.llm.LlmException;
import com.termux.agent.core.llm.LlmResponse;
import com.termux.agent.core.tool.ToolRegistry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class RetryTest {

    private static AgentConfig config(int retries) {
        return AgentConfig.builder().baseUrl("http://x/v1").model("m").maxRetries(retries).retryBaseDelayMs(1).build();
    }

    private static LlmResponse text(String s) {
        return new LlmResponse(s, Collections.emptyList(), "stop", 0, 0);
    }

    @Test
    void retriesTransientFailuresThenSucceeds() {
        FakeLlmClient llm = new FakeLlmClient()
                .fail(new LlmException("LLM request I/O error: connect refused", -1, 0, null))
                .fail(new LlmException("LLM request failed: HTTP 503 overloaded", 503, 0, null))
                .enqueue(text("hello"));
        List<Integer> attempts = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        String out = new AgentEngine(config(5), llm, new ToolRegistry(), null, null).run("hi", new AgentListener() {
            @Override
            public void onRetry(int attempt, int max, long delayMs, Throwable error) {
                attempts.add(attempt);
            }

            @Override
            public void onError(Throwable error) {
                errors.add(error);
            }
        });
        assertEquals("hello", out);
        assertEquals(List.of(1, 2), attempts);
        assertEquals(0, errors.size());
        assertEquals(3, llm.requests().size());
    }

    @Test
    void doesNotRetryClientErrors() {
        FakeLlmClient llm = new FakeLlmClient()
                .fail(new LlmException("LLM request failed: HTTP 401 bad key", 401, 0, null));
        List<Integer> attempts = new ArrayList<>();
        AgentEngine engine = new AgentEngine(config(5), llm, new ToolRegistry(), null, null);
        assertThrows(LlmException.class, () -> engine.run("hi", new AgentListener() {
            @Override
            public void onRetry(int attempt, int max, long delayMs, Throwable error) {
                attempts.add(attempt);
            }
        }));
        assertEquals(0, attempts.size());
        assertEquals(1, llm.requests().size());
    }

    @Test
    void givesUpAfterMaxRetries() {
        FakeLlmClient llm = new FakeLlmClient();
        for (int i = 0; i < 3; i++) {
            llm.fail(new LlmException("LLM request I/O error: timeout", -1, 0, null));
        }
        AgentEngine engine = new AgentEngine(config(2), llm, new ToolRegistry(), null, null);
        assertThrows(LlmException.class, () -> engine.run("hi", null));
        assertEquals(3, llm.requests().size());
    }

    @Test
    void backoffAndRetryAfter() {
        assertEquals(2000, AgentEngine.retryDelayMs(2000, 1, 0));
        assertEquals(16000, AgentEngine.retryDelayMs(2000, 4, 0));
        assertEquals(30000, AgentEngine.retryDelayMs(2000, 9, 0));
        assertEquals(45000, AgentEngine.retryDelayMs(2000, 1, 45000));
        assertEquals(120000, AgentEngine.retryDelayMs(2000, 1, 999000));
        assertEquals(7000, LlmException.parseRetryAfter("7"));
    }
}
