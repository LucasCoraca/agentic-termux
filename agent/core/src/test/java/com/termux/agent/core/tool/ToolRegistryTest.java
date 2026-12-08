package com.termux.agent.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class ToolRegistryTest {

    @Test
    void specsAndLookup() {
        ToolRegistry registry = new ToolRegistry();
        registry.add(new ShellTool());
        registry.add(new ReadTool());
        registry.add(new WriteTool());
        assertEquals(3, registry.specs().size());
        assertNotNull(registry.get("shell"));
        assertNotNull(registry.get("read"));
        assertNotNull(registry.get("write"));
        assertNull(registry.get("missing"));
    }
}
