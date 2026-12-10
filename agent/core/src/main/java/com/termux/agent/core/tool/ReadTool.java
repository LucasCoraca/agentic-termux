package com.termux.agent.core.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.termux.agent.core.office.OfficeText;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public final class ReadTool implements Tool {

    private static final int MAX_CHARS = 100000;

    private final ToolSpec spec;

    public ReadTool() {
        this.spec = new ToolSpec("read", "Read a text file from the agent working directory. Images (.png, .jpg, .webp, .gif, .bmp) are shown to you when the model has image input. Word, Excel and PowerPoint files (.docx, .xlsx, .pptx) are returned as Markdown: a document's text and tables, every sheet as a table with cell references and formulas, every slide's text, tables and speaker notes.", parameters());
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
        String name = target.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1);
        String content;
        if (isImage(extension)) {
            if (!context.vision()) {
                return "Error: " + path + " is an image, and the current model has no image input, so it cannot see it.";
            }
            try {
                context.attachImage(context.loadImage(target.toFile()));
            } catch (Exception e) {
                return "Error: could not read the image " + path + ": " + e.getMessage();
            }
            return "Image " + path + " (" + Math.max(1, Files.size(target) / 1024) + " KB) is shown to you after the tool results.";
        } else if (OfficeText.supports(extension)) {
            try {
                content = OfficeText.extract(target.toFile(), extension);
            } catch (Exception e) {
                return "Error: could not read " + path + ": " + e.getMessage();
            }
        } else if (OfficeText.isOldFormat(extension)) {
            String modern = extension.toLowerCase(java.util.Locale.ROOT).startsWith("x") ? "xlsx"
                    : extension.toLowerCase(java.util.Locale.ROOT).startsWith("d") ? "docx" : "pptx";
            return "Error: " + path + " is an old binary Office file (." + extension + "), which can't be read."
                    + " Convert it first if LibreOffice is installed: soffice --headless --convert-to " + modern + " " + path;
        } else {
            content = new String(Files.readAllBytes(target), StandardCharsets.UTF_8);
        }
        if (content.length() > MAX_CHARS) {
            return content.substring(0, MAX_CHARS) + "\n... [truncated]";
        }
        return content;
    }

    static boolean isImage(String extension) {
        switch (extension.toLowerCase(java.util.Locale.ROOT)) {
            case "png": case "jpg": case "jpeg": case "webp": case "gif": case "bmp": case "heic": case "heif":
                return true;
            default:
                return false;
        }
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
