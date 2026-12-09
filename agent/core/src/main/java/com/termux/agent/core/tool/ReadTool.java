package com.termux.agent.core.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public final class ReadTool implements Tool {

    private static final int MAX_CHARS = 100000;

    private final ToolSpec spec;

    public ReadTool() {
        this.spec = new ToolSpec("read", "Read a text file from the agent working directory.", parameters());
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        String path = requireString(args, "path");
        Path target = PathGuard.resolve(context.workingDir(), context.extraDirs(), path);
        if (!Files.exists(target)) {
            return "Error: file not found: " + path;
        }
        if (Files.isDirectory(target)) {
            return "Error: path is a directory: " + path;
        }
        String content = new String(Files.readAllBytes(target), StandardCharsets.UTF_8);
        if (content.length() > MAX_CHARS) {
            return content.substring(0, MAX_CHARS) + "\n... [truncated]";
        }
        return content;
    }

    private static JsonObject parameters() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject properties = new JsonObject();
        JsonObject path = new JsonObject();
        path.addProperty("type", "string");
        path.addProperty("description", "File path relative to the working directory.");
        properties.add("path", path);
        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("path");
        schema.add("required", required);
        schema.addProperty("additionalProperties", false);
        return schema;
    }

    private static String requireString(JsonObject args, String key) {
        if (args == null || !args.has(key) || args.get(key).isJsonNull()) {
            throw new IllegalArgumentException("missing required argument: " + key);
        }
        return args.get(key).getAsString();
    }
}
