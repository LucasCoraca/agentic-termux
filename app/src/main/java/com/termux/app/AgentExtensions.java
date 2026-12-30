package com.termux.app;

import android.content.Context;

import com.termux.agent.core.mcp.HttpTransport;
import com.termux.agent.core.mcp.McpHub;
import com.termux.agent.core.mcp.McpServerConfig;
import com.termux.agent.core.mcp.StdioTransport;
import com.termux.agent.core.plugin.Plugins;
import com.termux.agent.core.skill.Skill;
import com.termux.agent.core.skill.SkillLoader;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;

/**
 * MCP servers and skills for the agent. Both live in the Termux home so they can be edited
 * from the terminal (or by the agent itself):
 * <ul>
 *   <li>{@code ~/.agent/mcp.json}: {@code {"mcpServers": {...}}} (Claude Desktop format)</li>
 *   <li>{@code ~/.agent/skills/<name>/SKILL.md} (also read: {@code ~/.claude/skills})</li>
 * </ul>
 * Connections are kept open across runs while the app process lives.
 */
public final class AgentExtensions {

    public static final String SAMPLE_CONFIG = "{\n"
            + "  \"mcpServers\": {\n"
            + "  }\n"
            + "}\n";

    private static AgentExtensions sInstance;

    public static synchronized AgentExtensions get(Context context) {
        if (sInstance == null) {
            sInstance = new AgentExtensions(context.getApplicationContext());
        }
        return sInstance;
    }

    private final Context mContext;
    private final McpHub mHub;
    private final Plugins mPlugins;
    private volatile String mConfigError;

    private AgentExtensions(Context context) {
        mContext = context;
        // Settings (tokens…) live in the app's private files, outside the folders the agent works in.
        mPlugins = new Plugins(new File(new File(home(context), ".agent"), "plugins"), new File(context.getFilesDir(), "agent_plugins.json"));
        final OkHttpClient http = new OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.MINUTES)
                .writeTimeout(60, TimeUnit.SECONDS)
                .build();
        mHub = new McpHub(config -> {
            switch (config.type) {
                case HTTP:
                    return new HttpTransport(http, config.url, config.headers, false);
                case SSE:
                    return new HttpTransport(http, config.url, config.headers, true);
                default: {
                    Map<String, String> env = termuxEnv(mContext);
                    env.put("AGENT_VIEWS", "1"); // Plugins: the agent screen shows your "view" itself.
                    env.putAll(config.env);
                    // Through the Termux shell so PATH lookup, shebangs (npx, uvx…) and aliases work.
                    List<String> argv = Arrays.asList(shellPath(mContext), "-c", "exec " + shellJoin(config.command));
                    return new StdioTransport(argv, env, home(mContext));
                }
            }
        });
    }

    // ------------------------------------------------------------------ paths

    public static File home(Context context) {
        return new File(context.getFilesDir(), "home");
    }

    public File configDir() {
        return new File(home(mContext), ".agent");
    }

    public File mcpConfigFile() {
        return new File(configDir(), "mcp.json");
    }

    public File skillsDir() {
        return new File(configDir(), "skills");
    }

    /** Folders skills are read from (the agent reads their files by absolute path). */
    public List<File> skillRoots() {
        List<File> roots = new ArrayList<>(Arrays.asList(new File(home(mContext), ".claude/skills"), skillsDir()));
        roots.addAll(mPlugins.skillRoots());
        return roots;
    }

    public Plugins plugins() {
        return mPlugins;
    }

    /** Plugin repository URLs (the default one unless the user changed the list). */
    public List<String> pluginRepos() {
        String saved = AgentPrefs.get(mContext).getString(AgentPrefs.PLUGIN_REPOS, null);
        List<String> out = new ArrayList<>();
        for (String line : (saved == null ? AgentPrefs.DEFAULT_PLUGIN_REPO : saved).split("\n")) {
            if (!line.trim().isEmpty()) out.add(line.trim());
        }
        return out;
    }

    public void setPluginRepos(List<String> urls) {
        AgentPrefs.get(mContext).edit().putString(AgentPrefs.PLUGIN_REPOS, android.text.TextUtils.join("\n", urls)).apply();
    }

    // ------------------------------------------------------------------ MCP

    public McpHub hub() {
        return mHub;
    }

    /** Parse error of mcp.json from the last {@link #syncMcp}, or null. */
    public String configError() {
        return mConfigError;
    }

    public String readMcpConfig() {
        File f = mcpConfigFile();
        if (!f.exists()) {
            return SAMPLE_CONFIG;
        }
        try {
            return read(f);
        } catch (IOException e) {
            return SAMPLE_CONFIG;
        }
    }

    /** Validates and writes mcp.json. Throws IllegalArgumentException for invalid content. */
    public void writeMcpConfig(String json) throws IOException {
        McpServerConfig.parseFile(json);
        write(mcpConfigFile(), json);
    }

    /** Servers from mcp.json, plus those of ready plugins (mcp.json wins on a name clash). */
    public List<McpServerConfig> loadMcpConfig() {
        List<McpServerConfig> list = new ArrayList<>(loadMcpFile());
        java.util.Set<String> names = new java.util.HashSet<>();
        for (McpServerConfig c : list) {
            names.add(c.name);
        }
        for (McpServerConfig c : mPlugins.mcpServers()) {
            if (names.add(c.name)) {
                list.add(c);
            }
        }
        return list;
    }

    private List<McpServerConfig> loadMcpFile() {
        File f = mcpConfigFile();
        if (!f.exists()) {
            mConfigError = null;
            return Collections.emptyList();
        }
        try {
            List<McpServerConfig> list = McpServerConfig.parseFile(read(f));
            mConfigError = null;
            return list;
        } catch (IllegalArgumentException | IOException e) {
            mConfigError = e.getMessage();
            return Collections.emptyList();
        }
    }

    /** Connects/reconnects servers from mcp.json. Blocking; call off the main thread. */
    public void syncMcp(long timeoutMs) {
        List<McpServerConfig> configs = loadMcpConfig();
        if (mConfigError != null) {
            return; // Keep current connections until the file is fixed.
        }
        mHub.sync(configs, timeoutMs);
    }

    /** True if some enabled server is not connected yet (so a sync will take a moment). */
    public boolean needsConnecting() {
        List<McpServerConfig> configs = loadMcpConfig();
        Map<String, McpHub.State> states = new HashMap<>();
        for (McpHub.Status s : mHub.statuses()) {
            states.put(s.name, s.state);
        }
        for (McpServerConfig c : configs) {
            if (c.enabled && states.get(c.name) != McpHub.State.CONNECTED) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ skills

    public List<Skill> skills() {
        return SkillLoader.load(skillRoots());
    }

    /** Creates {@code ~/.agent/skills/<name>/SKILL.md} from a template. */
    public File createSkill(String name, String description) throws IOException {
        String slug = name.trim().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        if (slug.isEmpty()) {
            throw new IOException("invalid name");
        }
        File dir = new File(skillsDir(), slug);
        File file = new File(dir, "SKILL.md");
        if (file.exists()) {
            throw new IOException("a skill named \"" + slug + "\" already exists");
        }
        String desc = description.trim().isEmpty() ? "Describe when the agent should use this skill." : description.trim();
        write(file, "---\nname: " + slug + "\ndescription: " + desc.replace("\n", " ") + "\n---\n\n"
                + "# " + name.trim() + "\n\n"
                + "## Instructions\n"
                + "1. Explain step by step what the agent should do.\n"
                + "2. Put helper scripts next to this file (e.g. scripts/run.sh) and reference them by relative path.\n");
        return file;
    }

    public static void deleteRecursively(File f) {
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursively(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    // ------------------------------------------------------------------ environment

    public static String shellPath(Context context) {
        File prefixShell = new File(new File(context.getFilesDir(), "usr"), "bin/sh");
        return prefixShell.exists() ? prefixShell.getAbsolutePath() : "/system/bin/sh";
    }

    /** Environment close to a Termux login shell (PATH, HOME, TMPDIR, LANG, termux-exec). */
    public static Map<String, String> termuxEnv(Context context) {
        File filesDir = context.getFilesDir();
        File prefix = new File(filesDir, "usr");
        Map<String, String> env = new HashMap<>();
        env.put("PREFIX", prefix.getAbsolutePath());
        env.put("HOME", home(context).getAbsolutePath());
        env.put("PATH", prefix.getAbsolutePath() + "/bin:" + prefix.getAbsolutePath() + "/usr/bin:/system/bin:/sbin");
        env.put("TMPDIR", new File(prefix, "tmp").getAbsolutePath());
        env.put("LANG", "en_US.UTF-8");
        env.put("TERM", "dumb");
        env.put("TERMUX_VERSION", "agentic");
        for (String name : new String[]{"libtermux-exec-ld-preload.so", "libtermux-exec.so"}) {
            File lib = new File(prefix, "lib/" + name);
            if (lib.exists()) {
                // Makes "#!/usr/bin/env node" style shebangs work (npx, uvx, pip scripts…).
                env.put("LD_PRELOAD", lib.getAbsolutePath());
                break;
            }
        }
        for (String key : new String[]{"ANDROID_DATA", "ANDROID_ROOT", "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT",
                "ANDROID_TZDATA_ROOT", "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "EXTERNAL_STORAGE"}) {
            String value = System.getenv(key);
            if (value != null) {
                env.put(key, value);
            }
        }
        return env;
    }

    /** A plugin's program, started the way its MCP server is. */
    public static ProcessBuilder command(Context context, List<String> command, Map<String, String> more) {
        ProcessBuilder builder = new ProcessBuilder(shellPath(context), "-c", "exec " + shellJoin(command));
        builder.environment().clear();
        builder.environment().putAll(termuxEnv(context));
        builder.environment().putAll(more);
        return builder.directory(home(context));
    }

    static String shellJoin(List<String> argv) {
        StringBuilder sb = new StringBuilder();
        for (String a : argv) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            if (!a.isEmpty() && a.matches("[A-Za-z0-9_@%+=:,./-]+")) {
                sb.append(a);
            } else if (a.startsWith("~/") && a.substring(2).matches("[A-Za-z0-9_@%+=:,./-]*")) {
                sb.append(a); // Let the shell expand the home directory.
            } else {
                sb.append('\'').append(a.replace("'", "'\\''")).append('\'');
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ io

    public static String readFile(File f) throws IOException {
        return read(f);
    }

    public static void writeFile(File f, String text) throws IOException {
        write(f, text);
    }

    static String read(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static void write(File f, String text) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("cannot create " + parent);
        }
        File tmp = new File(f.getPath() + ".tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(f)) {
            throw new IOException("cannot write " + f);
        }
    }

    /** Short summary for the settings rows. */
    public static String summarize(List<McpHub.Status> statuses) {
        int connected = 0, failed = 0, tools = 0, disabled = 0;
        for (McpHub.Status s : statuses) {
            if (s.state == McpHub.State.CONNECTED) {
                connected++;
                tools += s.toolCount;
            } else if (s.state == McpHub.State.FAILED) {
                failed++;
            } else if (s.state == McpHub.State.DISABLED) {
                disabled++;
            }
        }
        List<String> parts = new ArrayList<>();
        if (connected > 0) {
            parts.add(connected + " connected · " + tools + " tools");
        }
        if (failed > 0) {
            parts.add(failed + " failed");
        }
        if (disabled > 0) {
            parts.add(disabled + " off");
        }
        return parts.isEmpty() ? "" : android.text.TextUtils.join(" · ", parts);
    }
}
