package com.termux.agent.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.llm.LlmClient;
import com.termux.agent.core.llm.LlmRequest;
import com.termux.agent.core.llm.LlmResponse;
import com.termux.agent.core.llm.LlmStreamListener;
import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.Role;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.tool.AgentTool;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolRegistry;
import com.termux.agent.core.tool.ToolSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ParallelSubAgentTest {

    /** Waits until two callers are inside at once: only passes if sub-agents run together. */
    private static final class MeetTool implements Tool {
        final CyclicBarrier barrier = new CyclicBarrier(2);

        @Override
        public ToolSpec spec() {
            return new ToolSpec("meet", "meet", null);
        }

        @Override
        public String execute(JsonObject args, ToolContext context) throws Exception {
            barrier.await(5, TimeUnit.SECONDS);
            return "met " + context.agentId();
        }
    }

    /** Answers by who is asking, since the two sub-agents call it in any order. */
    private static final class ScriptedLlm implements LlmClient {
        @Override
        public synchronized LlmResponse chat(LlmRequest request, LlmStreamListener listener) {
            List<Message> m = request.messages();
            Message last = m.get(m.size() - 1);
            boolean sub = m.get(0).content().contains("You are a sub-agent");
            if (!sub) {
                if (last.role() == Role.USER) {
                    return new LlmResponse("", Arrays.asList(
                            new ToolCall("a", "agent", "{\"description\":\"Task A\",\"prompt\":\"A\"}"),
                            new ToolCall("b", "agent", "{\"description\":\"Task B\",\"prompt\":\"B\"}")), "tool_calls", 0, 0);
                }
                return new LlmResponse("both done", Collections.emptyList(), "stop", 1, 1);
            }
            String task = m.get(1).content();
            if (last.role() == Role.USER) {
                return new LlmResponse("", Collections.singletonList(new ToolCall("m" + task, "meet", "{}")), "tool_calls", 0, 0);
            }
            return new LlmResponse("report " + task, Collections.emptyList(), "stop", 1, 1);
        }
    }

    @Test
    void subAgentsInOneResponseRunAtTheSameTime() {
        ToolRegistry registry = new ToolRegistry();
        registry.add(new MeetTool());
        registry.add(new AgentTool());
        AgentEngine engine = new AgentEngine(AgentConfig.builder().maxSteps(5).build(), new ScriptedLlm(), registry, null, null);
        List<String> results = Collections.synchronizedList(new ArrayList<>());
        String answer = engine.run("go", new AgentListener() {
            @Override
            public void onToolResult(String toolCallId, String toolName, String result) {
                results.add(toolCallId + ": " + result);
            }
        });
        assertEquals("both done", answer);
        // Results come back in the order the calls were made, each with its own report.
        assertEquals(2, results.size());
        assertTrue(results.get(0).startsWith("a: ") && results.get(0).contains("report A"), results.get(0));
        assertTrue(results.get(1).startsWith("b: ") && results.get(1).contains("report B"), results.get(1));
    }
}
