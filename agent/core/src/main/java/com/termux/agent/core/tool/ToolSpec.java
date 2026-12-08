package com.termux.agent.core.tool;

import com.google.gson.JsonObject;

public final class ToolSpec {

    private final String name;
    private final String description;
    private final JsonObject parameters;

    public ToolSpec(String name, String description, JsonObject parameters) {
        this.name = name;
        this.description = description;
        this.parameters = parameters == null ? new JsonObject() : parameters;
    }

    public String name() {
        return name;
    }

    public String description() {
        return description;
    }

    public JsonObject parameters() {
        return parameters;
    }
}
