package com.termux.app;

import java.util.regex.Pattern;

/** Fixes Markdown the way models write it, before it is rendered. */
public final class AgentMarkdown {

    /** A table's delimiter row: | --- | :---: | (pipes required, so "---" setext lines don't match). */
    private static final Pattern DELIMITER = Pattern.compile("\\|?\\s*:?-+:?\\s*(\\|\\s*:?-+:?\\s*)+\\|?|\\|\\s*:?-+:?\\s*\\|?");

    private AgentMarkdown() {
    }

    /**
     * Puts blank lines around tables. Models often write a table right under a line of text
     * ("**Public (19)**" then "| Repo | …"), which the parser reads as one paragraph showing
     * the pipes; and text right under a table becomes one of its rows. Code blocks are left alone.
     */
    public static String separateTables(String md) {
        if (md == null || md.indexOf('|') < 0 || md.indexOf('-') < 0) {
            return md;
        }
        String[] lines = md.split("\n", -1);
        StringBuilder out = new StringBuilder(md.length() + 16);
        String fence = null;
        boolean inTable = false;
        boolean endsWithTable = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String t = line.trim();
            if (fence != null) {
                if (t.startsWith(fence)) fence = null;
            } else if (t.startsWith("```") || t.startsWith("~~~")) {
                fence = t.substring(0, 3);
                inTable = false;
            } else if (inTable) {
                if (t.isEmpty()) {
                    inTable = false;
                } else if (t.indexOf('|') < 0) {
                    out.append('\n'); // Text after the table is not a row.
                    inTable = false;
                }
            } else if (t.indexOf('|') >= 0 && i + 1 < lines.length && DELIMITER.matcher(lines[i + 1].trim()).matches()) {
                if (i > 0 && !lines[i - 1].trim().isEmpty()) out.append('\n');
                inTable = true;
            }
            out.append(line);
            if (i < lines.length - 1) out.append('\n');
            if (!t.isEmpty()) endsWithTable = inTable && fence == null;
        }
        if (endsWithTable) {
            // A text view doesn't add line spacing under its last line, which cuts the last
            // row of a table that ends the text: give it an (invisible) line to stand on.
            out.append(out.charAt(out.length() - 1) == '\n' ? "\n\u00A0" : "\n\n\u00A0");
        }
        return out.toString();
    }
}
