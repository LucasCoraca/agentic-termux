package com.termux.agent.core.tool;

import com.google.gson.JsonObject;

public interface Tool {

    ToolSpec spec();

    String execute(JsonObject args, ToolContext context) throws Exception;
}
