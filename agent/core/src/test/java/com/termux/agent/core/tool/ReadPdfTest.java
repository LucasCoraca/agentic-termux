package com.termux.agent.core.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReadPdfTest {

    private static final String TEXT = "Quarterly report with enough words to count as a text layer\f"
            + "Second page talks about revenue and other numbers\f";

    private static JsonObject args(String path, String pages) {
        JsonObject a = new JsonObject();
        a.addProperty("path", path);
        if (pages != null) a.addProperty("pages", pages);
        return a;
    }

    /** pdftotext stand-in: prints {@code stdout}, or exits 127 like a missing command. */
    private static CommandRunner pdftotext(String stdout, List<String> commands) {
        return (command, dir, timeout) -> {
            commands.add(command);
            return stdout == null ? new CommandResult(127, "", "pdftotext: not found", false)
                    : new CommandResult(0, stdout, "", false);
        };
    }

    private static final PdfPages TEN_PAGES = new PdfPages() {
        @Override
        public int count(File pdf) {
            return 10;
        }

        @Override
        public String render(File pdf, int page) {
            return "data:image/jpeg;base64,page" + page;
        }
    };

    private Path pdf() throws Exception {
        Path dir = Files.createTempDirectory("read-pdf");
        Files.write(dir.resolve("doc.pdf"), "%PDF-1.4".getBytes());
        return dir;
    }

    @Test
    void textComesFromPdftotextPageByPage() throws Exception {
        Path dir = pdf();
        List<String> commands = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        ToolContext ctx = new ToolContext(dir.toString(), pdftotext(TEXT, commands)).withImages(true, seen::add).withPdfPages(TEN_PAGES);
        String out = new ReadTool().execute(args("doc.pdf", null), ctx);
        assertTrue(out.startsWith("PDF doc.pdf, 10 pages."), out);
        assertTrue(out.contains("--- Page 1 ---\nQuarterly report") && out.contains("--- Page 2 ---\nSecond page"), out);
        assertTrue(seen.isEmpty(), "text is enough: no images unless asked");
        assertTrue(commands.get(0).startsWith("pdftotext -layout -enc UTF-8 '"), commands.get(0));
    }

    @Test
    void askedPagesAreShownAndTheirTextRead() throws Exception {
        Path dir = pdf();
        List<String> commands = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        ToolContext ctx = new ToolContext(dir.toString(), pdftotext(TEXT, commands)).withImages(true, seen::add).withPdfPages(TEN_PAGES);
        String out = new ReadTool().execute(args("doc.pdf", "4-5"), ctx);
        assertEquals(List.of("data:image/jpeg;base64,page4", "data:image/jpeg;base64,page5"), seen);
        assertTrue(commands.get(0).contains(" -f 4 -l 5 "), commands.get(0));
        assertTrue(out.contains("Pages 4-5 are shown") && out.contains("--- Page 4 ---"), out);
        assertTrue(new ReadTool().execute(args("doc.pdf", "five"), ctx).startsWith("Error: pages"));
    }

    @Test
    void withoutTextTheFirstPagesAreShown() throws Exception {
        Path dir = pdf();
        List<String> seen = new ArrayList<>();
        // No poppler, but the model can see: pages 1-3 as images.
        ToolContext ctx = new ToolContext(dir.toString(), pdftotext(null, new ArrayList<>())).withImages(true, seen::add).withPdfPages(TEN_PAGES);
        String out = new ReadTool().execute(args("doc.pdf", null), ctx);
        assertEquals(3, seen.size());
        assertTrue(out.contains("Pages 1-3 are shown") && out.contains("\"4-8\"") && out.contains("pkg install poppler"), out);

        // Scanned (an empty text layer): same.
        seen.clear();
        ctx = new ToolContext(dir.toString(), pdftotext("\f\f", new ArrayList<>())).withImages(true, seen::add).withPdfPages(TEN_PAGES);
        assertTrue(new ReadTool().execute(args("doc.pdf", null), ctx).contains("probably scanned"));
        assertEquals(3, seen.size());

        // Neither text nor image input: say how to fix it.
        ctx = new ToolContext(dir.toString(), pdftotext(null, new ArrayList<>())).withImages(false, s -> { });
        out = new ReadTool().execute(args("doc.pdf", null), ctx);
        assertTrue(out.startsWith("Error:") && out.contains("pkg install poppler"), out);
    }

    @Test
    void pageRanges() {
        assertEquals(0, ReadTool.parsePages(null)[0]);
        assertEquals(3, ReadTool.parsePages("3")[1]);
        assertEquals(5, ReadTool.parsePages(" 2 - 5 ")[1]);
        assertNull(ReadTool.parsePages("5-2"));
        assertNull(ReadTool.parsePages("0"));
    }
}
