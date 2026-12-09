package com.termux.app.files.office;

import com.termux.agent.core.office.Ooxml;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;

public class OfficeHtmlTest {

    private static File resource(String name) throws URISyntaxException {
        return new File(OfficeHtmlTest.class.getClassLoader().getResource("office/" + name).toURI());
    }

    @Test
    public void word() throws Exception {
        String html = OfficeHtml.render(resource("report.docx"), "docx");
        assertTrue(html.contains("<h1>Quarterly report</h1>"));
        assertTrue(html.contains("<h2>Highlights</h2>"));
        assertTrue(html.contains("<b>Word preview</b>"));
        assertTrue(html.contains("<i>italic</i>"));
        assertTrue(html.contains("color:#C00000"));
        // Bullets, then a numbered list counting 1, 2, 3.
        assertTrue(html.contains("<span class=marker>•</span>Revenue grew 12%"));
        assertTrue(html.contains("<span class=marker>◦</span>Nested point"));
        assertTrue(html.contains("<span class=marker>3.</span>Close it"));
        assertTrue(html.contains("<table>"));
        assertTrue(html.contains("background:#D9E2F3"));
        assertTrue(html.contains("<img src=\"data:image/png;base64,"));
        assertTrue(html.contains("<a href=\"https://example.com\">"));
    }

    @Test
    public void excel() throws Exception {
        String html = OfficeHtml.render(resource("sales.xlsx"), "xlsx");
        assertTrue(html.contains(">Sales</button>"));
        assertTrue(html.contains(">Notes</button>"));
        assertTrue(html.contains("colspan=4 class=\"b\">Summary of sales"));
        assertTrue(html.contains(">2025-01-01<"));   // 45658 in dd/mm/yyyy
        assertTrue(html.contains(">60%<"));
        assertTrue(html.contains(">200.5<"));        // formula's cached value
        assertTrue(html.contains(">0.3<"));          // no float noise
        assertTrue(html.contains(">Second sheet<"));
        assertTrue(html.contains(">TRUE<"));
    }

    @Test
    public void powerPoint() throws Exception {
        String html = OfficeHtml.render(resource("launch.pptx"), "pptx");
        assertTrue(html.contains("Product launch"));
        assertTrue(html.contains("Plan for 2027"));
        // The title's position comes from the layout (it has none on the slide).
        assertTrue(html.contains("left:120.0px;top:88.4px"));
        // Body placeholder: bullets from the master, second level indented.
        assertTrue(html.contains("class=bu"));
        assertTrue(html.contains("Europe first"));
        // Theme colors: the master's band (accent1) and the group's circle (accent2), group scaled.
        assertTrue(html.contains("rgba(68,114,196,1.00)"));
        assertTrue(html.contains("rgba(237,125,49,1.00)"));
        assertTrue(html.contains("border-radius:50%"));
        assertTrue(html.contains("<table class=ptbl>"));
        assertTrue(html.contains("<img class=sh"));
        assertEquals(2, html.split("class=wrap").length - 1);
    }

    @Test
    public void oldBinaryFilesAreRefused() throws Exception {
        File f = File.createTempFile("old", ".doc");
        try {
            java.nio.file.Files.write(f.toPath(), new byte[]{(byte) 0xd0, (byte) 0xcf, 0x11, (byte) 0xe0, 0, 0, 0, 0});
            OfficeHtml.render(f, "docx");
            throw new AssertionError("expected an error");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Office Open XML") || e.getMessage().contains("zip"));
        } finally {
            assertTrue(f.delete());
        }
    }

    @Test
    public void numbersAndDates() {
        assertEquals("1234.5", com.termux.agent.core.office.SheetFormat.plain(1234.5));
        assertEquals("0.3", com.termux.agent.core.office.SheetFormat.plain(0.1 + 0.2));
        assertEquals("1000000000000", com.termux.agent.core.office.SheetFormat.plain(1e12));
        assertEquals("1900-01-01", com.termux.agent.core.office.SheetFormat.date(2, 1, false));
        assertEquals("2024-02-29 12:00", com.termux.agent.core.office.SheetFormat.date(45351.5, 3, false));
        assertEquals("1", Integer.toString(com.termux.agent.core.office.SheetFormat.kind("14", null)));
        assertEquals(1, com.termux.agent.core.office.SheetFormat.kind("164", "dd/mm/yyyy"));
        assertEquals(2, com.termux.agent.core.office.SheetFormat.kind("165", "hh:mm"));
        assertEquals(0, com.termux.agent.core.office.SheetFormat.kind("166", "#,##0.00"));
        assertEquals(0, com.termux.agent.core.office.SheetFormat.kind("167", "\"days\" 0"));
        assertEquals(4, com.termux.agent.core.office.SheetFormat.kind("168", "0.0%"));
        assertEquals("AA", com.termux.agent.core.office.SheetFormat.column(27));
        assertEquals(12, com.termux.agent.core.office.SheetFormat.parseRef("B12")[0]);
        assertEquals(2, com.termux.agent.core.office.SheetFormat.parseRef("B12")[1]);
    }

    @Test
    public void escapesDocumentText() throws Exception {
        assertEquals("&lt;script&gt;", Ooxml.esc("<script>"));
        assertFalse(Ooxml.safeUrl("javascript:alert(1)") != null);
        assertEquals("aGk=", Ooxml.base64("hi".getBytes("UTF-8")));
        assertEquals("aGVsbG8=", Ooxml.base64("hello".getBytes("UTF-8")));
    }
}
