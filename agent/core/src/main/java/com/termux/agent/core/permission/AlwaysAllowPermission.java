package com.termux.agent.core.permission;

import com.google.gson.JsonObject;
import com.termux.agent.core.message.ToolCall;

public final class AlwaysAllowPermission implements ToolPermission {

    @Override
    public PermissionDecision check(ToolCall toolCall, JsonObject args) {
        return PermissionDecision.allow();
    }
}
