package com.termux.agent.core.skill;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Finds skills: every {@code <root>/<folder>/SKILL.md}. Later roots override earlier ones by name. */
public final class SkillLoader {

    private SkillLoader() {
    }

    public static List<Skill> load(Collection<File> roots) {
        Map<String, Skill> byName = new LinkedHashMap<>();
        for (File root : roots) {
            File[] dirs = root == null ? null : root.listFiles(File::isDirectory);
            if (dirs == null) {
                continue;
            }
            Arrays.sort(dirs);
            for (File dir : dirs) {
                File file = skillFile(dir);
                if (file == null) {
                    continue;
                }
                try {
                    Skill skill = parse(dir, file);
                    byName.put(skill.name.toLowerCase(Locale.ROOT), skill);
                } catch (IOException ignored) {
                }
            }
        }
        return new ArrayList<>(byName.values());
    }

    static File skillFile(File dir) {
        for (String name : new String[]{"SKILL.md", "skill.md", "Skill.md"}) {
            File f = new File(dir, name);
            if (f.isFile()) {
                return f;
            }
        }
        return null;
    }

    /** Reads a UTF-8 file (java.nio.file is not available on older Android). */
    static String read(File file) throws IOException {
        try (java.io.InputStream in = new java.io.FileInputStream(file)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static Skill parse(File dir, File file) throws IOException {
        String text = SkillLoader.read(file);
        Map<String, String> meta = frontmatter(text);
        String name = meta.get("name");
        if (name == null || name.trim().isEmpty()) {
            name = dir.getName();
        }
        String description = meta.get("description");
        if (description == null || description.trim().isEmpty()) {
            description = firstParagraph(stripFrontmatter(text));
        }
        return new Skill(name.trim(), description.trim().replaceAll("\\s+", " "), dir, file);
    }

    /** Top-level scalar keys of a YAML frontmatter block (quotes, | and > block scalars). */
    static Map<String, String> frontmatter(String text) {
        Map<String, String> out = new LinkedHashMap<>();
        String normalized = text.replace("\r\n", "\n");
        if (normalized.startsWith("﻿")) {
            normalized = normalized.substring(1);
        }
        if (!normalized.startsWith("---\n")) {
            return out;
        }
        int end = normalized.indexOf("\n---", 4);
        if (end < 0) {
            return out;
        }
        String[] lines = normalized.substring(4, end).split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty() || Character.isWhitespace(line.charAt(0)) || line.startsWith("#")) {
                continue;
            }
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String key = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            if (value.equals("|") || value.equals(">") || value.matches("[|>][+-]?")) {
                boolean folded = value.startsWith(">");
                StringBuilder sb = new StringBuilder();
                while (i + 1 < lines.length && (lines[i + 1].isEmpty() || Character.isWhitespace(lines[i + 1].charAt(0)))) {
                    i++;
                    if (sb.length() > 0) {
                        sb.append(folded ? " " : "\n");
                    }
                    sb.append(lines[i].trim());
                }
                value = sb.toString().trim();
            } else if (value.length() >= 2 && ((value.startsWith("\"") && value.endsWith("\""))
                    || (value.startsWith("'") && value.endsWith("'")))) {
                value = value.substring(1, value.length() - 1);
                if (line.substring(colon + 1).trim().startsWith("\"")) {
                    value = value.replace("\\\"", "\"").replace("\\n", "\n");
                } else {
                    value = value.replace("''", "'");
                }
            } else {
                // Plain scalar; may continue on more-indented lines.
                StringBuilder sb = new StringBuilder(value);
                while (i + 1 < lines.length && !lines[i + 1].isEmpty() && Character.isWhitespace(lines[i + 1].charAt(0))
                        && !lines[i + 1].trim().startsWith("-") && !lines[i + 1].trim().contains(": ")) {
                    i++;
                    sb.append(' ').append(lines[i].trim());
                }
                value = sb.toString();
            }
            out.put(key, value);
        }
        return out;
    }

    static String stripFrontmatter(String text) {
        String normalized = text.replace("\r\n", "\n");
        if (normalized.startsWith("﻿")) {
            normalized = normalized.substring(1);
        }
        if (!normalized.startsWith("---\n")) {
            return normalized;
        }
        int end = normalized.indexOf("\n---", 4);
        if (end < 0) {
            return normalized;
        }
        int after = normalized.indexOf('\n', end + 4);
        return after < 0 ? "" : normalized.substring(after + 1);
    }

    private static String firstParagraph(String body) {
        for (String para : body.split("\n\\s*\n")) {
            String p = para.trim();
            if (!p.isEmpty() && !p.startsWith("#")) {
                return p.length() > 300 ? p.substring(0, 300) + "…" : p;
            }
        }
        return "";
    }

    /** System-prompt section listing the skills, or "" when there are none. */
    public static String systemPromptSection(List<Skill> skills) {
        if (skills.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("## Skills\n")
                .append("Skills are folders of expert instructions, scripts and resources. When a request matches a ")
                .append("skill's description, call the `skill` tool with its name BEFORE starting, then follow the ")
                .append("instructions it returns. Do not load skills that are not relevant.\n\n")
                .append("Available skills:\n");
        for (Skill s : skills) {
            String d = s.description.length() > 400 ? s.description.substring(0, 400) + "…" : s.description;
            sb.append("- ").append(s.name).append(": ").append(d).append('\n');
        }
        return sb.toString().trim();
    }

    /**
     * Expands "/skill-name rest of message" into a prompt carrying the skill's instructions.
     * Returns null when the prompt is not a skill command.
     */
    public static String expandCommand(String prompt, List<Skill> skills) throws IOException {
        if (prompt == null) {
            return null;
        }
        String trimmed = prompt.trim();
        if (!trimmed.startsWith("/") || trimmed.length() < 2) {
            return null;
        }
        int space = indexOfWhitespace(trimmed);
        String command = (space < 0 ? trimmed.substring(1) : trimmed.substring(1, space)).toLowerCase(Locale.ROOT);
        String rest = space < 0 ? "" : trimmed.substring(space).trim();
        for (Skill s : skills) {
            if (s.name.toLowerCase(Locale.ROOT).equals(command)) {
                return "The user invoked the \"" + s.name + "\" skill. Follow its instructions.\n\n"
                        + s.render() + "\n---\nUser request: " + (rest.isEmpty() ? "(none; apply the skill)" : rest);
            }
        }
        return null;
    }

    private static int indexOfWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return i;
            }
        }
        return -1;
    }
}
