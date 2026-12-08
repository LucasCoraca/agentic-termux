package com.termux.agent.core;

import com.termux.agent.core.llm.LlmClient;
import com.termux.agent.core.llm.LlmRequest;
import com.termux.agent.core.llm.LlmResponse;
import com.termux.agent.core.llm.LlmStreamListener;
import com.termux.agent.core.message.ToolCall;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

public final class FakeLlmClient implements LlmClient {

    private final Deque<LlmResponse> responses = new ArrayDeque<>();
    private final List<LlmRequest> requests = new ArrayList<>();

    private final Deque<RuntimeException> failures = new ArrayDeque<>();

    /** The next calls throw these, in order, before scripted responses are returned. */
    public FakeLlmClient fail(RuntimeException error) {
        failures.add(error);
        return this;
    }

    public FakeLlmClient enqueue(LlmResponse response) {
        responses.add(response);
        return this;
    }

    public List<LlmRequest> requests() {
        return requests;
    }

    @Override
    public LlmResponse chat(LlmRequest request, LlmStreamListener listener) {
        requests.add(request);
        RuntimeException failure = failures.poll();
        if (failure != null) {
            if (listener != null) {
                listener.onTextDelta("partial");
            }
            throw failure;
        }
        LlmResponse response = responses.poll();
        if (response == null) {
            throw new AssertionError("no scripted llm response");
        }
        if (listener != null) {
            if (!response.content().isEmpty()) {
                listener.onTextDelta(response.content());
            }
            for (ToolCall call : response.toolCalls()) {
                listener.onToolCallStart(call.id(), call.name());
                listener.onToolCallArgsDelta(call.id(), call.arguments());
            }
            listener.onComplete(response);
        }
        return response;
    }
}
