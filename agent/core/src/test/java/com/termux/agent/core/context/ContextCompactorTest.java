package com.termux.agent.core.context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.Role;
import com.termux.agent.core.message.ToolCall;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class ContextCompactorTest {

    private static String big(int n) {
        return "x".repeat(n);
    }

    @Test
    void splitNeverStartsAtToolResult() {
        List<Message> msgs = new ArrayList<>();
        msgs.add(Message.user("start"));
        msgs.add(Message.assistant("", Collections.singletonList(new ToolCall("c1", "shell", "{}"))));
        msgs.add(Message.toolResult("c1", big(40_000)));
        msgs.add(Message.assistant("", Collections.singletonList(new ToolCall("c2", "shell", "{}"))));
        msgs.add(Message.toolResult("c2", big(40_000)));
        int split = ContextCompactor.chooseSplit(msgs, 1000);
        assertTrue(split > 0);
        assertNotEquals(Role.TOOL, msgs.get(split).role());
    }

    @Test
    void splitPrefersUserBoundary() {
        List<Message> msgs = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            msgs.add(Message.user("q" + i + big(400)));
            msgs.add(Message.assistant("a" + i + big(400), null));
        }
        int split = ContextCompactor.chooseSplit(msgs, 500);
        assertEquals(Role.USER, msgs.get(split).role());
        assertEquals(8, split); // two full turns (~105 tokens per message) fit in 500
    }

    @Test
    void trimsHugeToolResults() {
        List<Message> msgs = List.of(Message.toolResult("c", big(50_000)));
        List<Message> out = ContextCompactor.trimToolResults(msgs);
        assertTrue(out.get(0).content().length() < 5_000);
        assertTrue(out.get(0).content().contains("chars trimmed"));
    }
}
