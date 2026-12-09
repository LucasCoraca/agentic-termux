package com.termux.app;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Finds conversations whose title or messages contain every word of a query, ignoring case
 * and accents ("cafe" finds "Café"). Results keep the list order (most recent first).
 */
public final class AgentConversationSearch {

    /** A matching conversation and, when the match is inside a message, a snippet around it. */
    public static final class Result {
        public final AgentConversations.Conversation conversation;
        /** Text around the first match in a message, or null when only the title matched. */
        public final String snippet;
        /** Where the matched word starts and ends inside {@link #snippet}. */
        public final int matchStart;
        public final int matchEnd;

        Result(AgentConversations.Conversation conversation, String snippet, int matchStart, int matchEnd) {
            this.conversation = conversation;
            this.snippet = snippet;
            this.matchStart = matchStart;
            this.matchEnd = matchEnd;
        }
    }

    private static final Pattern MARKS = Pattern.compile("\\p{M}+");
    private static final int CONTEXT = 36;

    private AgentConversationSearch() {
    }

    public static List<Result> search(List<AgentConversations.Conversation> conversations, String query) {
        List<Result> results = new ArrayList<>();
        String[] terms = terms(query);
        if (terms.length == 0) {
            for (AgentConversations.Conversation c : conversations) {
                results.add(new Result(c, null, 0, 0));
            }
            return results;
        }
        for (AgentConversations.Conversation c : conversations) {
            Result r = match(c, terms);
            if (r != null) {
                results.add(r);
            }
        }
        return results;
    }

    private static Result match(AgentConversations.Conversation c, String[] terms) {
        String title = fold(c.title);
        List<String> texts = new ArrayList<>();
        StringBuilder all = new StringBuilder(title);
        for (AgentConversations.Item item : c.items) {
            String text = searchableText(item);
            if (!text.isEmpty()) {
                texts.add(text);
                all.append('\n').append(fold(text));
            }
        }
        String haystack = all.toString();
        for (String t : terms) {
            if (!haystack.contains(t)) {
                return null;
            }
        }
        // Prefer a snippet for a word the title does not already show.
        for (String t : terms) {
            if (title.contains(t)) {
                continue;
            }
            for (String text : texts) {
                Result r = snippet(c, text, t);
                if (r != null) {
                    return r;
                }
            }
        }
        return new Result(c, null, 0, 0);
    }

    private static String searchableText(AgentConversations.Item item) {
        switch (item.type) {
            case "user":
            case "assistant":
                return item.content == null ? "" : item.content;
            case "tool":
                return item.detail == null ? "" : item.detail;
            default:
                return "";
        }
    }

    /** Cuts the text around the term; folding keeps lengths for almost all text, else no snippet. */
    private static Result snippet(AgentConversations.Conversation c, String text, String term) {
        String folded = fold(text);
        int at = folded.indexOf(term);
        if (at < 0) {
            return null;
        }
        if (folded.length() != text.length()) {
            // Folding changed lengths (rare characters): show the start of the message instead.
            String s = oneLine(text.substring(0, Math.min(text.length(), CONTEXT * 3)));
            return new Result(c, s, 0, 0);
        }
        int start = Math.max(0, at - CONTEXT);
        int end = Math.min(text.length(), at + term.length() + CONTEXT * 2);
        // Do not cut words in half.
        while (start > 0 && start < at && !Character.isWhitespace(text.charAt(start - 1))) {
            start++;
        }
        String prefix = start > 0 ? "…" : "";
        String suffix = end < text.length() ? "…" : "";
        String raw = text.substring(start, end);
        String s = prefix + oneLine(raw) + suffix;
        int matchStart = prefix.length() + (at - start);
        return new Result(c, s, matchStart, matchStart + term.length());
    }

    /** Replaces line breaks and tabs with spaces (same length, so match offsets stay valid). */
    private static String oneLine(String s) {
        return s.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
    }

    static String[] terms(String query) {
        String q = fold(query == null ? "" : query).trim();
        return q.isEmpty() ? new String[0] : q.split("\\s+");
    }

    /** Lower case without accents. */
    static String fold(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        String lower = s.toLowerCase(Locale.ROOT);
        // Fast path: plain ASCII needs no normalization.
        boolean ascii = true;
        for (int i = 0; i < lower.length() && ascii; i++) {
            ascii = lower.charAt(i) < 128;
        }
        return ascii ? lower : MARKS.matcher(Normalizer.normalize(lower, Normalizer.Form.NFD)).replaceAll("");
    }
}
