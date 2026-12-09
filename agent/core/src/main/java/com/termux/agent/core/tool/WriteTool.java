package com.termux.agent.core.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public final class WriteTool implements Tool {

    private final ToolSpec spec;

    public WriteTool() {
        this.spec = new ToolSpec("write", "Write a text file in the agent working directory.", parameters());
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        String path = requireString(args, "path");
        String content = requireString(args, "content");
        Path target = PathGuard.resolve(context.workingDir(), context.extraDirs(), path);
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(target, content.getBytes(StandardCharsets.UTF_8));
        return "Wrote " + target + " (" + content.length() + " chars)";
    }

    private static JsonObject parameters() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject properties = new JsonObject();
        JsonObject path = new JsonObject();
        path.addProperty("type", "string");
        path.addProperty("description", "File path relative to the working directory.");
        properties.add("path", path);
        JsonObject content = new JsonObject();
        content.addProperty("type", "string");
        content.addProperty("description", "Full file content to write.");
        properties.add("content", content);
        schema.add("properties", properties);
        JsonArray required = new JsonArray();
        required.add("path");
        required.add("content");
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
