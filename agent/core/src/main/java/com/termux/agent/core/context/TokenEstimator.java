package com.termux.agent.core.context;

import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.session.Session;
import com.termux.agent.core.tool.ToolSpec;
import java.util.List;

/** Rough, tokenizer-free token estimate (~4 characters per token plus per-message overhead). */
public final class TokenEstimator {

    private static final int MESSAGE_OVERHEAD = 4;

    private TokenEstimator() {
    }

    public static long text(String s) {
        return s == null || s.isEmpty() ? 0 : (s.length() + 3) / 4;
    }

    public static long message(Message m) {
        // Vision models bill roughly 500–1600 tokens per image; base64 length is not a measure.
        long tokens = MESSAGE_OVERHEAD + text(m.content()) + 1000L * m.images().size();
        for (ToolCall call : m.toolCalls()) {
            tokens += MESSAGE_OVERHEAD + text(call.name()) + text(call.arguments());
        }
        return tokens;
    }

    public static long messages(List<Message> messages) {
        long total = 0;
        for (Message m : messages) {
            total += message(m);
        }
        return total;
    }

    public static long tools(List<ToolSpec> specs) {
        long total = 0;
        for (ToolSpec spec : specs) {
            total += 8 + text(spec.name()) + text(spec.description())
                    + text(spec.parameters() == null ? "" : spec.parameters().toString());
        }
        return total;
    }

    /**
     * Tokens the session would occupy in the next request. Uses the server-reported prompt size
     * of the previous request when available and estimates only what was added since.
     *
     * @param fixedOverhead system prompt + tool definitions, used when nothing was reported yet
     */
    public static long session(Session session, long fixedOverhead) {
        List<Message> msgs = session.messages();
        long reported = session.lastPromptTokens();
        int count = session.lastPromptMessageCount();
        if (reported > 0 && count <= msgs.size()) {
            return reported + messages(msgs.subList(count, msgs.size()));
        }
        return fixedOverhead + text(session.summary()) + messages(msgs);
    }
}
