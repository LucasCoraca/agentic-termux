package com.termux.agent.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.llm.LlmResponse;
import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.Role;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.permission.PermissionDecision;
import com.termux.agent.core.session.Session;
import com.termux.agent.core.permission.ToolPermission;
import com.termux.agent.core.tool.CommandResult;
import com.termux.agent.core.tool.ShellTool;
import com.termux.agent.core.tool.ToolRegistry;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentLoopTest {

    private AgentConfig config(int maxSteps) {
        return AgentConfig.builder().maxSteps(maxSteps).build();
    }

    private ToolRegistry registryWithShell() {
        ToolRegistry registry = new ToolRegistry();
        registry.add(new ShellTool());
        return registry;
    }

    private LlmResponse toolResponse(String id, String name, String args) {
        List<ToolCall> calls = Collections.singletonList(new ToolCall(id, name, args));
        return new LlmResponse("", calls, "tool_calls", 0, 0);
    }

    @Test
    void finalAnswerWithoutTools() {
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(new LlmResponse("hello", Collections.emptyList(), "stop", 1, 2));
        AgentEngine engine = new AgentEngine(config(3), llm, new ToolRegistry(), null, null);
        List<String> complete = new ArrayList<>();
        String result = engine.run("hi", new AgentListener() {
            @Override
            public void onComplete(String finalContent) {
                complete.add(finalContent);
            }
        });
        assertEquals("hello", result);
        assertEquals("hello", complete.get(0));
        assertEquals(2, engine.session().size());
    }

    @Test
    void executesToolThenFinal() {
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(toolResponse("call1", "shell", "{\"command\":\"echo hi\"}"))
                .enqueue(new LlmResponse("done", Collections.emptyList(), "stop", 1, 1));
        FakeCommandRunner runner = new FakeCommandRunner()
                .defaultResult(new CommandResult(0, "out\n", "", false));
        AgentEngine engine = new AgentEngine(config(3), llm, registryWithShell(), runner, null);

        String result = engine.run("run it", null);

        assertEquals("done", result);
        assertEquals(1, runner.commands().size());
        assertEquals("echo hi", runner.commands().get(0));
        List<Message> messages = engine.session().messages();
        assertEquals(Role.USER, messages.get(0).role());
        assertEquals(Role.ASSISTANT, messages.get(1).role());
        assertTrue(messages.get(1).hasToolCalls());
        assertEquals(Role.TOOL, messages.get(2).role());
        assertEquals("call1", messages.get(2).toolCallId());
        assertTrue(messages.get(2).content().contains("exit_code: 0"));
        assertEquals(Role.ASSISTANT, messages.get(3).role());
        assertEquals("done", messages.get(3).content());
    }

    @Test
    void stopsAtMaxSteps() {
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(toolResponse("call1", "shell", "{\"command\":\"echo 1\"}"))
                .enqueue(toolResponse("call2", "shell", "{\"command\":\"echo 2\"}"));
        FakeCommandRunner runner = new FakeCommandRunner()
                .defaultResult(new CommandResult(0, "ok\n", "", false));
        AgentEngine engine = new AgentEngine(config(2), llm, registryWithShell(), runner, null);

        String result = engine.run("loop", null);

        assertEquals("Stopped: max steps reached", result);
        assertEquals(6, engine.session().size());
        assertEquals(2, runner.commands().size());
    }

    @Test
    void unlimitedStepsContinueUntilFinalAnswer() {
        FakeLlmClient llm = new FakeLlmClient();
        for (int i = 0; i < 25; i++) {
            llm.enqueue(toolResponse("call" + i, "shell", "{\"command\":\"echo " + i + "\"}"));
        }
        llm.enqueue(new LlmResponse("finally done", Collections.emptyList(), "stop", 1, 1));
        FakeCommandRunner runner = new FakeCommandRunner()
                .defaultResult(new CommandResult(0, "ok\n", "", false));
        AgentEngine engine = new AgentEngine(AgentConfig.builder().build(), llm, registryWithShell(), runner, null);

        String result = engine.run("many steps", null);

        assertEquals("finally done", result);
        assertEquals(25, runner.commands().size());
    }

    @Test
    void permissionDeniedBlocksToolExecution() {
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(toolResponse("call1", "shell", "{\"command\":\"echo hi\"}"));
        FakeCommandRunner runner = new FakeCommandRunner();
        ToolPermission deny = (call, args) -> PermissionDecision.deny("nope");
        AgentEngine engine = new AgentEngine(config(1), llm, registryWithShell(), runner, deny);

        engine.run("x", null);

        Message toolMessage = engine.session().messages().get(2);
        assertTrue(toolMessage.content().startsWith("Permission denied"));
        assertTrue(runner.commands().isEmpty());
    }

    @Test
    void repeatedToolCallIsWarnedThenBlockedThenStopped() {
        AgentConfig cfg = AgentConfig.builder().maxSteps(10).maxRepeatedToolCalls(3).build();
        FakeLlmClient llm = new FakeLlmClient();
        for (int i = 1; i <= 7; i++) {
            llm.enqueue(toolResponse("call" + i, "shell", "{\"command\":\"echo same\"}"));
        }
        FakeCommandRunner runner = new FakeCommandRunner()
                .defaultResult(new CommandResult(0, "same\n", "", false));
        AgentEngine engine = new AgentEngine(cfg, llm, registryWithShell(), runner, null);

        String result = engine.run("repeat", null);

        List<Message> messages = engine.session().messages();
        // user, then (assistant, tool) pairs: tool results at 2, 4, 6, 8, 10, 12.
        assertTrue(messages.get(2).content().contains("exit_code: 0"));
        assertTrue(!messages.get(4).content().contains("[Loop detected]"));
        assertTrue(messages.get(6).content().contains("[Loop detected]"));
        assertTrue(messages.get(8).content().startsWith("Not executed: [Loop detected]"));
        assertTrue(messages.get(10).content().startsWith("Not executed: [Loop detected]"));
        assertTrue(messages.get(12).content().startsWith("Not executed: the run was stopped"));
        assertEquals(AgentEngine.LOOP_STOPPED, result);
        assertEquals(3, runner.commands().size());
    }

    @Test
    void pollingWithChangingOutputIsNotALoop() {
        AgentConfig cfg = AgentConfig.builder().maxSteps(6).maxRepeatedToolCalls(3).build();
        FakeLlmClient llm = new FakeLlmClient();
        for (int i = 1; i <= 5; i++) {
            llm.enqueue(toolResponse("call" + i, "shell", "{\"command\":\"cat progress\"}"));
        }
        llm.enqueue(new LlmResponse("done", Collections.emptyList(), "stop", 1, 1));
        FakeCommandRunner runner = new FakeCommandRunner();
        for (int i = 1; i <= 5; i++) {
            runner.enqueue(new CommandResult(0, (i * 20) + "%\n", "", false));
        }
        AgentEngine engine = new AgentEngine(cfg, llm, registryWithShell(), runner, null);

        assertEquals("done", engine.run("poll", null));
        for (Message m : engine.session().messages()) {
            assertTrue(m.content() == null || !m.content().contains("Loop detected"));
        }
        assertEquals(5, runner.commands().size());
    }

    @Test
    void unknownToolProducesToolError() {
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(toolResponse("call1", "missing", "{}"));
        AgentEngine engine = new AgentEngine(config(1), llm, new ToolRegistry(), null, null);

        engine.run("x", null);

        Message toolMessage = engine.session().messages().get(2);
        assertTrue(toolMessage.content().startsWith("Error: unknown tool"));
    }

    @Test
    void cancelStopsBeforeNextStep() {
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(toolResponse("call1", "shell", "{\"command\":\"echo 1\"}"))
                .enqueue(new LlmResponse("should not happen", Collections.emptyList(), "stop", 1, 1));
        FakeCommandRunner runner = new FakeCommandRunner()
                .defaultResult(new CommandResult(0, "ok\n", "", false));
        final AgentEngine engine = new AgentEngine(config(3), llm, registryWithShell(), runner, null);

        String result = engine.run("cancel", new AgentListener() {
            @Override
            public void onStep(int step) {
                if (step == 2) {
                    engine.cancel();
                }
            }
        });

        assertEquals("Stopped by user", result);
        assertTrue(engine.isCancelled());
        assertEquals(1, runner.commands().size());
    }

    @Test
    void multipleRunsShareSession() {
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(new LlmResponse("first", Collections.emptyList(), "stop", 1, 1))
                .enqueue(new LlmResponse("second", Collections.emptyList(), "stop", 1, 1));
        AgentEngine engine = new AgentEngine(config(3), llm, new ToolRegistry(), null, null, new Session());

        engine.run("one", null);
        engine.run("two", null);

        assertEquals(4, engine.session().size());
        assertEquals("one", engine.session().messages().get(0).content());
        assertEquals("two", engine.session().messages().get(2).content());
    }

    @Test
    void emptyResponseDoesNotPoisonSession() {
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(new LlmResponse("", Collections.emptyList(), "stop", 0, 0))
                .enqueue(new LlmResponse("recovered", Collections.emptyList(), "stop", 1, 1));
        AgentEngine engine = new AgentEngine(config(3), llm, new ToolRegistry(), null, null, new Session());

        String first = engine.run("hi", null);
        String second = engine.run("again", null);

        assertEquals("(the model returned an empty response)", first);
        assertEquals("recovered", second);
        for (Message m : engine.session().messages()) {
            if (m.role() == Role.ASSISTANT) {
                assertTrue(!m.content().isEmpty() || m.hasToolCalls());
            }
        }
    }

    @Test
    void invalidToolArgumentsProduceToolError() {
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(toolResponse("call1", "shell", "not-json"));
        AgentEngine engine = new AgentEngine(config(1), llm, registryWithShell(), null, null);

        engine.run("x", null);

        Message toolMessage = engine.session().messages().get(2);
        assertTrue(toolMessage.content().startsWith("Error: invalid tool arguments"));
    }
}
