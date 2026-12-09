package com.termux.app.openui;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Splits an assistant message into markdown text and OpenUI programs, which come in
 * {@code ```openui-lang} fences (OpenUI's inline mode). A fence that is not closed yet (the
 * message is still streaming) is a program in progress.
 */
public final class OpenUiSegments {

    public static final class Segment {
        public final boolean ui;
        public final String text;
        /** For programs: whether the closing fence has arrived. */
        public final boolean closed;

        Segment(boolean ui, String text, boolean closed) {
            this.ui = ui;
            this.text = text;
            this.closed = closed;
        }
    }

    private OpenUiSegments() {
    }

    /** True if the message contains an OpenUI fence (cheap check before splitting). */
    public static boolean hasUi(String message) {
        if (message == null) {
            return false;
        }
        int at = message.indexOf("```");
        while (at >= 0) {
            if (isOpening(lineAt(message, at))) {
                return true;
            }
            at = message.indexOf("```", at + 3);
        }
        return false;
    }

    public static List<Segment> split(String message) {
        List<Segment> out = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        StringBuilder program = null;
        // A fence of another language is kept as text, including any "```openui-lang" inside it.
        boolean inOtherFence = false;
        String[] lines = message.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String nl = i < lines.length - 1 ? "\n" : "";
            String trimmed = line.trim();
            if (program != null) {
                if (trimmed.equals("```")) {
                    out.add(new Segment(true, program.toString(), true));
                    program = null;
                } else {
                    program.append(line).append(nl);
                }
            } else if (inOtherFence) {
                text.append(line).append(nl);
                if (trimmed.equals("```")) {
                    inOtherFence = false;
                }
            } else if (isOpening(trimmed)) {
                if (text.length() > 0) {
                    out.add(new Segment(false, text.toString(), true));
                    text.setLength(0);
                }
                program = new StringBuilder();
            } else {
                if (trimmed.startsWith("```")) {
                    inOtherFence = true;
                }
                text.append(line).append(nl);
            }
        }
        if (program != null) {
            out.add(new Segment(true, program.toString(), false));
        } else if (text.length() > 0) {
            out.add(new Segment(false, text.toString(), true));
        }
        return out;
    }

    /** The message with each program replaced by a short note (for copying and speech). */
    public static String withoutUi(String message, String placeholder) {
        if (!hasUi(message)) {
            return message;
        }
        StringBuilder s = new StringBuilder();
        for (Segment seg : split(message)) {
            s.append(seg.ui ? placeholder + "\n" : seg.text);
        }
        return s.toString();
    }

    private static String lineAt(String message, int index) {
        int start = message.lastIndexOf('\n', index) + 1;
        int end = message.indexOf('\n', index);
        return message.substring(start, end < 0 ? message.length() : end).trim();
    }

    private static boolean isOpening(String trimmedLine) {
        if (!trimmedLine.startsWith("```")) {
            return false;
        }
        String lang = trimmedLine.substring(3).trim().toLowerCase(Locale.ROOT);
        return lang.equals("openui-lang") || lang.equals("openui") || lang.equals("openuilang");
    }
}
