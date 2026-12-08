package com.termux.agent.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.llm.LlmClient;
import com.termux.agent.core.llm.LlmRequest;
import com.termux.agent.core.llm.LlmResponse;
import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.Role;
import com.termux.agent.core.session.Session;
import com.termux.agent.core.tool.ToolRegistry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class CompactionTest {

    private static String words(int chars) {
        StringBuilder sb = new StringBuilder();
        while (sb.length() < chars) {
            sb.append("lorem ipsum ");
        }
        return sb.substring(0, chars);
    }

    private static Session longSession(int pairs) {
        Session session = new Session("conv");
        for (int i = 0; i < pairs; i++) {
            session.add(Message.user("question " + i + " " + words(400)));
            session.add(Message.assistant("answer " + i + " " + words(400), null));
        }
        return session;
    }

    private static LlmResponse text(String s) {
        return new LlmResponse(s, Collections.emptyList(), "stop", 0, 0);
    }

    @Test
    void sendsSystemPromptFirst() {
        FakeLlmClient llm = new FakeLlmClient().enqueue(text("hi"));
        AgentConfig config = AgentConfig.builder().systemPrompt("be nice").build();
        new AgentEngine(config, llm, new ToolRegistry(), null, null).run("hello", null);
        List<Message> sent = llm.requests().get(0).messages();
        assertEquals(Role.SYSTEM, sent.get(0).role());
        assertEquals("be nice", sent.get(0).content());
        assertEquals("hello", sent.get(1).content());
    }

    @Test
    void autoCompactsWhenOverThreshold() {
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(text("SUMMARY OF OLD STUFF"))
                .enqueue(text("final"));
        AgentConfig config = AgentConfig.builder()
                .systemPrompt("sys")
                .contextWindow(2000)
                .compactThreshold(0.8)
                .build();
        Session session = longSession(10); // ~2000+ tokens
        AgentEngine engine = new AgentEngine(config, llm, new ToolRegistry(), null, null, session);
        List<String> events = new ArrayList<>();

        String result = engine.run("next question", new AgentListener() {
            @Override
            public void onCompactionStart(long tokensBefore, boolean automatic) {
                events.add("start:" + automatic);
            }

            @Override
            public void onCompactionComplete(long before, long after, String summary) {
                events.add("done:" + (after < before));
            }

            @Override
            public void onContextUsage(long used, long window, boolean exact) {
                assertEquals(2000, window);
            }
        });

        assertEquals("final", result);
        assertEquals(List.of("start:true", "done:true"), events);
        assertEquals("SUMMARY OF OLD STUFF", session.summary());
        // Summary request carries no tools; the follow-up request has the summary in the system prompt.
        assertTrue(llm.requests().get(0).tools().isEmpty());
        Message system = llm.requests().get(1).messages().get(0);
        assertEquals(Role.SYSTEM, system.role());
        assertTrue(system.content().startsWith("sys"));
        assertTrue(system.content().contains("SUMMARY OF OLD STUFF"));
        // The new prompt is kept verbatim and history shrank.
        List<Message> sent = llm.requests().get(1).messages();
        assertEquals("next question", sent.get(sent.size() - 1).content());
        assertTrue(session.size() < 21);
        assertEquals(Role.USER, session.messages().get(0).role());
    }

    @Test
    void compactsAndRetriesOnContextOverflow() {
        List<LlmRequest> requests = new ArrayList<>();
        LlmClient llm = (request, listener) -> {
            requests.add(request);
            switch (requests.size()) {
                case 1:
                    throw new RuntimeException("LLM request failed: HTTP 400 maximum context length is 4096 tokens");
                case 2:
                    return text("summary");
                default:
                    return text("ok");
            }
        };
        Session session = longSession(4);
        AgentEngine engine = new AgentEngine(
                AgentConfig.builder().build(), llm, new ToolRegistry(), null, null, session);
        List<Throwable> errors = new ArrayList<>();

        String result = engine.run("go", new AgentListener() {
            @Override
            public void onError(Throwable error) {
                errors.add(error);
            }
        });

        assertEquals("ok", result);
        assertTrue(errors.isEmpty());
        assertEquals(3, requests.size());
        assertEquals("summary", session.summary());
    }

    @Test
    void manualCompactionWithNothingOldReportsFailure() {
        FakeLlmClient llm = new FakeLlmClient();
        Session session = new Session();
        session.add(Message.user("only message"));
        AgentEngine engine = new AgentEngine(
                AgentConfig.builder().build(), llm, new ToolRegistry(), null, null, session);
        List<String> failures = new ArrayList<>();
        engine.compactNow(new AgentListener() {
            @Override
            public void onCompactionFailed(String message) {
                failures.add(message);
            }
        });
        assertEquals(1, failures.size());
        assertTrue(llm.requests().isEmpty());
    }
}
