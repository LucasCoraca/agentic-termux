package com.termux.agent.core.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SkillLoaderTest {

    @TempDir
    File tmp;

    private void write(File f, String text) throws IOException {
        f.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void loadsSkillsWithFrontmatter() throws Exception {
        File root = new File(tmp, "skills");
        write(new File(root, "pdf/SKILL.md"), "---\nname: pdf\ndescription: \"Work with PDF files: merge, split.\"\nlicense: MIT\n---\n\n# PDF\nUse scripts/merge.py.\n");
        write(new File(root, "pdf/scripts/merge.py"), "print('hi')\n");
        write(new File(root, "folded/SKILL.md"), "---\nname: folded\ndescription: >\n  First line\n  second line.\nmetadata:\n  version: 1\n---\nBody\n");
        write(new File(root, "nofront/SKILL.md"), "# Title\n\nDoes neat things.\n");
        new File(root, "empty").mkdirs();
        List<Skill> skills = SkillLoader.load(Collections.singletonList(root));
        assertEquals(3, skills.size());
        Skill pdf = skills.get(2);
        assertEquals("pdf", pdf.name);
        assertEquals("Work with PDF files: merge, split.", pdf.description);
        assertEquals("# PDF\nUse scripts/merge.py.", pdf.body());
        assertEquals(Collections.singletonList("scripts/merge.py"), pdf.resources(10));
        assertEquals("First line second line.", skills.get(0).description);
        assertEquals("nofront", skills.get(1).name);
        assertEquals("Does neat things.", skills.get(1).description);
    }

    @Test
    void laterRootsOverrideByName() throws Exception {
        File a = new File(tmp, "a");
        File b = new File(tmp, "b");
        write(new File(a, "x/SKILL.md"), "---\nname: x\ndescription: old\n---\n");
        write(new File(b, "x/SKILL.md"), "---\nname: x\ndescription: new\n---\n");
        List<Skill> skills = SkillLoader.load(Arrays.asList(a, b, new File(tmp, "missing")));
        assertEquals(1, skills.size());
        assertEquals("new", skills.get(0).description);
    }

    @Test
    void toolPromptAndCommand() throws Exception {
        File root = new File(tmp, "s");
        write(new File(root, "review/SKILL.md"), "---\nname: review\ndescription: Review code changes\n---\nCheck the diff.\n");
        List<Skill> skills = SkillLoader.load(Collections.singletonList(root));
        String section = SkillLoader.systemPromptSection(skills);
        assertTrue(section.contains("- review: Review code changes"));
        assertEquals("", SkillLoader.systemPromptSection(Collections.<Skill>emptyList()));

        SkillTool tool = new SkillTool(skills);
        JsonObject args = new JsonObject();
        args.addProperty("name", "Review");
        String out = tool.execute(args, null);
        assertTrue(out.contains("Check the diff."), out);
        assertTrue(out.contains("Base directory: "), out);
        args.addProperty("name", "nope");
        assertTrue(tool.execute(args, null).startsWith("Error: no skill named"));

        String expanded = SkillLoader.expandCommand("/review the last commit", skills);
        assertTrue(expanded.contains("Check the diff."));
        assertTrue(expanded.endsWith("User request: the last commit"));
        assertNull(SkillLoader.expandCommand("/compact", skills));
        assertNull(SkillLoader.expandCommand("hello", skills));
    }
}
