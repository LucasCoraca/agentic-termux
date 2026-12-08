package com.termux.agent.core.skill;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** An Agent Skill: a folder with a SKILL.md (YAML frontmatter + markdown instructions). */
public final class Skill {

    public final String name;
    public final String description;
    public final File dir;
    public final File file;

    public Skill(String name, String description, File dir, File file) {
        this.name = name;
        this.description = description;
        this.dir = dir;
        this.file = file;
    }

    /** The instructions (SKILL.md without its frontmatter). */
    public String body() throws IOException {
        String text = SkillLoader.read(file);
        return SkillLoader.stripFrontmatter(text).trim();
    }

    /** Other files bundled with the skill (relative paths), for the model to read when needed. */
    public List<String> resources(int max) {
        List<String> out = new ArrayList<>();
        collect(dir, "", out, max, 0);
        return out;
    }

    private void collect(File folder, String prefix, List<String> out, int max, int depth) {
        File[] children = folder.listFiles();
        if (children == null || depth > 3) {
            return;
        }
        Arrays.sort(children);
        for (File c : children) {
            if (out.size() >= max) {
                return;
            }
            if (c.getName().startsWith(".") || c.equals(file)) {
                continue;
            }
            String rel = prefix + c.getName();
            if (c.isDirectory()) {
                collect(c, rel + "/", out, max, depth + 1);
            } else {
                out.add(rel);
            }
        }
    }

    /** What the {@code skill} tool returns / what a /command injects. */
    public String render() throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("# Skill: ").append(name).append("\n");
        sb.append("Base directory: ").append(dir.getAbsolutePath())
                .append(" (relative paths in these instructions are relative to it)\n\n");
        sb.append(body()).append('\n');
        List<String> files = resources(60);
        if (!files.isEmpty()) {
            sb.append("\nBundled files (read them only when the instructions call for it):\n");
            for (String f : files) {
                sb.append("- ").append(f).append('\n');
            }
        }
        return sb.toString();
    }
}
