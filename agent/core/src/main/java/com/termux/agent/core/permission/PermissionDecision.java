package com.termux.agent.core.permission;

public final class PermissionDecision {

    private final boolean allowed;
    private final String reason;

    private PermissionDecision(boolean allowed, String reason) {
        this.allowed = allowed;
        this.reason = reason == null ? "" : reason;
    }

    public static PermissionDecision allow() {
        return new PermissionDecision(true, "");
    }

    public static PermissionDecision deny(String reason) {
        return new PermissionDecision(false, reason);
    }

    public boolean allowed() {
        return allowed;
    }

    public String reason() {
        return reason;
    }
}
