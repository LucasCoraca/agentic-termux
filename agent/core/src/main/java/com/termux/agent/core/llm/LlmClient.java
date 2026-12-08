package com.termux.agent.core.llm;

public interface LlmClient {

    LlmResponse chat(LlmRequest request, LlmStreamListener listener);
}
