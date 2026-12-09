package com.termux.agent.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.llm.LlmResponse;
import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.Role;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolContext;
import com.termux.agent.core.tool.ToolRegistry;
import com.termux.agent.core.tool.ToolSpec;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class ToolImagesTest {

    /** Attaches one image per call, numbered so each screenshot differs. */
    private static final class ShotTool implements Tool {
        int n;

        @Override
        public ToolSpec spec() {
            return new ToolSpec("shot", "screenshot", null);
        }

        @Override
        public String execute(JsonObject args, ToolContext context) {
            n++;
            if (!context.vision()) {
                return "no vision";
            }
            context.attachImage("data:image/png;base64,IMG" + n);
            return "shot " + n;
        }
    }

    private static LlmResponse call(String id) {
        return new LlmResponse("", Collections.singletonList(new ToolCall(id, "shot", "{\"n\":\"" + id + "\"}")), "tool_calls", 0, 0);
    }

    @Test
    void imagesFollowToolResultsAndOnlyTheNewestIsKept() {
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(call("a"))
                .enqueue(call("b"))
                .enqueue(new LlmResponse("done", Collections.emptyList(), "stop", 1, 1));
        ToolRegistry registry = new ToolRegistry();
        registry.add(new ShotTool());
        AgentEngine engine = new AgentEngine(AgentConfig.builder().maxSteps(5).vision(true).build(), llm, registry, null, null);
        engine.run("look", new AgentListener() {
        });

        List<Message> second = llm.requests().get(1).messages();
        Message last = second.get(second.size() - 1);
        assertEquals(Role.USER, last.role());
        assertEquals(AgentEngine.TOOL_IMAGES_NOTE, last.content());
        assertEquals("data:image/png;base64,IMG1", last.images().get(0));
        assertEquals(Role.TOOL, second.get(second.size() - 2).role());

        List<Message> third = llm.requests().get(2).messages();
        int withImages = 0;
        for (Message m : third) {
            if (m.hasImages()) {
                withImages++;
                assertEquals("data:image/png;base64,IMG2", m.images().get(0));
            }
        }
        assertEquals(1, withImages);
    }

    @Test
    void noVisionMeansNoImageMessage() {
        FakeLlmClient llm = new FakeLlmClient()
                .enqueue(call("a"))
                .enqueue(new LlmResponse("done", Collections.emptyList(), "stop", 1, 1));
        ToolRegistry registry = new ToolRegistry();
        registry.add(new ShotTool());
        AgentEngine engine = new AgentEngine(AgentConfig.builder().maxSteps(5).build(), llm, registry, null, null);
        engine.run("look", new AgentListener() {
        });
        for (Message m : engine.session().messages()) {
            assertFalse(m.hasImages());
        }
        assertTrue(engine.session().messages().stream().anyMatch(m -> "no vision".equals(m.content())));
    }
}
