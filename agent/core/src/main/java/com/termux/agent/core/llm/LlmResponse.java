package com.termux.agent.core.llm;

import com.termux.agent.core.message.ToolCall;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class LlmResponse {

    private final String content;
    private final List<ToolCall> toolCalls;
    private final String finishReason;
    private final long inputTokens;
    private final long outputTokens;
    private final double tokensPerSecond;

    public LlmResponse(
            String content,
            List<ToolCall> toolCalls,
            String finishReason,
            long inputTokens,
            long outputTokens) {
        this.content = content == null ? "" : content;
        this.toolCalls = toolCalls == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(toolCalls));
        this.finishReason = finishReason;
        this.inputTokens = inputTokens;
        this.outputTokens = outputTokens;
        this.tokensPerSecond = 0;
    }

    public String content() {
        return content;
    }

    public List<ToolCall> toolCalls() {
        return toolCalls;
    }

    public String finishReason() {
        return finishReason;
    }

    public long inputTokens() {
        return inputTokens;
    }

    public LlmResponse(String content, List<ToolCall> toolCalls, String finishReason, long inputTokens,
            long outputTokens, double tokensPerSecond) {
        this.content = content == null ? "" : content;
        this.toolCalls = toolCalls == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(toolCalls));
        this.finishReason = finishReason;
        this.inputTokens = inputTokens;
        this.outputTokens = outputTokens;
        this.tokensPerSecond = Math.max(0, tokensPerSecond);
    }

    /** Generation speed of this response (0 when unknown). */
    public double tokensPerSecond() {
        return tokensPerSecond;
    }

    public long outputTokens() {
        return outputTokens;
    }

    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}
