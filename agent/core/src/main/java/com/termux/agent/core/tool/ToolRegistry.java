package com.termux.agent.core.tool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ToolRegistry {

    private final Map<String, Tool> tools = new LinkedHashMap<>();

    public void add(Tool tool) {
        tools.put(tool.spec().name(), tool);
    }

    public Tool get(String name) {
        return tools.get(name);
    }

    public List<Tool> tools() {
        return Collections.unmodifiableList(new ArrayList<>(tools.values()));
    }

    public List<ToolSpec> specs() {
        List<ToolSpec> specs = new ArrayList<>();
        for (Tool tool : tools.values()) {
            specs.add(tool.spec());
        }
        return Collections.unmodifiableList(specs);
    }
}
