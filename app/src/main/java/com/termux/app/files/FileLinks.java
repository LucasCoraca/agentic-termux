package com.termux.app.files;

import java.io.File;
import java.net.URLDecoder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads file references the agent writes in its replies: Markdown links ({@code [x](src/a.py)})
 * and inline code ({@code `src/a.py:42`}), relative to the working directory, absolute, or
 * under "~". An optional line comes as ":42", ":42:7" or "#L42".
 */
public final class FileLinks {

    /** A file (or folder) and the line to show (0: none). */
    public static final class Target {
        public final File file;
        public final int line;

        Target(File file, int line) {
            this.file = file;
            this.line = line;
        }
    }

    private static final Pattern SCHEME = Pattern.compile("^([a-zA-Z][a-zA-Z0-9+.-]*):(.*)$", Pattern.DOTALL);
    private static final Pattern LINE = Pattern.compile("^(.*?)(?:#L(\\d+)(?:-L?\\d+)?|:(\\d+)(?::\\d+)?(?:-\\d+)?)$");
    /** Things in inline code that are not paths: spaces, quotes, operators, calls. */
    private static final Pattern NOT_PATH = Pattern.compile("[\\s\"'`<>|;,(){}\\[\\]=*$?!&^%@]");
    private static final Pattern HAS_EXTENSION = Pattern.compile(".*[^./][.][A-Za-z0-9_-]{1,12}(?::\\d+(?::\\d+)?)?$");

    private FileLinks() {
    }

    /**
     * The file a link points to, or null for a web (or other app) link. Does not check that the
     * file exists.
     */
    public static Target parse(String link, String workDir, String home) {
        if (link == null) {
            return null;
        }
        String s = link.trim();
        if (s.isEmpty() || s.length() > 1024) {
            return null;
        }
        if (s.startsWith("file://")) {
            s = s.substring("file://".length());
        } else {
            Matcher m = SCHEME.matcher(s);
            // "app.py:12" is a file and a line, not a scheme.
            if (m.matches() && !(m.group(1).indexOf('.') > 0 && m.group(2).length() > 0
                    && Character.isDigit(m.group(2).charAt(0)))) {
                return null;
            }
        }
        if (s.indexOf('%') >= 0) {
            try {
                s = URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
            } catch (Exception ignored) {
                // Not encoded after all.
            }
        }
        int line = 0;
        Matcher lm = LINE.matcher(s);
        if (lm.matches() && !lm.group(1).isEmpty()) {
            String n = lm.group(2) != null ? lm.group(2) : lm.group(3);
            try {
                line = Integer.parseInt(n);
            } catch (NumberFormatException ignored) {
                line = 0;
            }
            s = lm.group(1);
        }
        if (s.startsWith("./")) {
            s = s.substring(2);
        }
        File file;
        if (s.equals("~")) {
            file = new File(home);
        } else if (s.startsWith("~/")) {
            file = new File(home, s.substring(2));
        } else if (s.startsWith("/")) {
            file = new File(s);
        } else {
            file = new File(workDir, s);
        }
        return new Target(normalize(file), Math.max(0, line));
    }

    /** Whether inline code text could be a path (checked against the disk afterwards). */
    public static boolean looksLikePath(String s) {
        if (s == null || s.length() < 2 || s.length() > 300 || s.startsWith("-") || s.startsWith("http")) {
            return false;
        }
        if (NOT_PATH.matcher(s).find()) {
            return false;
        }
        return s.indexOf('/') >= 0 || s.startsWith("~") || HAS_EXTENSION.matcher(s).matches();
    }

    /** Whether {@code file} is {@code dir} or inside it. */
    public static boolean isInside(File file, File dir) {
        String f = file.getAbsolutePath(), d = dir.getAbsolutePath();
        return f.equals(d) || f.startsWith(d.endsWith("/") ? d : d + "/");
    }

    /** The path relative to {@code dir} when inside it, else absolute. */
    public static String relative(File file, File dir) {
        String f = file.getAbsolutePath(), d = dir.getAbsolutePath();
        if (f.equals(d)) {
            return ".";
        }
        String prefix = d.endsWith("/") ? d : d + "/";
        return f.startsWith(prefix) ? f.substring(prefix.length()) : f;
    }

    /** Resolves "." and ".." (without java.nio, which needs Android 8). */
    static File normalize(File f) {
        String[] parts = f.getAbsolutePath().split("/");
        java.util.ArrayDeque<String> out = new java.util.ArrayDeque<>();
        for (String p : parts) {
            if (p.isEmpty() || p.equals(".")) {
                continue;
            }
            if (p.equals("..")) {
                out.pollLast();
            } else {
                out.addLast(p);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String p : out) {
            sb.append('/').append(p);
        }
        return new File(sb.length() == 0 ? "/" : sb.toString());
    }
}
