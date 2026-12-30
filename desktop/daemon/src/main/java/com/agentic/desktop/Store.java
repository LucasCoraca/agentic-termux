package com.agentic.desktop;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Conversations on disk, one file each. Only their headers are kept in memory for the list;
 * a conversation is read when it is opened and dropped again by {@link #trim}.
 */
final class Store {

    private final Path dir;
    private final Gson gson = new Gson();
    private final Map<String, JsonObject> headers = new HashMap<>();
    private final Map<String, Conversation> loaded = new HashMap<>();
    private final Object saving = new Object();
    private final Set<Conversation> dirty = new HashSet<>();

    Store(Path data) throws IOException {
        this.dir = data.resolve("conversations");
        Dirs.makePrivate(data);
        Dirs.makePrivate(dir);
        readHeaders();
    }

    private Path index() {
        return dir.resolveSibling("index.json");
    }

    private Path file(String id) {
        return dir.resolve(id + ".json");
    }

    /** From the index, checked against the files so a lost or stale index heals itself. */
    private void readHeaders() throws IOException {
        Map<String, JsonObject> indexed = new HashMap<>();
        try {
            for (JsonElement e : JsonParser.parseString(Files.readString(index())).getAsJsonArray()) {
                indexed.put(e.getAsJsonObject().get("id").getAsString(), e.getAsJsonObject());
            }
        } catch (IOException | RuntimeException ignored) {
            // Rebuilt below.
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(dir, "*.json")) {
            for (Path file : files) {
                String name = file.getFileName().toString();
                String id = name.substring(0, name.length() - ".json".length());
                JsonObject header = indexed.get(id);
                if (header == null) {
                    try {
                        header = read(file).header();
                    } catch (IOException | RuntimeException e) {
                        System.err.println("skipping unreadable conversation " + file + ": " + e);
                        continue;
                    }
                }
                headers.put(id, header);
            }
        }
    }

    private Conversation read(Path file) throws IOException {
        Conversation c = gson.fromJson(Files.readString(file), Conversation.class);
        if (c == null || c.id == null) {
            throw new IOException("not a conversation");
        }
        if (c.items == null) {
            c.items = new ArrayList<>();
        }
        for (Conversation.Item item : c.items) {
            if ("running".equals(item.status)) {
                item.status = "stopped"; // Its run ended with an earlier daemon.
            }
        }
        return c;
    }

    synchronized Conversation create(String workDir, String mode) {
        Conversation c = new Conversation();
        c.id = UUID.randomUUID().toString();
        c.workDir = workDir;
        c.mode = Conversation.FREE.equals(mode) ? Conversation.FREE : Conversation.ASK;
        c.createdAt = c.updatedAt = System.currentTimeMillis();
        loaded.put(c.id, c);
        headers.put(c.id, c.header());
        dirty.add(c);
        return c;
    }

    synchronized Conversation get(String id) throws IOException {
        Conversation c = loaded.get(id);
        if (c == null) {
            if (id == null || !headers.containsKey(id)) {
                throw new IOException("no such conversation");
            }
            c = read(file(id));
            loaded.put(id, c);
        }
        return c;
    }

    synchronized void delete(String id) throws IOException {
        Conversation c = loaded.remove(id);
        dirty.remove(c);
        if (headers.remove(id) != null) {
            Files.deleteIfExists(file(id));
            writeIndex();
        }
    }

    /** Newest first. */
    synchronized List<JsonObject> list() {
        List<JsonObject> list = new ArrayList<>(headers.values());
        list.sort(Comparator.comparingLong((JsonObject o) -> o.get("updatedAt").getAsLong()).reversed());
        return list;
    }

    /** Call with the conversation's monitor held. */
    void changed(Conversation c) {
        JsonObject header = c.header();
        synchronized (this) {
            if (headers.containsKey(c.id)) {
                headers.put(c.id, header);
                dirty.add(c);
            }
        }
    }

    /** Writes what changed since the last call. */
    void flush() {
        // One at a time: whoever comes second, at the end of the process above all, waits for what is being written.
        synchronized (saving) {
            flushNow();
        }
    }

    private void flushNow() {
        List<Conversation> work;
        synchronized (this) {
            if (dirty.isEmpty()) {
                return;
            }
            work = new ArrayList<>(dirty);
            dirty.clear();
        }
        for (Conversation c : work) {
            String json;
            synchronized (c) {
                json = gson.toJson(c);
            }
            synchronized (this) {
                if (!headers.containsKey(c.id)) {
                    continue; // Deleted meanwhile.
                }
                try {
                    Dirs.write(file(c.id), json);
                } catch (IOException e) {
                    System.err.println("could not save conversation " + c.id + ": " + e);
                    dirty.add(c);
                }
            }
        }
        synchronized (this) {
            try {
                writeIndex();
            } catch (IOException e) {
                System.err.println("could not save the conversation index: " + e);
            }
        }
    }

    private void writeIndex() throws IOException {
        JsonArray array = new JsonArray();
        headers.values().forEach(array::add);
        Dirs.write(index(), array.toString());
    }

    /** Forgets loaded conversations that are saved and not in {@code keep}. */
    synchronized void trim(Set<String> keep) {
        loaded.values().removeIf(c -> !dirty.contains(c) && !keep.contains(c.id));
    }

    /** Conversations whose title or messages contain {@code query}, with the text around the match. */
    List<JsonObject> search(String query) {
        String needle = fold(query.trim());
        List<JsonObject> found = new ArrayList<>();
        if (needle.isEmpty()) {
            return found;
        }
        flush();
        for (JsonObject header : list()) {
            String snippet = null;
            boolean match = fold(header.get("title").getAsString()).contains(needle);
            try {
                for (Conversation.Item item : read(file(header.get("id").getAsString())).items) {
                    boolean message = Conversation.Item.USER.equals(item.type) || Conversation.Item.ASSISTANT.equals(item.type);
                    if (message && item.content != null && (snippet = snippet(item.content, needle)) != null) {
                        break;
                    }
                }
            } catch (IOException | RuntimeException e) {
                // Its title still counts.
            }
            if (match || snippet != null) {
                JsonObject o = header.deepCopy();
                if (snippet != null) {
                    o.addProperty("snippet", snippet);
                }
                found.add(o);
            }
        }
        return found;
    }

    /** Conversations that have every word, in the title or a message; all of them without words. */
    List<JsonObject> find(String[] words) {
        List<JsonObject> found = new ArrayList<>();
        flush();
        for (JsonObject header : list()) {
            JsonObject o = header.deepCopy();
            if (words.length > 0) {
                String title = fold(header.get("title").getAsString());
                List<String> texts = new ArrayList<>();
                try {
                    for (Conversation.Item item : read(file(header.get("id").getAsString())).items) {
                        String text = Conversation.Item.TOOL.equals(item.type) ? item.args : item.content;
                        if (text != null) {
                            texts.add(text);
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    // Its title still counts.
                }
                if (!Args.contains(title + "\n" + String.join("\n", texts), words)) {
                    continue;
                }
                // Around a word the title does not already show.
                java.util.Arrays.stream(words).filter(w -> !title.contains(w))
                        .flatMap(w -> texts.stream().map(t -> snippet(t, w))).filter(java.util.Objects::nonNull).findFirst()
                        .ifPresent(s -> o.addProperty("snippet", s));
            }
            found.add(o);
        }
        return found;
    }

    private static String snippet(String content, String needle) {
        String flat = Normalizer.normalize(content.replaceAll("\\s+", " "), Normalizer.Form.NFC);
        String folded = fold(flat);
        int at = folded.indexOf(needle);
        if (at < 0) {
            return null;
        }
        if (folded.length() != flat.length()) {
            flat = folded; // Positions only line up in the folded text.
        }
        int from = Math.max(0, at - 30);
        int to = Math.min(flat.length(), at + needle.length() + 60);
        return (from > 0 ? "…" : "") + flat.substring(from, to).trim() + (to < flat.length() ? "…" : "");
    }

    /** Lower case without accents. */
    static String fold(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
    }
}
