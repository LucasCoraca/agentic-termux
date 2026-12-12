package com.termux.agent.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import com.termux.agent.core.session.Session;
import com.termux.agent.core.tool.AgentTool;
import com.termux.agent.core.tool.SubAgentsTool;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolRegistry;
import com.termux.agent.core.tool.ToolSpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Background sub-agents, messages to agents while they work, and loops inside sub-agents. */
@Timeout(30)
class SubAgentControlTest {

    /** Blocks the sub-agent that calls it until the test (or the main agent) opens it. */
    private static final class GateTool implements Tool {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch open = new CountDownLatch(1);

        @Override
        public ToolSpec spec() {
            return new ToolSpec("gate", "gate", null);
        }

        @Override
        public String execute(JsonObject args, ToolContext context) throws Exception {
            entered.countDown();
            assertTrue(open.await(10, TimeUnit.SECONDS), "gate never opened");
            return "passed";
        }
    }

    /** Opens the gate when the main agent calls it. */
    private static final class OpenTool implements Tool {
        final GateTool gate;

        OpenTool(GateTool gate) {
            this.gate = gate;
        }

        @Override
        public ToolSpec spec() {
            return new ToolSpec("open", "open", null);
        }

        @Override
        public String execute(JsonObject args, ToolContext context) {
            gate.open.countDown();
            return "opened";
        }
    }

    private static final class SameTool implements Tool {
        final AtomicInteger runs = new AtomicInteger();

        @Override
        public ToolSpec spec() {
            return new ToolSpec("same", "same", null);
        }

        @Override
        public String execute(JsonObject args, ToolContext context) {
            runs.incrementAndGet();
            return "nothing new";
        }
    }

    /** Answers the main agent and the sub-agents from two scripts, by who is asking. */
    private static final class TwoScripts implements LlmClient {
        final Function<List<Message>, LlmResponse> main;
        final Function<List<Message>, LlmResponse> sub;
        final List<List<Message>> mainRequests = Collections.synchronizedList(new ArrayList<>());
        final List<List<Message>> subRequests = Collections.synchronizedList(new ArrayList<>());

        TwoScripts(Function<List<Message>, LlmResponse> main, Function<List<Message>, LlmResponse> sub) {
            this.main = main;
            this.sub = sub;
        }

        @Override
        public LlmResponse chat(LlmRequest request, LlmStreamListener listener) {
            List<Message> m = request.messages();
            boolean isSub = m.get(0).role() == Role.SYSTEM && m.get(0).content().contains("You are a sub-agent");
            (isSub ? subRequests : mainRequests).add(m);
            LlmResponse response = (isSub ? sub : main).apply(m);
            if (listener != null && !response.content().isEmpty()) {
                listener.onTextDelta(response.content());
            }
            return response;
        }
    }

    private static LlmResponse call(String id, String name, String args) {
        return new LlmResponse("", Collections.singletonList(new ToolCall(id, name, args)), "tool_calls", 0, 0);
    }

    private static LlmResponse text(String s) {
        return new LlmResponse(s, Collections.emptyList(), "stop", 1, 1);
    }

    private static Message last(List<Message> m) {
        return m.get(m.size() - 1);
    }

    private static int count(List<Message> m, Role role) {
        int n = 0;
        for (Message x : m) {
            if (x.role() == role) {
                n++;
            }
        }
        return n;
    }

    private static boolean anyContains(List<Message> m, String text) {
        for (Message x : m) {
            if (x.content() != null && x.content().contains(text)) {
                return true;
            }
        }
        return false;
    }

    /** The id in "Started sub-agent sub-7 …". */
    private static String startedId(List<Message> m) {
        for (Message x : m) {
            Matcher matcher = Pattern.compile("Started sub-agent (sub-\\d+)").matcher(x.content() == null ? "" : x.content());
            if (matcher.find()) {
                return matcher.group(1);
            }
        }
        throw new AssertionError("no sub-agent was started in the background");
    }

    private static AgentEngine engine(LlmClient llm, Tool... tools) {
        ToolRegistry registry = new ToolRegistry();
        for (Tool tool : tools) {
            registry.add(tool);
        }
        registry.add(new AgentTool());
        registry.add(new SubAgentsTool());
        return new AgentEngine(AgentConfig.builder().maxSteps(20).systemPrompt("Main").build(), llm, registry, null, null);
    }

    @Test
    void backgroundSubAgentReportsByItselfAndTheRunWaitsForIt() {
        GateTool gate = new GateTool();
        TwoScripts llm = new TwoScripts(
                m -> {
                    int assistants = count(m, Role.ASSISTANT);
                    if (assistants == 0) {
                        return call("m1", "agent", "{\"description\":\"Dig\",\"prompt\":\"dig\",\"background\":true}");
                    }
                    if (assistants == 1) {
                        // The main agent ends its turn while the sub-agent still works.
                        gate.open.countDown();
                        return text("It is working on it.");
                    }
                    return text("Final: " + (anyContains(m, "found gold") ? "gold" : "nothing"));
                },
                m -> count(m, Role.ASSISTANT) == 0 ? call("s1", "gate", "{}") : text("found gold"));
        AgentEngine engine = engine(llm, gate);
        List<String> states = Collections.synchronizedList(new ArrayList<>());
        engine.setSubAgentHooks(new AgentEngine.SubAgentHooks() {
            @Override
            public void onSubAgentStart(String id, String title) {
            }

            @Override
            public void onSubAgentEnd(String id) {
            }

            @Override
            public void onSubAgentState(String id, String title, String callId, String state) {
                states.add(callId + " " + title + " " + state);
            }
        });
        String[] startResult = new String[1];
        String answer = engine.run("go", new AgentListener() {
            @Override
            public void onToolResult(String toolCallId, String toolName, String result) {
                startResult[0] = result;
            }
        });

        assertEquals("Final: gold", answer);
        // The tool call returned at once, before the sub-agent had done anything.
        assertTrue(startResult[0].startsWith("Started sub-agent sub-"), startResult[0]);
        // Its report came as a message, once.
        List<Message> lastRequest = llm.mainRequests.get(llm.mainRequests.size() - 1);
        Message notice = last(lastRequest);
        assertEquals(Role.USER, notice.role());
        assertTrue(notice.content().contains("\"Dig\" finished]"), notice.content());
        assertTrue(notice.content().contains("found gold"), notice.content());
        assertEquals(3, llm.mainRequests.size());
        assertEquals(java.util.Arrays.asList("m1 Dig running", "m1 Dig done"), states);
    }

    @Test
    void mainAgentWatchesMessagesAndWaitsForABackgroundSubAgent() {
        GateTool gate = new GateTool();
        String[] status = new String[1];
        TwoScripts llm = new TwoScripts(
                m -> {
                    switch (count(m, Role.ASSISTANT)) {
                        case 0:
                            return call("m1", "agent", "{\"description\":\"Dig\",\"prompt\":\"dig north\",\"background\":true}");
                        case 1:
                            try {
                                assertTrue(gate.entered.await(10, TimeUnit.SECONDS));
                            } catch (InterruptedException e) {
                                throw new AssertionError(e);
                            }
                            return call("m2", "subagents", "{\"action\":\"send\",\"id\":\"" + startedId(m)
                                    + "\",\"message\":\"dig south instead\"}");
                        case 2:
                            return call("m3", "subagents", "{\"action\":\"status\",\"id\":\"" + startedId(m) + "\"}");
                        case 3:
                            status[0] = last(m).content();
                            // Together, so the report cannot arrive as a message in between.
                            return new LlmResponse("", java.util.Arrays.asList(
                                    new ToolCall("m4", "open", "{}"),
                                    new ToolCall("m5", "subagents", "{\"action\":\"wait\",\"timeout\":10}")), "tool_calls", 0, 0);
                        default:
                            return text(anyContains(m, "dug south") ? "south it is" : "lost");
                    }
                },
                m -> {
                    if (count(m, Role.ASSISTANT) == 0) {
                        return call("s1", "gate", "{}");
                    }
                    Message message = last(m);
                    boolean told = message.role() == Role.USER
                            && message.content().equals("[Message from the main agent]\ndig south instead");
                    return text(told ? "dug south" : "dug north");
                });
        StringBuilder card = new StringBuilder();
        String answer = engine(llm, gate, new OpenTool(gate)).run("go", new AgentListener() {
            @Override
            public synchronized void onCommandOutput(String toolCallId, String toolName, String delta) {
                card.append(delta);
            }
        });

        assertEquals("south it is", answer);
        // What the main agent saw when it looked: the state and the step the sub-agent is on.
        assertTrue(status[0].contains("running for"), status[0]);
        assertTrue(status[0].contains("• gate"), status[0]);
        // The user sees the message in the sub-agent's card.
        assertTrue(card.toString().contains("→ message from main agent: dig south instead"), card.toString());
        // The report was given by wait, so it is not sent again as a message.
        List<Message> lastRequest = llm.mainRequests.get(llm.mainRequests.size() - 1);
        assertEquals(Role.TOOL, last(lastRequest).role());
        assertTrue(last(lastRequest).content().contains("dug south"), last(lastRequest).content());
        assertFalse(anyContains(lastRequest, "finished]"));
    }

    @Test
    void userMessagesASubAgentTheMainAgentIsWaitingFor() throws Exception {
        GateTool gate = new GateTool();
        TwoScripts llm = new TwoScripts(
                m -> count(m, Role.ASSISTANT) == 0
                        ? call("m1", "agent", "{\"description\":\"Paint\",\"prompt\":\"paint it red\"}")
                        : text(anyContains(m, "painted blue") ? "blue" : "red"),
                m -> {
                    if (count(m, Role.ASSISTANT) == 0) {
                        return call("s1", "gate", "{}");
                    }
                    return text(last(m).content().equals("[Message from the user]\nblue, please") ? "painted blue" : "painted red");
                });
        AgentEngine engine = engine(llm, gate);
        String[] answer = new String[1];
        Thread run = new Thread(() -> answer[0] = engine.run("go", null));
        run.start();
        assertTrue(gate.entered.await(10, TimeUnit.SECONDS));
        List<SubAgents.Info> infos = engine.subAgents().snapshot();
        assertEquals(1, infos.size());
        assertEquals(SubAgents.RUNNING, infos.get(0).state);
        assertEquals("m1", infos.get(0).callId);
        assertTrue(engine.subAgents().steerFromUser(infos.get(0).id, "blue, please"));
        gate.open.countDown();
        run.join(10_000);

        assertEquals("blue", answer[0]);
        // Once it has finished there is nobody to message.
        assertFalse(engine.subAgents().steerFromUser(infos.get(0).id, "green"));
    }

    @Test
    void userStopsOneSubAgentAndTheMainAgentGoesOn() throws Exception {
        GateTool gate = new GateTool();
        TwoScripts llm = new TwoScripts(
                m -> count(m, Role.ASSISTANT) == 0
                        ? call("m1", "agent", "{\"description\":\"Paint\",\"prompt\":\"paint\"}")
                        : text(last(m).content()),
                m -> call("s" + count(m, Role.ASSISTANT), "gate", "{}"));
        AgentEngine engine = engine(llm, gate);
        String[] answer = new String[1];
        Thread run = new Thread(() -> answer[0] = engine.run("go", null));
        run.start();
        assertTrue(gate.entered.await(10, TimeUnit.SECONDS));
        assertTrue(engine.subAgents().stopFromUser(engine.subAgents().snapshot().get(0).id));
        gate.open.countDown();
        run.join(10_000);

        assertTrue(answer[0].startsWith("The sub-agent was stopped by the user"), answer[0]);
        assertFalse(engine.isCancelled());
    }

    @Test
    void loopingSubAgentIsStoppedAndTheMainAgentIsToldWhy() {
        SameTool same = new SameTool();
        String[] result = new String[1];
        TwoScripts llm = new TwoScripts(
                m -> {
                    if (count(m, Role.ASSISTANT) == 0) {
                        return call("m1", "agent", "{\"description\":\"Spin\",\"prompt\":\"spin\"}");
                    }
                    result[0] = last(m).content();
                    return text("gave up");
                },
                m -> call("s" + count(m, Role.ASSISTANT), "same", "{\"x\":1}"));
        StringBuilder card = new StringBuilder();
        String answer = engine(llm, same).run("go", new AgentListener() {
            @Override
            public void onCommandOutput(String toolCallId, String toolName, String delta) {
                card.append(delta);
            }
        });

        assertEquals("gave up", answer);
        // Three real runs, then the repeats are refused and the sub-agent is stopped.
        assertEquals(3, same.runs.get());
        assertTrue(result[0].contains("stuck in a loop"), result[0]);
        assertTrue(result[0].contains("`same`"), result[0]);
        assertTrue(result[0].contains("Its last steps:"), result[0]);
        assertTrue(card.toString().contains("⚠ loop detected: repeating same"), card.toString());
        assertTrue(card.toString().contains("⚠ stopped: it kept repeating same"), card.toString());
    }

    @Test
    void mainAgentHearsThatABackgroundSubAgentIsLoopingAndSetsItStraight() {
        SameTool same = new SameTool();
        CountDownLatch sent = new CountDownLatch(1);
        TwoScripts llm = new TwoScripts(
                m -> {
                    int assistants = count(m, Role.ASSISTANT);
                    if (assistants == 0) {
                        return call("m1", "agent", "{\"description\":\"Spin\",\"prompt\":\"spin\",\"background\":true}");
                    }
                    Message message = last(m);
                    if (message.role() == Role.TOOL && message.content().startsWith("Message queued")) {
                        sent.countDown();
                    }
                    if (message.role() == Role.USER && message.content().contains("seems stuck in a loop")
                            && !anyContains(m, "Message queued")) {
                        return call("m2", "subagents", "{\"action\":\"send\",\"id\":\"" + startedId(m)
                                + "\",\"message\":\"stop spinning and report\"}");
                    }
                    if (message.role() == Role.USER && message.content().contains("finished]")) {
                        return text(message.content().contains("stopped spinning") ? "recovered" : "lost");
                    }
                    return text("waiting");
                },
                m -> {
                    if (anyContains(m, "stop spinning and report")) {
                        return text("stopped spinning");
                    }
                    if (count(m, Role.ASSISTANT) == 3) {
                        // Warned after its third call: hold it until the main agent has answered.
                        try {
                            assertTrue(sent.await(10, TimeUnit.SECONDS), "the main agent never sent a message");
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                    }
                    return call("s" + count(m, Role.ASSISTANT), "same", "{\"x\":1}");
                });
        String answer = engine(llm, same).run("go", null);

        assertEquals("recovered", answer);
        assertEquals(3, same.runs.get());
    }

    @Test
    void messageToAFinishedSubAgentStartsItAgainWithItsContext() {
        TwoScripts llm = new TwoScripts(
                m -> {
                    switch (count(m, Role.ASSISTANT)) {
                        case 0:
                            return call("m1", "agent", "{\"description\":\"Count\",\"prompt\":\"count to one\"}");
                        case 1:
                            return call("m2", "subagents", "{\"action\":\"list\"}");
                        case 2: {
                            Matcher id = Pattern.compile("(sub-\\d+) \"Count\": finished").matcher(last(m).content());
                            assertTrue(id.find(), last(m).content());
                            return call("m3", "subagents", "{\"action\":\"send\",\"id\":\"" + id.group(1)
                                    + "\",\"message\":\"now count to two\"}");
                        }
                        default:
                            return text(anyContains(m, "one, two") ? "counted" : "waiting");
                    }
                },
                m -> text(anyContains(m, "now count to two") && anyContains(m, "count to one") ? "one, two" : "one"));
        String answer = engine(llm).run("go", null);

        assertEquals("counted", answer);
        // The second task went to the same sub-agent: it still had the first one in its context.
        List<Message> second = llm.subRequests.get(1);
        assertEquals("count to one", second.get(1).content());
        assertEquals("one", second.get(2).content());
        assertEquals("[Message from the main agent]\nnow count to two", second.get(3).content());
    }

    @Test
    void messageToAnAgentAboutToFinishKeepsItWorking() {
        AgentEngine[] engine = new AgentEngine[1];
        List<List<Message>> requests = new ArrayList<>();
        LlmClient llm = (request, listener) -> {
            requests.add(request.messages());
            if (requests.size() == 1) {
                // Arrives while the model writes what would have been its last message.
                engine[0].steer("user", "one more thing");
                return text("done");
            }
            return text("done, and the other thing too");
        };
        engine[0] = new AgentEngine(AgentConfig.builder().maxSteps(5).build(), llm, new ToolRegistry(), null, null);
        List<String> heard = new ArrayList<>();
        String answer = engine[0].run("go", new AgentListener() {
            @Override
            public void onSteerMessage(String from, String text) {
                heard.add(from + ": " + text);
            }
        });

        assertEquals("done, and the other thing too", answer);
        assertEquals("[Message from the user]\none more thing", last(requests.get(1)).content());
        assertEquals(Collections.singletonList("user: one more thing"), heard);
    }

    @Test
    void emptyAnswerInTheMiddleOfTheWorkIsAskedForAgain() {
        SameTool same = new SameTool();
        AtomicInteger requests = new AtomicInteger();
        LlmClient llm = (request, listener) -> {
            switch (requests.incrementAndGet()) {
                case 1:
                    return call("c1", "same", "{}");
                case 2:
                    return text("");
                default:
                    return text("here it is");
            }
        };
        ToolRegistry registry = new ToolRegistry();
        registry.add(same);
        AgentEngine engine = new AgentEngine(AgentConfig.builder().maxSteps(5).build(), llm, registry, null, null);

        assertEquals("here it is", engine.run("go", null));
        assertEquals(3, requests.get());
    }

    @Test
    void userTextJoinsThePreviousUserMessage() {
        Session session = new Session();
        session.add(Message.user("first"));
        session.addUserText("second");
        session.add(Message.assistant("ok", null));
        session.addUserText("third");
        List<Message> m = session.messages();
        assertEquals(3, m.size());
        assertEquals("first\n\nsecond", m.get(0).content());
        assertEquals("third", m.get(2).content());
    }
}
