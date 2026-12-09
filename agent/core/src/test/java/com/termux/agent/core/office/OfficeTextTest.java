package com.termux.agent.core.office;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.termux.agent.core.tool.ReadTool;
import com.termux.agent.core.tool.ToolContext;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OfficeTextTest {

    private static File sample(String name) throws Exception {
        return new File(OfficeTextTest.class.getResource("/office/" + name).toURI());
    }

    @Test
    void word() throws Exception {
        String md = OfficeText.extract(sample("report.docx"), "docx");
        assertTrue(md.contains("# Quarterly report"), md);
        assertTrue(md.contains("## Highlights"), md);
        assertTrue(md.contains("- Revenue grew 12%"), md);
        assertTrue(md.contains("  - Nested point"), md);
        assertTrue(md.contains("1. Open the file\n2. Read it\n3. Close it"), md);
        assertTrue(md.contains("| Region | Sales |\n| --- | --- |\n| North | 1,200 |"), md);
        assertTrue(md.contains("[the website](https://"), md);
        assertTrue(md.contains("[image"), md);
    }

    @Test
    void excel() throws Exception {
        String md = OfficeText.extract(sample("sales.xlsx"), "xlsx");
        assertTrue(md.contains("Workbook with 2 sheets."), md);
        assertTrue(md.contains("## Sheet: Sales"), md);
        assertTrue(md.contains("| 3 | Widget | 2025-01-01 | 120 | 60% |"), md);
        assertTrue(md.contains("## Sheet: Notes"), md);
        assertTrue(md.contains("Merged: A1:D1"), md);
        assertTrue(md.contains("- C5 =SUM(C3:C4)"), md);
    }

    @Test
    void powerPoint() throws Exception {
        String md = OfficeText.extract(sample("launch.pptx"), "pptx");
        assertTrue(md.contains("Presentation with 2 slides."), md);
        assertTrue(md.contains("## Slide 1: Product launch\nPlan for 2027"), md);
        assertTrue(md.contains("## Slide 2: Goals"), md);
        assertTrue(md.contains("- Grow revenue\n  - Europe first\n- Hire five engineers"), md);
        assertTrue(md.contains("| Market | Share |"), md);
        assertTrue(md.indexOf("Hire five engineers") < md.lastIndexOf("Go"), md);
    }

    @Test
    void readToolUsesIt(@TempDir Path dir) throws Exception {
        Files.copy(sample("report.docx").toPath(), dir.resolve("r.docx"), StandardCopyOption.REPLACE_EXISTING);
        Files.write(dir.resolve("old.xls"), "ÐÏ\u0011à".getBytes(StandardCharsets.ISO_8859_1));
        Files.write(dir.resolve("bad.docx"), "not a zip".getBytes(StandardCharsets.UTF_8));
        ReadTool tool = new ReadTool();
        ToolContext ctx = new ToolContext(dir.toString(), (com.termux.agent.core.tool.CommandRunner) null);
        assertTrue(tool.execute(args("r.docx"), ctx).contains("# Quarterly report"));
        String old = tool.execute(args("old.xls"), ctx);
        assertTrue(old.startsWith("Error:") && old.contains("--convert-to xlsx"), old);
        assertTrue(tool.execute(args("bad.docx"), ctx).startsWith("Error: could not read"));
    }

    @Test
    void notAZip(@TempDir Path dir) throws Exception {
        Path p = dir.resolve("x.pptx");
        Files.write(p, new byte[]{1, 2, 3});
        assertThrows(IOException.class, () -> OfficeText.extract(p.toFile(), "pptx"));
        assertFalse(OfficeText.supports("doc"));
    }

    private static JsonObject args(String path) {
        JsonObject o = new JsonObject();
        o.addProperty("path", path);
        return o;
    }
}
