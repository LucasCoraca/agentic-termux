package com.termux.agent.core.tool;

import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class ListToolTest {

    @Test
    public void listsFilesAndDirectories(@TempDir Path dir) throws Exception {
        Files.write(dir.resolve("a.txt"), "hello".getBytes(StandardCharsets.UTF_8));
        Files.createDirectory(dir.resolve("sub"));
        ListTool tool = new ListTool();
        String result = tool.execute(new JsonObject(), new ToolContext(dir.toString(), null));
        assertTrue(result.contains("a.txt"));
        assertTrue(result.contains("sub/"));
    }

    @Test
    public void listsSubdirectory(@TempDir Path dir) throws Exception {
        Files.createDirectory(dir.resolve("sub"));
        Files.write(dir.resolve("sub/b.txt"), "world".getBytes(StandardCharsets.UTF_8));
        ListTool tool = new ListTool();
        JsonObject args = new JsonObject();
        args.addProperty("path", "sub");
        String result = tool.execute(args, new ToolContext(dir.toString(), null));
        assertTrue(result.contains("b.txt"));
    }

    @Test
    public void missingPathReturnsError(@TempDir Path dir) throws Exception {
        ListTool tool = new ListTool();
        JsonObject args = new JsonObject();
        args.addProperty("path", "missing");
        String result = tool.execute(args, new ToolContext(dir.toString(), null));
        assertEquals("Error: path not found: missing", result);
    }

    @Test
    public void pathEscapeIsBlocked(@TempDir Path dir) throws Exception {
        ListTool tool = new ListTool();
        JsonObject args = new JsonObject();
        args.addProperty("path", "..");
        assertThrows(SecurityException.class, () -> tool.execute(args, new ToolContext(dir.toString(), null)));
    }
}
