package com.termux.agent.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.llm.LlmRequest;
import com.termux.agent.core.llm.LlmResponse;
import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.tool.AgentTool;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolRegistry;
import com.termux.agent.core.tool.ToolSpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class SubAgentTest {

    private static final class EchoTool implements Tool {
        final List<String> seen = new ArrayList<>();
        final List<String> agents = new ArrayList<>();

        @Override
        public ToolSpec spec() {
            return new ToolSpec("echo", "echo", null);
        }

        @Override
        public String execute(JsonObject args, ToolContext context) {
            seen.add(args.get("text").getAsString());
            agents.add(String.valueOf(context.agentId()));
            return "echoed " + args.get("text").getAsString();
        }
    }

    private static LlmResponse calls(ToolCall call) {
        return new LlmResponse("", Collections.singletonList(call), "tool_calls", 0, 0);
    }

    private static LlmResponse text(String s) {
        return new LlmResponse(s, Collections.emptyList(), "stop", 1, 1);
    }

    @Test
    void subAgentWorksOnItsTaskAndReportsBack() {
        FakeLlmClient llm = new FakeLlmClient()
                // Main agent delegates.
                .enqueue(calls(new ToolCall("m1", "agent", "{\"description\":\"Count files\",\"prompt\":\"Echo hi then report\"}")))
                // Sub-agent: one tool call, then its report.
                .enqueue(calls(new ToolCall("s1", "echo", "{\"text\":\"hi\"}")))
                .enqueue(text("Said hi once."))
                // Main agent answers with the report in hand.
                .enqueue(text("All done"));
        EchoTool echo = new EchoTool();
        ToolRegistry registry = new ToolRegistry();
        registry.add(echo);
        registry.add(new AgentTool());
        AgentEngine engine = new AgentEngine(AgentConfig.builder().maxSteps(5).systemPrompt("Main prompt").build(),
                llm, registry, null, null);
        List<String> hooks = new ArrayList<>();
        engine.setSubAgentHooks(new AgentEngine.SubAgentHooks() {
            @Override
            public void onSubAgentStart(String id, String title) {
                hooks.add("start " + id + " " + title);
            }

            @Override
            public void onSubAgentEnd(String id) {
                hooks.add("end " + id);
            }
        });
        StringBuilder output = new StringBuilder();
        String[] result = new String[1];
        String answer = engine.run("go", new AgentListener() {
            @Override
            public void onCommandOutput(String toolCallId, String toolName, String delta) {
                output.append(delta);
            }

            @Override
            public void onToolResult(String toolCallId, String toolName, String r) {
                if ("agent".equals(toolName)) {
                    result[0] = r;
                }
            }
        });

        assertEquals("All done", answer);
        assertEquals(Collections.singletonList("hi"), echo.seen);
        // The sub-agent's tools know which agent runs them, and the app hears it start and end.
        String id = echo.agents.get(0);
        assertTrue(id.startsWith("sub-"), id);
        assertEquals(java.util.Arrays.asList("start " + id + " Count files", "end " + id), hooks);
        assertTrue(result[0].contains("Said hi once."), result[0]);
        assertTrue(output.toString().contains("• echo hi"), output.toString());

        // The sub-agent started fresh: its own system prompt, the task as the only user message,
        // and no agent tool of its own.
        LlmRequest sub = llm.requests().get(1);
        List<Message> messages = sub.messages();
        assertTrue(messages.get(0).content().contains("Main prompt"));
        assertTrue(messages.get(0).content().contains("You are a sub-agent"));
        assertEquals("Echo hi then report", messages.get(1).content());
        assertEquals(2, messages.size());
        for (ToolSpec spec : sub.tools()) {
            assertFalse(AgentTool.NAME.equals(spec.name()));
        }
        // The main agent's own session never saw the sub-agent's calls.
        LlmRequest last = llm.requests().get(3);
        for (Message m : last.messages()) {
            assertFalse(m.content() != null && m.content().contains("echoed hi"), m.content());
        }
    }

    @Test
    void missingPromptIsAnError() throws Exception {
        String r = new AgentTool().execute(new JsonObject(), new ToolContext(".", null));
        assertTrue(r.startsWith("Error"), r);
    }
}
