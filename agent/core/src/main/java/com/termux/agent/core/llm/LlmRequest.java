package com.termux.agent.core.llm;

import com.google.gson.JsonObject;
import com.termux.agent.core.message.Message;
import com.termux.agent.core.tool.ToolSpec;
import java.util.Collections;
import java.util.List;

public final class LlmRequest {

    /**
     * How many tokens a model on a llama.cpp server may think before each answer, for an effort; the
     * server then ends the thought and the model goes on with what it has. Small models otherwise go
     * round in circles for minutes, and that also fills their context. 0: no limit.
     */
    public static int thinkingBudget(String effort) {
        switch (effort) {
            case "off": case "none": return 0;
            case "minimal": case "low": return 1024;
            case "high": return 16384;
            case "xhigh": case "max": return 0;
            default: return 4096;
        }
    }

    private final String model;
    private final List<Message> messages;
    private final List<ToolSpec> tools;
    private final double temperature;
    private final String toolChoice;
    private final JsonObject extraBody;
    private final String sessionId;

    public LlmRequest(
            String model,
            List<Message> messages,
            List<ToolSpec> tools,
            double temperature,
            String toolChoice) {
        this(model, messages, tools, temperature, toolChoice, new JsonObject());
    }

    public LlmRequest(
            String model,
            List<Message> messages,
            List<ToolSpec> tools,
            double temperature,
            String toolChoice,
            JsonObject extraBody) {
        this(model, messages, tools, temperature, toolChoice, extraBody, null);
    }

    public LlmRequest(
            String model,
            List<Message> messages,
            List<ToolSpec> tools,
            double temperature,
            String toolChoice,
            JsonObject extraBody,
            String sessionId) {
        this.sessionId = sessionId;
        this.model = model;
        this.messages = messages == null ? Collections.emptyList() : messages;
        this.tools = tools == null ? Collections.emptyList() : tools;
        this.temperature = temperature;
        this.toolChoice = toolChoice;
        this.extraBody = extraBody == null ? new JsonObject() : extraBody;
    }

    public String model() {
        return model;
    }

    public List<Message> messages() {
        return messages;
    }

    public List<ToolSpec> tools() {
        return tools;
    }

    public double temperature() {
        return temperature;
    }

    public String toolChoice() {
        return toolChoice;
    }

    public JsonObject extraBody() {
        return extraBody;
    }

    public String sessionId() {
        return sessionId;
    }
}
