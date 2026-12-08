package com.termux.agent.core.llm;

public interface LlmStreamListener {

    default void onTextDelta(String delta) {
    }

    default void onReasoningDelta(String delta) {
    }

    default void onToolCallStart(String id, String name) {
    }

    default void onToolCallArgsDelta(String id, String argsDelta) {
    }

    default void onComplete(LlmResponse response) {
    }

    default void onError(Throwable error) {
    }
}
