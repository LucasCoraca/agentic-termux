package com.termux.agent.core.permission;

import com.google.gson.JsonObject;
import com.termux.agent.core.message.ToolCall;

public interface ToolPermission {

    PermissionDecision check(ToolCall toolCall, JsonObject args);
}
