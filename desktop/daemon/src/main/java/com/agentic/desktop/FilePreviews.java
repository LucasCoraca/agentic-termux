package com.agentic.desktop;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.termux.agent.core.AgentEngine;
import com.termux.agent.core.office.OfficeText;
import com.termux.agent.core.tool.PdfPages;
import com.termux.app.files.office.OfficeHtml;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/**
 * Word, Excel and PowerPoint files as a page for the file panel, and pictures and PDF pages in a
 * size that suits a model. {@code com.termux.app.files.office} is an unmodified copy from
 * agentic-termux, like {@code core}.
 */
final class FilePreviews implements Feature {

    /** The page's own script switches sheets and scales slides. Nothing is loaded from anywhere. */
    private static final String POLICY = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; "
            + "img-src data:; style-src 'unsafe-inline'; script-src 'unsafe-inline'\">";
    private static final int MAX_TEXT = 4000;
    /** Longest side of a picture for the model; more only costs tokens. */
    private static final int IMAGE_SIDE = 1568;
    private static final int PAGE_SIDE = 1600;
    private static final long SMALL_ENOUGH = 700_000;

    /** The window's own picture library: it knows every kind and turns photos upright. Java's does not. */
    private static final String SHRINK = """
            import sys
            import gi
            gi.require_version("GdkPixbuf", "2.0")
            from gi.repository import GdkPixbuf
            path, side = sys.argv[1], int(sys.argv[2])
            kind, w, h = GdkPixbuf.Pixbuf.get_file_info(path)
            side = min(side, max(w, h))
            p = GdkPixbuf.Pixbuf.new_from_file_at_size(path, side, side)
            p = p.apply_embedded_orientation() or p
            alpha = p.get_has_alpha()
            ok, data = p.save_to_bufferv("png", [], []) if alpha else p.save_to_bufferv("jpeg", ["quality"], ["85"])
            sys.stdout.buffer.write(data)
            """;

    private final Dirs dirs;

    FilePreviews(Host host) {
        dirs = host.dirs();
        host.method("file.office", p -> {
            File file = new File(p.get("path").getAsString());
            return new JsonPrimitive(OfficeHtml.render(file, extension(file)).replaceFirst("<head>", "<head>" + POLICY));
        });
        // The start of a document's text, for its miniature.
        host.method("file.text", p -> {
            File file = new File(p.get("path").getAsString());
            String text = OfficeText.extract(file, extension(file));
            JsonObject o = new JsonObject();
            o.addProperty("text", text.substring(0, Math.min(text.length(), MAX_TEXT)));
            return o;
        });
    }

    @Override
    public void removed(String conversationId) {
        Path seen = seen(dirs, conversationId);
        try (var files = Files.list(seen)) {
            for (Path file : files.toList()) {
                Files.delete(file);
            }
            Files.delete(seen);
        } catch (IOException e) {
            // There were none.
        }
    }

    /** Where pictures that tools showed the model are kept, for the chat. */
    static Path seen(Dirs dirs, String conversationId) {
        return dirs.data.resolve("seen").resolve(conversationId);
    }

    /** Keeps a data: URL as a file in this folder; its path, or null. */
    static String keep(Path folder, String dataUrl) {
        int comma = dataUrl.indexOf(',');
        if (folder == null || comma < 0 || !dataUrl.startsWith("data:image/")) {
            return null;
        }
        String kind = dataUrl.substring("data:image/".length(), dataUrl.indexOf(';')).replace("jpeg", "jpg");
        try {
            Files.createDirectories(folder);
            Path file = folder.resolve(System.nanoTime() + "." + kind.replaceAll("[^a-z]", ""));
            Files.write(file, Base64.getDecoder().decode(dataUrl.substring(comma + 1)));
            return file.toString();
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ for the read tool

    /** Lets the read tool show the model pictures in a sensible size, and pages of PDFs. */
    static void connect(AgentEngine engine) {
        engine.setImageLoader(FilePreviews::dataUrl);
        engine.setPdfPages(new PdfPages() {
            @Override
            public int count(File pdf) throws IOException {
                for (String line : new String(output("pdfinfo", pdf.getPath())).split("\n")) {
                    if (line.startsWith("Pages:")) {
                        return Integer.parseInt(line.substring(6).trim());
                    }
                }
                throw new IOException("not a readable PDF");
            }

            @Override
            public String render(File pdf, int page) throws IOException {
                String n = Integer.toString(page);
                return url("image/jpeg", output("pdftocairo", "-jpeg", "-singlefile", "-f", n, "-l", n, "-scale-to",
                        Integer.toString(PAGE_SIDE), pdf.getPath(), "-"));
            }
        });
    }

    /** A picture for the model: as it is when small and of a common kind, else a smaller copy. */
    static String dataUrl(File file) {
        String mime = switch (extension(file)) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            case "gif" -> "image/gif";
            default -> null; // Models do not take it: bmp, heic…
        };
        try {
            if (mime != null && file.length() <= SMALL_ENOUGH) {
                return url(mime, Files.readAllBytes(file.toPath()));
            }
            try {
                byte[] small = output("python3", "-I", "-c", SHRINK, file.getAbsolutePath(), Integer.toString(IMAGE_SIDE));
                return url(small[0] == (byte) 0xff ? "image/jpeg" : "image/png", small);
            } catch (IOException e) {
                return mime == null || file.length() > 8_000_000 ? null : url(mime, Files.readAllBytes(file.toPath()));
            }
        } catch (IOException e) {
            return null;
        }
    }

    private static String url(String mime, byte[] data) {
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(data);
    }

    private static byte[] output(String... command) throws IOException {
        List<String> argv = new ArrayList<>(List.of(command));
        Process p = new ProcessBuilder(argv).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        p.getOutputStream().close();
        byte[] out = p.getInputStream().readAllBytes();
        try {
            if (!p.waitFor(30, TimeUnit.SECONDS) || p.exitValue() != 0) {
                p.destroyForcibly();
                throw new IOException(command[0] + " could not read the file");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted");
        }
        return out;
    }

    private static String extension(File file) {
        String name = file.getName();
        return name.substring(name.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
    }
}
