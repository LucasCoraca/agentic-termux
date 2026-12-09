package com.termux.agent.core.plugin;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.tool.CommandOutputListener;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * A plugin repository: an {@code index.json} on any static web server (a GitHub repo's raw
 * files work) listing plugins and their files, which are downloaded next to it.
 *
 * <pre>
 * {"name": "My plugins",
 *  "plugins": [{"id": "slack", "name": "Slack", "version": "1.0.0", "description": "…",
 *               "author": "…", "icon": "slack/icon.png", "path": "slack",
 *               "files": [{"path": "plugin.json", "sha256": "…"}, {"path": "send.sh", "sha256": "…"}]}]}
 * </pre>
 * Paths are relative to the index; every file is checked against its SHA-256 when present.
 */
public final class PluginRepo {

    private static final Pattern FILE_PATH = Pattern.compile("[A-Za-z0-9._@+-]+(/[A-Za-z0-9._@+-]+)*");
    private static final long MAX_FILE = 30L << 20;
    private static final long MAX_TOTAL = 80L << 20;
    private static final int MAX_FILES = 300;

    public static final class FileRef {
        public final String path;
        public final String sha256;

        FileRef(String path, String sha256) {
            this.path = path;
            this.sha256 = sha256;
        }
    }

    public static final class Entry {
        public final String repoUrl;
        public final String repoName;
        public final String id;
        public final String name;
        public final String version;
        public final String description;
        public final String author;
        public final String homepage;
        /** Absolute URL of the icon, or "". */
        public final String iconUrl;
        /** Absolute URL of the plugin's folder, ending in "/". */
        public final String baseUrl;
        public final List<FileRef> files;

        Entry(String repoUrl, String repoName, String id, String name, String version, String description, String author,
              String homepage, String iconUrl, String baseUrl, List<FileRef> files) {
            this.repoUrl = repoUrl;
            this.repoName = repoName;
            this.id = id;
            this.name = name;
            this.version = version;
            this.description = description;
            this.author = author;
            this.homepage = homepage;
            this.iconUrl = iconUrl;
            this.baseUrl = baseUrl;
            this.files = files;
        }
    }

    public final String url;
    public final String name;
    public final List<Entry> plugins;

    private PluginRepo(String url, String name, List<Entry> plugins) {
        this.url = url;
        this.name = name;
        this.plugins = plugins;
    }

    public static PluginRepo fetch(OkHttpClient http, String url) throws IOException {
        Request request = new Request.Builder().url(url).header("Cache-Control", "no-cache").build();
        try (Response response = http.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code());
            ResponseBody body = response.body();
            if (body == null) throw new IOException("empty response");
            return parse(url, body.string());
        }
    }

    /** Parses an index; throws IOException with a readable message. */
    public static PluginRepo parse(String url, String json) throws IOException {
        JsonObject root;
        try {
            root = JsonParser.parseString(json).getAsJsonObject();
        } catch (RuntimeException e) {
            throw new IOException("not a plugin index (invalid JSON): " + url);
        }
        String repoName = PluginManifest.str(root, "name", URI.create(url).getHost() == null ? url : URI.create(url).getHost());
        List<Entry> entries = new ArrayList<>();
        for (JsonElement e : PluginManifest.array(root, "plugins")) {
            if (!e.isJsonObject()) continue;
            JsonObject p = e.getAsJsonObject();
            String id = PluginManifest.str(p, "id", "");
            if (!PluginManifest.ID.matcher(id).matches()) continue;
            String path = PluginManifest.str(p, "path", id);
            if (!FILE_PATH.matcher(path).matches() || path.contains("..")) continue;
            String base = resolve(url, path + "/");
            List<FileRef> files = new ArrayList<>();
            boolean valid = true;
            for (JsonElement f : PluginManifest.array(p, "files")) {
                String fp = f.isJsonObject() ? PluginManifest.str(f.getAsJsonObject(), "path", "") : f.getAsString();
                String sha = f.isJsonObject() ? PluginManifest.str(f.getAsJsonObject(), "sha256", "") : "";
                if (!safePath(fp)) {
                    valid = false;
                    break;
                }
                files.add(new FileRef(fp, sha.toLowerCase(Locale.ROOT)));
            }
            if (!valid) continue;
            if (files.isEmpty()) files.add(new FileRef("plugin.json", ""));
            String icon = PluginManifest.str(p, "icon", "");
            entries.add(new Entry(url, repoName, id, PluginManifest.str(p, "name", id), PluginManifest.str(p, "version", "0"),
                    PluginManifest.str(p, "description", ""), PluginManifest.str(p, "author", ""),
                    PluginManifest.str(p, "homepage", ""), icon.isEmpty() ? "" : resolve(url, icon), base,
                    Collections.unmodifiableList(files)));
        }
        return new PluginRepo(url, repoName, Collections.unmodifiableList(entries));
    }

    static boolean safePath(String p) {
        return p != null && FILE_PATH.matcher(p).matches() && !p.contains("..") && !p.startsWith("/");
    }

    static String resolve(String base, String relative) {
        try {
            return URI.create(base).resolve(relative).toString();
        } catch (IllegalArgumentException e) {
            return relative;
        }
    }

    /**
     * Downloads a plugin into {@code plugins.dir()/<id>}, replacing an older version but keeping
     * its settings. Setup is not run here (see {@link Plugins#runSetup}).
     */
    public static void download(OkHttpClient http, Entry entry, Plugins plugins, CommandOutputListener log) throws IOException {
        if (entry.files.size() > MAX_FILES) throw new IOException("too many files (" + entry.files.size() + ")");
        File root = plugins.dir();
        if (!root.isDirectory() && !root.mkdirs()) throw new IOException("cannot create " + root);
        File staging = new File(root, ".staging-" + entry.id);
        Plugins.deleteRecursively(staging);
        long total = 0;
        try {
            for (FileRef f : entry.files) {
                if (log != null) log.onOutput("Downloading " + f.path + "\n");
                File target = new File(staging, f.path);
                File parent = target.getParentFile();
                if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("cannot create " + parent);
                total += fetchFile(http, resolve(entry.baseUrl, f.path), target, f.sha256, MAX_TOTAL - total);
                String name = target.getName();
                if (!name.endsWith(".json") && !name.endsWith(".png") && !name.endsWith(".md") && !name.endsWith(".txt")) {
                    //noinspection ResultOfMethodCallIgnored
                    target.setExecutable(true, true);
                }
            }
            PluginManifest m = PluginManifest.parse(Plugins.read(new File(staging, "plugin.json")));
            if (!m.id.equals(entry.id)) throw new IOException("plugin.json says id \"" + m.id + "\", the index \"" + entry.id + "\"");
        } catch (IOException | IllegalArgumentException e) {
            Plugins.deleteRecursively(staging);
            throw e instanceof IOException ? (IOException) e : new IOException(e.getMessage());
        }
        File dir = new File(root, entry.id);
        File old = new File(root, ".old-" + entry.id);
        Plugins.deleteRecursively(old);
        if (dir.exists() && !dir.renameTo(old)) throw new IOException("cannot replace " + dir);
        if (!staging.renameTo(dir)) {
            //noinspection ResultOfMethodCallIgnored
            old.renameTo(dir);
            throw new IOException("cannot install into " + dir);
        }
        Plugins.deleteRecursively(old);
        plugins.setSetup(entry.id, "", entry.repoUrl);
    }

    /** Downloads and checks just the plugin's plugin.json, to show what it does before installing. */
    public static PluginManifest fetchManifest(OkHttpClient http, Entry entry) throws IOException {
        String sha = "";
        for (FileRef f : entry.files) {
            if (f.path.equals("plugin.json")) sha = f.sha256;
        }
        File tmp = File.createTempFile("plugin", ".json");
        try {
            fetchFile(http, resolve(entry.baseUrl, "plugin.json"), tmp, sha, 1L << 20);
            PluginManifest m = PluginManifest.parse(Plugins.read(tmp));
            if (!m.id.equals(entry.id)) throw new IOException("plugin.json says id \"" + m.id + "\", the index \"" + entry.id + "\"");
            return m;
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage());
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static long fetchFile(OkHttpClient http, String url, File target, String sha256, long budget) throws IOException {
        Request request = new Request.Builder().url(url).build();
        try (Response response = http.newCall(request).execute()) {
            if (!response.isSuccessful()) throw new IOException("HTTP " + response.code() + " for " + url);
            ResponseBody body = response.body();
            if (body == null) throw new IOException("empty response for " + url);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long size = 0;
            try (InputStream in = body.byteStream(); OutputStream out = new FileOutputStream(target)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    size += n;
                    if (size > MAX_FILE || size > budget) throw new IOException("file too large: " + url);
                    digest.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
            }
            if (!sha256.isEmpty()) {
                String actual = hex(digest.digest());
                if (!actual.equals(sha256)) throw new IOException("checksum mismatch for " + target.getName() + " (the repository may have changed; refresh and try again)");
            }
            return size;
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        return sb.toString();
    }

    /** Compares dotted versions numerically ("1.10.0" &gt; "1.9.2"); non-numeric parts as text. */
    public static int compareVersions(String a, String b) {
        String[] x = a.split("[.+-]"), y = b.split("[.+-]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            String p = i < x.length ? x[i] : "0", q = i < y.length ? y[i] : "0";
            int c;
            try {
                c = Long.compare(Long.parseLong(p), Long.parseLong(q));
            } catch (NumberFormatException e) {
                c = p.compareTo(q);
            }
            if (c != 0) return c;
        }
        return 0;
    }
}
