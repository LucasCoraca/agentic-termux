package com.termux.agent.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileToolsTest {

    @Test
    void writeThenRead(@TempDir Path dir) throws Exception {
        ToolContext context = new ToolContext(dir.toString(), null);
        WriteTool write = new WriteTool();
        JsonObject writeArgs = new JsonObject();
        writeArgs.addProperty("path", "nested/file.txt");
        writeArgs.addProperty("content", "hello");
        String writeResult = write.execute(writeArgs, context);
        assertTrue(writeResult.startsWith("Wrote"));

        ReadTool read = new ReadTool();
        JsonObject readArgs = new JsonObject();
        readArgs.addProperty("path", "nested/file.txt");
        assertEquals("hello", read.execute(readArgs, context));
    }

    @Test
    void readMissingFile(@TempDir Path dir) throws Exception {
        ReadTool read = new ReadTool();
        JsonObject args = new JsonObject();
        args.addProperty("path", "missing.txt");
        String result = read.execute(args, new ToolContext(dir.toString(), null));
        assertTrue(result.startsWith("Error: file not found"));
    }

    @Test
    void readBlocksPathEscape(@TempDir Path dir) throws Exception {
        ReadTool read = new ReadTool();
        JsonObject args = new JsonObject();
        args.addProperty("path", "../outside.txt");
        assertThrows(SecurityException.class,
                () -> read.execute(args, new ToolContext(dir.toString(), null)));
    }

    @Test
    void writeBlocksPathEscape(@TempDir Path dir) throws Exception {
        WriteTool write = new WriteTool();
        JsonObject args = new JsonObject();
        args.addProperty("path", "../outside.txt");
        args.addProperty("content", "x");
        assertThrows(SecurityException.class,
                () -> write.execute(args, new ToolContext(dir.toString(), null)));
    }
}
