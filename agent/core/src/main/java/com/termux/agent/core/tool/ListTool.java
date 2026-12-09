package com.termux.agent.core.tool;

import com.google.gson.JsonObject;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public final class ListTool implements Tool {

    private static final int MAX_ENTRIES = 1000;

    private final ToolSpec spec;

    public ListTool() {
        this.spec = new ToolSpec("list", "List files and directories in the agent working directory.", parameters());
    }

    @Override
    public ToolSpec spec() {
        return spec;
    }

    @Override
    public String execute(JsonObject args, ToolContext context) throws Exception {
        String path = ".";
        if (args != null && args.has("path") && !args.get("path").isJsonNull()) {
            path = args.get("path").getAsString();
        }
        Path target = PathGuard.resolve(context.workingDir(), context.extraDirs(), path);
        if (!Files.exists(target)) {
            return "Error: path not found: " + path;
        }
        if (!Files.isDirectory(target)) {
            return "Error: path is not a directory: " + path;
        }
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(target)) {
            for (Path entry : stream) {
                entries.add(entry);
            }
        }
        Collections.sort(entries, Comparator.comparing(entry -> entry.getFileName().toString()));
        if (entries.isEmpty()) {
            return "(empty)";
        }
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (Path entry : entries) {
            if (count == MAX_ENTRIES) {
                sb.append("... [truncated]\n");
                break;
            }
            count++;
            sb.append(entry.getFileName().toString());
            if (Files.isDirectory(entry)) {
                sb.append('/');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static JsonObject parameters() {
        JsonObject schema = new JsonObject();
        schema.addProperty("type", "object");
        JsonObject properties = new JsonObject();
        JsonObject path = new JsonObject();
        path.addProperty("type", "string");
        path.addProperty("description", "Directory path relative to the working directory. Defaults to the working directory.");
        properties.add("path", path);
        schema.add("properties", properties);
        schema.addProperty("additionalProperties", false);
        return schema;
    }
}
