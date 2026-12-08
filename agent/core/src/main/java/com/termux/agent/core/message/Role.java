package com.termux.agent.core.message;

public enum Role {
    SYSTEM, USER, ASSISTANT, TOOL;

    public String wire() {
        switch (this) {
            case SYSTEM:
                return "system";
            case USER:
                return "user";
            case ASSISTANT:
                return "assistant";
            case TOOL:
                return "tool";
            default:
                throw new IllegalStateException("Unknown role: " + this);
        }
    }
}
