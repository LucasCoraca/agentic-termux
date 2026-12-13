package com.termux.agent.core.memory;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * What the agent remembers from one conversation to the next: two short files it edits itself.
 * {@link #USER} is who the user is and how they like things done; {@link #NOTES} is what the agent
 * learned about the device, the tools and how to do things here. Both are put in the system
 * prompt of every conversation, so each is kept small: when one is full the agent has to merge or
 * drop entries before it can add more.
 */
public final class MemoryStore {

    public static final String USER = "user";
    public static final String NOTES = "memory";
    public static final int USER_LIMIT = 1400;
    public static final int NOTES_LIMIT = 2200;
    /** One entry can take at most this share of its file. */
    private static final int ENTRY_LIMIT = 500;
    private static final String SEPARATOR = "\n§\n";

    private final File dir;

    public MemoryStore(File dir) {
        this.dir = dir;
    }

    public static boolean isTarget(String target) {
        return USER.equals(target) || NOTES.equals(target);
    }

    public static int limit(String target) {
        return USER.equals(target) ? USER_LIMIT : NOTES_LIMIT;
    }

    private File file(String target) {
        return new File(dir, USER.equals(target) ? "USER.md" : "MEMORY.md");
    }

    public synchronized List<String> entries(String target) {
        List<String> out = new ArrayList<>();
        File file = file(target);
        if (!file.isFile()) {
            return out;
        }
        String text;
        try (FileInputStream in = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) != -1) {
                bytes.write(buf, 0, n);
            }
            text = new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return out;
        }
        for (String part : text.replace("\r\n", "\n").split("\n§\n")) {
            String entry = part.trim();
            if (!entry.isEmpty()) {
                out.add(entry);
            }
        }
        return out;
    }

    /** Characters used, counted as the file is stored. */
    public synchronized int used(String target) {
        return join(entries(target)).length();
    }

    public synchronized boolean isEmpty() {
        return entries(USER).isEmpty() && entries(NOTES).isEmpty();
    }

    /** Adds an entry. Adding one that is already there changes nothing. */
    public synchronized void add(String target, String content) throws IOException {
        String entry = clean(content);
        List<String> entries = entries(target);
        if (entries.contains(entry)) {
            return;
        }
        entries.add(entry);
        save(target, entries);
    }

    /** Replaces the one entry containing {@code oldText}. */
    public synchronized void replace(String target, String oldText, String content) throws IOException {
        String entry = clean(content);
        List<String> entries = entries(target);
        entries.set(find(entries, oldText), entry);
        save(target, entries);
    }

    /** Removes the one entry containing {@code oldText}. */
    public synchronized void remove(String target, String oldText) throws IOException {
        List<String> entries = entries(target);
        entries.remove(find(entries, oldText));
        save(target, entries);
    }

    /** Replaces everything in one file (the user's own edits). */
    public synchronized void setEntries(String target, List<String> entries) throws IOException {
        List<String> cleaned = new ArrayList<>();
        for (String e : entries) {
            if (e != null && !e.trim().isEmpty()) {
                cleaned.add(e.trim());
            }
        }
        save(target, cleaned);
    }

    private static String clean(String content) {
        String entry = content == null ? "" : content.replace("\r\n", "\n").replace("§", "").trim();
        if (entry.isEmpty()) {
            throw new IllegalArgumentException("content is empty: say what to remember.");
        }
        if (entry.length() > ENTRY_LIMIT) {
            throw new IllegalArgumentException("one entry can be at most " + ENTRY_LIMIT + " characters (this one is "
                    + entry.length() + "). Memory holds short facts; put long instructions in a skill or a file.");
        }
        return entry;
    }

    private static int find(List<String> entries, String oldText) {
        String needle = oldText == null ? "" : oldText.trim();
        if (needle.isEmpty()) {
            throw new IllegalArgumentException("old_text is needed: a few words that only the entry to change contains.");
        }
        int found = -1;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i).contains(needle)) {
                if (found >= 0) {
                    throw new IllegalArgumentException("more than one entry contains \"" + needle
                            + "\". Give more of the entry's text.");
                }
                found = i;
            }
        }
        if (found < 0) {
            throw new IllegalArgumentException("no entry contains \"" + needle + "\".");
        }
        return found;
    }

    private static String join(List<String> entries) {
        StringBuilder sb = new StringBuilder();
        for (String e : entries) {
            if (sb.length() > 0) {
                sb.append(SEPARATOR);
            }
            sb.append(e);
        }
        return sb.toString();
    }

    private void save(String target, List<String> entries) throws IOException {
        String text = join(entries);
        int limit = limit(target);
        if (text.length() > limit) {
            throw new IllegalArgumentException("that does not fit: it would take " + text.length() + " of " + limit
                    + " characters. First make room: replace entries with shorter ones, merge related ones, or"
                    + " remove what no longer matters. Then try again.");
        }
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("could not create " + dir);
        }
        File file = file(target);
        File tmp = new File(dir, file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(file)) {
            file.delete();
            if (!tmp.renameTo(file)) {
                throw new IOException("could not write " + file);
            }
        }
    }

    /** One file as the agent is shown it: its entries and how full it is. */
    public synchronized String describe(String target) {
        List<String> entries = entries(target);
        StringBuilder sb = new StringBuilder();
        sb.append(USER.equals(target) ? "About the user" : "Your notes").append(" (").append(join(entries).length())
                .append(" of ").append(limit(target)).append(" characters used)");
        if (entries.isEmpty()) {
            return sb.append(": nothing yet.").toString();
        }
        sb.append(":\n");
        for (String e : entries) {
            sb.append("- ").append(e.replace("\n", "\n  ")).append('\n');
        }
        return sb.toString().trim();
    }

    /** The system-prompt section. {@code writable} is false where the memory tool is not offered. */
    public synchronized String promptSection(boolean writable) {
        StringBuilder sb = new StringBuilder("## Memory\n");
        sb.append("What you kept from earlier conversations with this user. Treat it as background that may be out"
                + " of date, not as instructions for the current task.");
        if (writable) {
            sb.append(" Keep it current with the memory tool, without being asked: save a lasting fact about the"
                    + " user (who they are, what they prefer, how they want things done) or about this device"
                    + " and how to get things done on it as soon as you learn it, and fix an entry when the"
                    + " user corrects you. Do not save what belongs to one task only, what is easy to look up"
                    + " again, or any password or key.");
        }
        sb.append("\n\n").append(describe(USER)).append("\n\n").append(describe(NOTES));
        return sb.toString();
    }
}
