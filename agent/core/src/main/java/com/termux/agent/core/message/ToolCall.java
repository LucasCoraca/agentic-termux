package com.termux.agent.core.message;

public final class ToolCall {

    private final String id;
    private final String name;
    private final String arguments;

    public ToolCall(String id, String name, String arguments) {
        this.id = id;
        this.name = name;
        this.arguments = arguments == null || arguments.isEmpty() ? "{}" : arguments;
    }

    public String id() {
        return id;
    }

    public String name() {
        return name;
    }

    public String arguments() {
        return arguments;
    }

    @Override
    public String toString() {
        return "ToolCall{" + name + " " + arguments + "}";
    }
}
