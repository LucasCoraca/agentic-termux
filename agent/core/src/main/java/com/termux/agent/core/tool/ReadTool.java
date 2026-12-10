package com.termux.agent.core.tool;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.termux.agent.core.office.OfficeText;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

public final class ReadTool implements Tool {

    private static final int MAX_CHARS = 100000;

    private final ToolSpec spec;

    public ReadTool() {
        this.spec = new ToolSpec("read", "Read a text file from the agent working directory. Images (.png, .jpg, .webp, .gif, .bmp) are shown to you when the model has image input. PDFs return their text (with poppler installed) and, when the model has image input, pages as images: scanned PDFs' first pages automatically, any pages you ask for with `pages`. Word, Excel and PowerPoint files (.docx, .xlsx, .pptx) are returned as Markdown: a document's text and tables, every sheet as a table with cell references and formulas, every slide's text, tables and speaker notes.", parameters());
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
        if (extension.equalsIgnoreCase("pdf")) {
            return readPdf(path, target, args, context);
        }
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

    private static final int MAX_PDF_IMAGES = 5;

    /**
     * A PDF: its text from pdftotext (poppler), and page images for models that can see them:
     * the pages asked for, or the first pages when there is no text (scans, or no poppler).
     */
    private static String readPdf(String path, Path target, JsonObject args, ToolContext context) {
        int[] range = parsePages(args != null && args.has("pages") && !args.get("pages").isJsonNull()
                ? args.get("pages").getAsString() : null);
        if (range == null) {
            return "Error: pages must be a page or a range, like \"3\" or \"2-5\".";
        }
        boolean asked = range[0] > 0;
        PdfPages renderer = context.vision() ? context.pdfPages() : null;
        int count = -1;
        if (renderer != null) {
            try {
                count = renderer.count(target.toFile());
            } catch (Exception e) {
                renderer = null;
            }
        }
        // Text first: it's cheaper for the model than images.
        boolean noPoppler = false;
        String text = null;
        if (context.commandRunner() != null) {
            String cmd = "pdftotext -layout -enc UTF-8"
                    + (asked ? " -f " + range[0] + " -l " + range[1] : "")
                    + " " + com.termux.agent.core.plugin.PluginTool.quote(target.toString()) + " -";
            try {
                CommandResult r = context.commandRunner().run(cmd, context.workingDir(), 60_000);
                if (r.exitCode() == 127 || (r.exitCode() != 0 && r.stderr().contains("not found"))) {
                    noPoppler = true;
                } else if (r.exitCode() == 0) {
                    text = r.stdout();
                }
            } catch (Exception e) {
                noPoppler = true;
            }
        } else {
            noPoppler = true;
        }
        boolean hasText = text != null && text.replaceAll("\\s+", "").length() >= 40;
        List<Integer> shown = new ArrayList<>();
        if (renderer != null && (asked || !hasText)) {
            int first = asked ? range[0] : 1;
            int last = asked ? range[1] : 3;
            for (int page = Math.max(1, first); page <= Math.min(last, count) && shown.size() < MAX_PDF_IMAGES; page++) {
                try {
                    context.attachImage(renderer.render(target.toFile(), page));
                    shown.add(page);
                } catch (Exception | OutOfMemoryError ignored) {
                    // Skip a page that can't be drawn.
                }
            }
        }
        if (!hasText && shown.isEmpty()) {
            if (noPoppler) {
                return "Error: can't read " + path + ": install poppler to extract its text (pkg install poppler)"
                        + (context.vision() ? "." : ", or use a model with image input to see its pages.");
            }
            return "Error: " + path + " has no text layer (it is probably scanned), and the current model has no image input to see its pages.";
        }
        StringBuilder out = new StringBuilder("PDF " + path);
        if (count > 0) {
            out.append(", ").append(count).append(count == 1 ? " page" : " pages");
        }
        out.append(".\n");
        if (!shown.isEmpty()) {
            out.append(shown.size() == 1 ? "Page " + shown.get(0)
                    : "Pages " + shown.get(0) + "-" + shown.get(shown.size() - 1))
                    .append(shown.size() == 1 ? " is" : " are").append(" shown to you as images after the tool results.");
            if (count > shown.get(shown.size() - 1)) {
                out.append(" Ask for others with pages, like \"").append(shown.get(shown.size() - 1) + 1).append('-')
                        .append(Math.min(count, shown.get(shown.size() - 1) + MAX_PDF_IMAGES)).append("\".");
            }
            out.append('\n');
        }
        if (hasText) {
            String[] pages = text.split("\f", -1);
            int start = asked ? range[0] : 1;
            for (int i = 0; i < pages.length; i++) {
                if (pages[i].trim().isEmpty() && i == pages.length - 1) {
                    break;
                }
                out.append("\n--- Page ").append(start + i).append(" ---\n").append(pages[i].replaceAll("[ \t]+\n", "\n").trim()).append('\n');
                if (out.length() > MAX_CHARS) {
                    break;
                }
            }
        } else if (noPoppler) {
            out.append("(No text: install poppler to extract it, pkg install poppler.)\n");
        } else {
            out.append("(No text layer: the PDF is probably scanned.)\n");
        }
        String s = out.toString();
        return s.length() > MAX_CHARS ? s.substring(0, MAX_CHARS) + "\n... [truncated]" : s;
    }

    /** "3" → {3,3}; "2-5" → {2,5}; null/blank → {0,0} (not asked); anything else → null. */
    static int[] parsePages(String pages) {
        if (pages == null || pages.trim().isEmpty()) {
            return new int[]{0, 0};
        }
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\s*(\\d{1,5})\\s*(?:[-\u2013]\\s*(\\d{1,5})\\s*)?").matcher(pages);
        if (!m.matches()) {
            return null;
        }
        int a = Integer.parseInt(m.group(1));
        int b = m.group(2) == null ? a : Integer.parseInt(m.group(2));
        return a < 1 || b < a ? null : new int[]{a, b};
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
        JsonObject pages = new JsonObject();
        pages.addProperty("type", "string");
        pages.addProperty("description", "PDFs only: a page or a range to read and see as images, like \"3\" or \"2-5\" (at most 5 images).");
        properties.add("pages", pages);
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
