package com.termux.agent.core.plugin;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.mcp.McpServerConfig;
import com.termux.agent.core.tool.CommandOutputListener;
import com.termux.agent.core.tool.CommandResult;
import com.termux.agent.core.tool.CommandRunner;
import com.termux.agent.core.tool.Tool;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The installed plugins: folders in {@code ~/.agent/plugins/<id>/} with a plugin.json, plus their
 * state (on/off, settings, whether setup succeeded) in a separate file so settings survive
 * updates and stay out of the folder the plugin's files are replaced in.
 */
public final class Plugins {

    public static final String SETUP_OK = "ok";
    public static final String SETUP_FAILED = "failed";

    /** One installed plugin, or a folder whose plugin.json can't be read ({@link #error}). */
    public static final class Installed {
        public final String id;
        public final File dir;
        public final PluginManifest manifest;
        public final String error;
        public final boolean enabled;
        /** "ok", "failed", or "" when setup has not run. */
        public final String setup;
        /** The repository it was installed from, or "" for a local plugin. */
        public final String repo;
        /** Required settings without a value. */
        public final List<PluginManifest.Field> missing;

        Installed(String id, File dir, PluginManifest manifest, String error, boolean enabled, String setup, String repo,
                  List<PluginManifest.Field> missing) {
            this.id = id;
            this.dir = dir;
            this.manifest = manifest;
            this.error = error;
            this.enabled = enabled;
            this.setup = setup;
            this.repo = repo;
            this.missing = missing;
        }

        public boolean setupDone() {
            return manifest != null && (!manifest.hasSetup() || SETUP_OK.equals(setup));
        }

        /** On, set up and configured: its tools are given to the agent. */
        public boolean ready() {
            return manifest != null && enabled && setupDone() && missing.isEmpty();
        }

        public File iconFile() {
            if (manifest == null || manifest.icon.isEmpty() || manifest.icon.contains("..")) return null;
            File f = new File(dir, manifest.icon);
            return f.isFile() ? f : null;
        }
    }

    private final File mDir;
    private final File mStateFile;

    public Plugins(File pluginsDir, File stateFile) {
        mDir = pluginsDir;
        mStateFile = stateFile;
    }

    public File dir() {
        return mDir;
    }

    // ---- listing ---------------------------------------------------------------------------

    public synchronized List<Installed> list() {
        List<Installed> out = new ArrayList<>();
        File[] dirs = mDir.listFiles();
        if (dirs == null) return out;
        java.util.Arrays.sort(dirs);
        JsonObject state = readState();
        for (File d : dirs) {
            if (!d.isDirectory() || d.getName().startsWith(".")) continue;
            File json = new File(d, "plugin.json");
            if (!json.isFile()) continue;
            out.add(load(d, state));
        }
        return out;
    }

    public synchronized Installed get(String id) {
        File d = new File(mDir, id);
        if (!PluginManifest.ID.matcher(id).matches() || !new File(d, "plugin.json").isFile()) return null;
        return load(d, readState());
    }

    private Installed load(File d, JsonObject state) {
        String id = d.getName();
        JsonObject s = state.has(id) && state.get(id).isJsonObject() ? state.getAsJsonObject(id) : new JsonObject();
        boolean enabled = !s.has("enabled") || s.get("enabled").getAsBoolean();
        String setup = PluginManifest.str(s, "setup", "");
        String repo = PluginManifest.str(s, "repo", "");
        try {
            PluginManifest m = PluginManifest.parse(read(new File(d, "plugin.json")));
            if (!m.id.equals(id)) {
                throw new IllegalArgumentException("its id \"" + m.id + "\" doesn't match the folder name \"" + id + "\"");
            }
            Map<String, String> values = config(s);
            List<PluginManifest.Field> missing = new ArrayList<>();
            for (PluginManifest.Field f : m.config) {
                String v = value(values, f);
                if (f.required && (v == null || v.trim().isEmpty())) missing.add(f);
            }
            return new Installed(id, d, m, null, enabled, setup, repo, missing);
        } catch (IllegalArgumentException | IOException e) {
            return new Installed(id, d, null, e.getMessage(), enabled, setup, repo, Collections.<PluginManifest.Field>emptyList());
        }
    }

    /** A setting's value, or its default when it was left blank. */
    private static String value(Map<String, String> values, PluginManifest.Field f) {
        String v = values.get(f.key);
        return v == null || v.trim().isEmpty() ? f.defaultValue : v;
    }

    // ---- state -----------------------------------------------------------------------------

    /** The saved settings (without defaults). */
    public synchronized Map<String, String> config(String id) {
        JsonObject state = readState();
        return config(state.has(id) && state.get(id).isJsonObject() ? state.getAsJsonObject(id) : new JsonObject());
    }

    private static Map<String, String> config(JsonObject s) {
        Map<String, String> out = new LinkedHashMap<>();
        if (s.has("config") && s.get("config").isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : s.getAsJsonObject("config").entrySet()) {
                if (e.getValue().isJsonPrimitive()) out.put(e.getKey(), e.getValue().getAsString());
            }
        }
        return out;
    }

    public synchronized void setConfig(String id, Map<String, String> values) throws IOException {
        JsonObject state = readState();
        JsonObject config = new JsonObject();
        for (Map.Entry<String, String> e : values.entrySet()) config.addProperty(e.getKey(), e.getValue());
        entry(state, id).add("config", config);
        writeState(state);
    }

    public synchronized void setEnabled(String id, boolean enabled) throws IOException {
        JsonObject state = readState();
        entry(state, id).addProperty("enabled", enabled);
        writeState(state);
    }

    synchronized void setSetup(String id, String setup, String repo) throws IOException {
        JsonObject state = readState();
        JsonObject e = entry(state, id);
        e.addProperty("setup", setup);
        if (repo != null) e.addProperty("repo", repo);
        writeState(state);
    }

    private static JsonObject entry(JsonObject state, String id) {
        if (!state.has(id) || !state.get(id).isJsonObject()) state.add(id, new JsonObject());
        return state.getAsJsonObject(id);
    }

    private JsonObject readState() {
        try {
            if (!mStateFile.isFile()) return new JsonObject();
            JsonElement e = JsonParser.parseString(read(mStateFile));
            return e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
        } catch (IOException | RuntimeException e) {
            return new JsonObject();
        }
    }

    private void writeState(JsonObject state) throws IOException {
        write(mStateFile, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(state) + "\n");
    }

    // ---- what the agent gets ---------------------------------------------------------------

    /** The plugin's environment: settings (or their defaults), PLUGIN_DIR and PLUGIN_ID. */
    public Map<String, String> env(Installed p) {
        Map<String, String> env = new LinkedHashMap<>();
        Map<String, String> values = config(p.id);
        if (p.manifest != null) {
            for (PluginManifest.Field f : p.manifest.config) {
                String v = value(values, f);
                if (!v.isEmpty()) env.put(f.key, v);
            }
        }
        env.put("PLUGIN_DIR", p.dir.getAbsolutePath());
        env.put("PLUGIN_ID", p.id);
        return env;
    }

    public List<Tool> tools() {
        List<Tool> out = new ArrayList<>();
        for (Installed p : list()) {
            if (!p.ready()) continue;
            Map<String, String> env = env(p);
            for (PluginManifest.ToolDef t : p.manifest.tools) out.add(new PluginTool(p.manifest, t, env));
        }
        return out;
    }

    /** Whether a tool (by the name the model uses) is a plugin tool the agent may run without asking. */
    public boolean autoApproved(String toolName) {
        if (toolName == null || !toolName.contains("__") || toolName.startsWith("mcp__")) return false;
        for (Installed p : list()) {
            if (!p.ready()) continue;
            for (PluginManifest.ToolDef t : p.manifest.tools) {
                if (p.manifest.toolName(t).equals(toolName)) return t.autoApprove;
            }
        }
        return false;
    }

    /** MCP servers of ready plugins, named {@code <id>} (or {@code <id>-<name>} when there are several). */
    public List<McpServerConfig> mcpServers() {
        List<McpServerConfig> out = new ArrayList<>();
        for (Installed p : list()) {
            if (!p.ready()) continue;
            Map<String, String> env = env(p);
            JsonObject servers = p.manifest.mcpServers;
            for (Map.Entry<String, JsonElement> e : servers.entrySet()) {
                if (!e.getValue().isJsonObject()) continue;
                String name = servers.size() == 1 ? p.id : p.id + "-" + e.getKey();
                JsonObject resolved = substitute(e.getValue(), env).getAsJsonObject();
                try {
                    McpServerConfig c = McpServerConfig.parseServer(name, resolved);
                    Map<String, String> serverEnv = new LinkedHashMap<>(env);
                    serverEnv.putAll(c.env);
                    out.add(new McpServerConfig(c.name, c.type, c.command, serverEnv, c.url, c.headers, c.enabled));
                } catch (IllegalArgumentException ignored) {
                    // A broken server entry doesn't stop the rest of the plugin.
                }
            }
        }
        return out;
    }

    public List<File> skillRoots() {
        List<File> out = new ArrayList<>();
        for (Installed p : list()) {
            if (p.ready() && !p.manifest.skills.isEmpty() && !p.manifest.skills.contains("..")) {
                out.add(new File(p.dir, p.manifest.skills));
            }
        }
        return out;
    }

    /** Settings the ready plugins export to every shell command (their "shellEnv"). */
    public Map<String, String> shellEnv() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Installed p : list()) {
            if (!p.ready()) continue;
            Map<String, String> env = env(p);
            for (String key : p.manifest.shellEnv) {
                if (env.containsKey(key)) out.put(key, env.get(key));
            }
        }
        return out;
    }

    /** A system prompt section describing the ready plugins, or "". */
    public String systemPrompt() {
        StringBuilder sb = new StringBuilder();
        for (Installed p : list()) {
            if (!p.ready()) continue;
            PluginManifest m = p.manifest;
            sb.append("\n### ").append(m.name).append('\n');
            if (!m.description.isEmpty()) sb.append(m.description).append('\n');
            if (!m.tools.isEmpty()) {
                sb.append("Tools: ");
                for (int i = 0; i < m.tools.size(); i++) sb.append(i > 0 ? ", " : "").append(m.toolName(m.tools.get(i)));
                sb.append('\n');
            }
            if (!m.prompt.isEmpty()) sb.append(m.prompt.trim()).append('\n');
        }
        return sb.length() == 0 ? "" : "## Plugins\nInstalled by the user to give you more tools and services.\n" + sb;
    }

    // ---- setup and removal -----------------------------------------------------------------

    /**
     * Runs the plugin's install command in its folder, with its settings in the environment.
     * Returns true when it succeeded (or there is nothing to run).
     */
    public boolean runSetup(String id, CommandRunner runner, CommandOutputListener listener) throws Exception {
        Installed p = get(id);
        if (p == null || p.manifest == null) throw new IOException("plugin " + id + " is not installed");
        if (!p.manifest.hasSetup()) {
            setSetup(id, SETUP_OK, null);
            return true;
        }
        String command = packageScript(p.manifest.packages) + p.manifest.install;
        CommandResult r = runner.run(script(p, command), p.dir.getAbsolutePath(), 30 * 60 * 1000, listener, null);
        boolean ok = !r.timedOut() && !r.aborted() && r.exitCode() == 0;
        setSetup(id, ok ? SETUP_OK : SETUP_FAILED, null);
        return ok;
    }

    /**
     * Installs Termux packages safely. Termux packages expect an up-to-date system: installing
     * one (say a new libcurl) next to older libraries it needs breaks programs. So the installed
     * packages the new ones depend on, recursively, are upgraded in the same step.
     */
    static String packageScript(List<String> packages) {
        if (packages.isEmpty()) return "";
        StringBuilder names = new StringBuilder();
        for (String p : packages) names.append(names.length() > 0 ? " " : "").append(p);
        return "pkgs='" + names + "'\n"
                + "echo \"Installing packages: $pkgs\"\n"
                + "apt-get update -q || pkg update -y\n"
                + "deps=$(apt-cache depends --recurse --no-recommends --no-suggests --no-conflicts --no-breaks"
                + " --no-replaces --no-enhances $pkgs 2>/dev/null | grep -E '^[a-z0-9]' | sort -u)\n"
                + "upgrade=$(dpkg-query -W -f='${db:Status-Abbrev} ${Package}\\n' $deps 2>/dev/null | awk '$1 ~ /^ii/ {print $2}')\n"
                + "apt-get install -y -q -o Dpkg::Use-Pty=0 -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold"
                + " $pkgs $upgrade\n";
    }

    /** Runs its uninstall command (if any; failures are ignored) and deletes it. */
    public void remove(String id, CommandRunner runner, CommandOutputListener listener) throws IOException {
        Installed p = get(id);
        if (p == null) return;
        if (p.manifest != null && !p.manifest.uninstall.isEmpty() && runner != null) {
            try {
                runner.run(script(p, p.manifest.uninstall), p.dir.getAbsolutePath(), 10 * 60 * 1000, listener, null);
            } catch (Exception ignored) {
            }
        }
        deleteRecursively(p.dir);
        synchronized (this) {
            JsonObject state = readState();
            state.remove(id);
            writeState(state);
        }
    }

    private String script(Installed p, String command) {
        StringBuilder sb = new StringBuilder("set -e\nexport DEBIAN_FRONTEND=noninteractive\n");
        for (Map.Entry<String, String> e : env(p).entrySet()) {
            sb.append("export ").append(e.getKey()).append('=').append(PluginTool.quote(e.getValue())).append('\n');
        }
        return sb.append(command).append('\n').toString();
    }

    // ---- helpers ---------------------------------------------------------------------------

    private static final Pattern VAR = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)\\}");

    /** Replaces ${KEY} in every string of a JSON value. */
    static JsonElement substitute(JsonElement e, Map<String, String> env) {
        if (e.isJsonObject()) {
            JsonObject out = new JsonObject();
            for (Map.Entry<String, JsonElement> m : e.getAsJsonObject().entrySet()) out.add(m.getKey(), substitute(m.getValue(), env));
            return out;
        }
        if (e.isJsonArray()) {
            com.google.gson.JsonArray out = new com.google.gson.JsonArray();
            for (JsonElement x : e.getAsJsonArray()) out.add(substitute(x, env));
            return out;
        }
        if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) {
            Matcher m = VAR.matcher(e.getAsString());
            StringBuffer sb = new StringBuffer();
            while (m.find()) {
                String v = env.get(m.group(1));
                m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? "" : v));
            }
            m.appendTail(sb);
            return new com.google.gson.JsonPrimitive(sb.toString());
        }
        return e;
    }

    static void deleteRecursively(File f) {
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                // Don't follow links out of the folder.
                if (isLink(c)) {
                    //noinspection ResultOfMethodCallIgnored
                    c.delete();
                } else {
                    deleteRecursively(c);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static boolean isLink(File f) {
        try {
            return !f.getCanonicalFile().equals(new File(f.getParentFile().getCanonicalFile(), f.getName()));
        } catch (IOException e) {
            return true;
        }
    }

    static String read(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static void write(File f, String text) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("cannot create " + parent);
        File tmp = new File(f.getPath() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(f)) throw new IOException("cannot write " + f);
    }
}
