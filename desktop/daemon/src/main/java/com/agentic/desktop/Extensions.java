package com.agentic.desktop;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.mcp.HttpTransport;
import com.termux.agent.core.mcp.McpHub;
import com.termux.agent.core.mcp.McpServerConfig;
import com.termux.agent.core.mcp.StdioTransport;
import com.termux.agent.core.plugin.PluginManifest;
import com.termux.agent.core.plugin.PluginRepo;
import com.termux.agent.core.plugin.Plugins;
import com.termux.agent.core.skill.Skill;
import com.termux.agent.core.skill.SkillLoader;
import com.termux.agent.core.tool.CommandOutputListener;
import com.termux.agent.core.tool.Tool;
import com.termux.agent.core.tool.ToolRegistry;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** Plugins, MCP servers and skills. */
final class Extensions implements Feature {

    static final String DEFAULT_REPO = "https://raw.githubusercontent.com/LucasCoraca/agentic-termux/main/plugins/index.json";
    private static final String EMPTY_MCP = "{\n  \"mcpServers\": {\n  }\n}\n";
    private static final int MAX_ICON = 1_000_000;

    private final Host host;
    private final Dirs dirs;
    private final Gson gson = new Gson();
    private final Gson pretty = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.MINUTES)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build();
    private final OkHttpClient repoHttp = http.newBuilder().readTimeout(60, TimeUnit.SECONDS).build();
    private final McpHub mcp;
    private final Plugins plugins;
    private volatile List<PluginRepo> repos = List.of();
    private volatile Map<String, String> repoErrors = Map.of();
    /** Being installed, updated or removed. */
    private final Set<String> busy = ConcurrentHashMap.newKeySet();
    private final Map<String, String> icons = new ConcurrentHashMap<>();

    Extensions(Host host) {
        this.host = host;
        this.dirs = host.dirs();
        this.plugins = new Plugins(dirs.agent().resolve("plugins").toFile(), dirs.data.resolve("plugins.json").toFile());
        this.mcp = new McpHub(config -> switch (config.type) {
            case HTTP -> new HttpTransport(http, config.url, config.headers, false);
            case SSE -> new HttpTransport(http, config.url, config.headers, true);
            default -> {
                Map<String, String> env = new HashMap<>(System.getenv());
                env.put("PATH", UserEnv.path());
                env.put("AGENT_VIEWS", "1"); // Plugins: the window shows your "view" itself.
                env.putAll(config.env);
                // Through a shell, for ~ and scripts without a full path.
                yield new StdioTransport(List.of("/bin/bash", "-c", "exec " + join(config.command)), env, dirs.home.toFile());
            }
        });
        host.method("ext.list", p -> list());
        host.method("mcp.add", p -> addServer(text(p, "name"), text(p, "target")));
        host.method("mcp.toggle", p -> editServer(text(p, "name"), entry -> {
            entry.remove("enabled");
            entry.remove("disabled");
            if (!p.get("enabled").getAsBoolean()) {
                entry.addProperty("disabled", true);
            }
        }));
        host.method("mcp.remove", p -> editServer(text(p, "name"), null));
        host.method("mcp.reconnect", p -> {
            if (p.has("name")) {
                mcp.disconnect(text(p, "name"));
            } else {
                mcp.closeAll();
            }
            sync();
            return list();
        });
        host.method("mcp.read", p -> gson.toJsonTree(readMcp()));
        host.method("mcp.write", p -> {
            McpServerConfig.parseFile(text(p, "text"));
            Files.createDirectories(dirs.agent());
            Dirs.write(mcpFile(), text(p, "text"));
            sync();
            return list();
        });
        host.method("skill.read", p -> gson.toJsonTree(Files.readString(skill(text(p, "name")).file.toPath())));
        host.method("skill.write", p -> {
            Files.writeString(skill(text(p, "name")).file.toPath(), text(p, "text"));
            return list();
        });
        host.method("skill.create", p -> createSkill(text(p, "name"), text(p, "description")));
        host.method("skill.delete", p -> {
            deleteTree(skill(text(p, "name")).dir.toPath());
            return list();
        });
        host.method("plugin.list", p -> {
            if (p.has("refresh") || repos.isEmpty() && repoErrors.isEmpty()) {
                fetchRepos();
            }
            return listPlugins();
        });
        host.method("plugin.names", p -> {
            JsonArray names = new JsonArray();
            plugins.list().forEach(i -> names.add((i.manifest == null ? i.id : i.manifest.name) + (i.ready() ? "" : " (not ready)")));
            return names;
        });
        host.method("plugin.views", p -> views());
        host.method("plugin.icon", p -> gson.toJsonTree(icon(text(p, "repo"), text(p, "id"))));
        host.method("plugin.manifest", p -> summary(PluginRepo.fetchManifest(repoHttp, entry(text(p, "repo"), text(p, "id")))));
        host.method("plugin.install", p -> {
            PluginRepo.Entry entry = entry(text(p, "repo"), text(p, "id"));
            work(entry.id, log -> {
                PluginRepo.download(repoHttp, entry, plugins, log);
                log.onOutput("\n");
                return setup(entry.id, log);
            });
            return JsonNull.INSTANCE;
        });
        host.method("plugin.setup", p -> {
            String id = text(p, "id");
            work(id, log -> setup(id, log));
            return JsonNull.INSTANCE;
        });
        host.method("plugin.remove", p -> {
            String id = text(p, "id");
            work(id, log -> {
                plugins.remove(id, setupShell(), log);
                return true;
            });
            return JsonNull.INSTANCE;
        });
        host.method("plugin.enable", p -> {
            plugins.setEnabled(text(p, "id"), p.get("enabled").getAsBoolean());
            return listPlugins();
        });
        host.method("plugin.config", p -> config(text(p, "id")));
        host.method("plugin.setConfig", p -> {
            String id = text(p, "id");
            // What is not sent stays: windows are never given the secret ones.
            Map<String, String> values = new LinkedHashMap<>(plugins.config(id));
            p.getAsJsonObject("values").entrySet().forEach(e -> values.put(e.getKey(), e.getValue().getAsString()));
            plugins.setConfig(id, values);
            protectState();
            mcp.closeAll(); // Servers get their settings when they start.
            return listPlugins();
        });
        host.method("plugin.repos", p -> {
            if (p.has("urls")) {
                List<String> urls = new ArrayList<>();
                for (JsonElement e : p.getAsJsonArray("urls")) {
                    String url = e.getAsString().trim();
                    if (!url.matches("https?://\\S+")) {
                        throw new IllegalArgumentException("Enter an http(s) URL");
                    }
                    url = url.endsWith(".json") ? url : url.replaceAll("/+$", "") + "/index.json";
                    if (!urls.contains(url)) {
                        urls.add(url);
                    }
                }
                synchronized (host.settings()) {
                    host.settings().data().pluginRepos = urls.equals(List.of(DEFAULT_REPO)) ? null : urls;
                    host.settings().save();
                }
                fetchRepos();
            }
            return gson.toJsonTree(repoUrls());
        });
    }

    // ------------------------------------------------------------------ runs

    @Override
    public void tools(ToolRegistry registry, Run run) {
        List<McpServerConfig> configs = servers();
        if (configs != null) {
            if (configs.stream().anyMatch(c -> c.enabled)) {
                run.setStatus("Connecting to MCP servers…");
            }
            mcp.sync(configs, 20_000);
            run.setStatus("Working");
        }
        mcp.registerTools(registry);
        for (Tool tool : plugins.tools()) {
            registry.add(tool);
        }
    }

    @Override
    public String prompt(Run run) {
        List<String> parts = new ArrayList<>();
        String servers = mcp.instructions();
        if (!servers.isEmpty()) {
            parts.add("## MCP servers\nTools named mcp__<server>__<tool> come from these servers.\n\n" + servers);
        }
        String notes = plugins.systemPrompt();
        if (!notes.isEmpty()) {
            parts.add(notes + "\n\nPlugins may have been written for Termux on Android: where they speak of Termux, "
                    + "this Linux computer is meant, and pkg does not exist here.");
        }
        return String.join("\n\n", parts);
    }

    @Override
    public boolean harmless(String tool) {
        return plugins.autoApproved(tool);
    }

    @Override
    public void close() {
        mcp.closeAll();
    }

    @Override
    public List<File> skillRoots() {
        return plugins.skillRoots();
    }

    @Override
    public Map<String, String> shellEnv() {
        Map<String, String> env = new HashMap<>(plugins.shellEnv());
        env.put("PATH", UserEnv.path());
        return env;
    }

    /** Commands of plugins use their files. */
    @Override
    public List<Path> readable() {
        return List.of(pluginDir());
    }

    private Path pluginDir() {
        return plugins.dir().toPath();
    }

    // ------------------------------------------------------------------ MCP

    private Path mcpFile() {
        return dirs.agent().resolve("mcp.json");
    }

    private String readMcp() throws IOException {
        try {
            return Files.readString(mcpFile());
        } catch (NoSuchFileException e) {
            return EMPTY_MCP;
        }
    }

    private String mcpError() {
        try {
            McpServerConfig.parseFile(readMcp());
            return null;
        } catch (IOException | IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    /** From mcp.json and plugins; mcp.json wins. Null while the file cannot be read: connections stay as they are. */
    private List<McpServerConfig> servers() {
        List<McpServerConfig> all;
        try {
            all = new ArrayList<>(McpServerConfig.parseFile(readMcp()));
        } catch (IOException | IllegalArgumentException e) {
            System.err.println("mcp.json not used: " + e.getMessage());
            return null;
        }
        Set<String> names = new HashSet<>();
        all.forEach(c -> names.add(c.name));
        for (McpServerConfig c : plugins.mcpServers()) {
            if (names.add(c.name)) {
                all.add(c);
            }
        }
        return all;
    }

    private void sync() {
        List<McpServerConfig> configs = servers();
        if (configs != null) {
            mcp.sync(configs, 20_000);
        }
    }

    private interface Edit {
        void apply(JsonObject entry);
    }

    /** Changes one server in mcp.json, or removes it without an edit; the rest of the file stays as written. */
    private JsonElement editServer(String name, Edit edit) throws IOException {
        JsonObject root = JsonParser.parseString(readMcp()).getAsJsonObject();
        JsonObject servers = serversIn(root);
        if (!servers.has(name)) {
            throw new IllegalArgumentException("\"" + name + "\" is not in mcp.json: it comes from a plugin");
        }
        if (edit == null) {
            servers.remove(name);
        } else {
            edit.apply(servers.getAsJsonObject(name));
        }
        Dirs.write(mcpFile(), pretty.toJson(root) + "\n");
        mcp.disconnect(name);
        sync();
        return list();
    }

    private static JsonObject serversIn(JsonObject root) {
        for (String key : List.of("mcpServers", "mcp", "servers")) {
            if (root.has(key) && root.get(key).isJsonObject()) {
                return root.getAsJsonObject(key);
            }
        }
        JsonObject servers = new JsonObject();
        root.add("mcpServers", servers);
        return servers;
    }

    private JsonElement addServer(String name, String target) throws IOException {
        if (name.isBlank() || target.isBlank()) {
            throw new IllegalArgumentException("Enter a name and a command or address");
        }
        JsonObject entry = new JsonObject();
        if (target.matches("(?i)https?://.*")) {
            entry.addProperty("url", target);
            if (target.replaceAll("/+$", "").endsWith("/sse")) {
                entry.addProperty("type", "sse");
            }
        } else {
            List<String> words = split(target);
            entry.addProperty("command", words.get(0));
            entry.add("args", gson.toJsonTree(words.subList(1, words.size())));
        }
        JsonObject root = JsonParser.parseString(readMcp()).getAsJsonObject();
        if (serversIn(root).has(name)) {
            throw new IllegalArgumentException("There is already a server named \"" + name + "\"");
        }
        serversIn(root).add(name, entry);
        String text = pretty.toJson(root) + "\n";
        McpServerConfig.parseFile(text);
        Files.createDirectories(dirs.agent());
        Dirs.write(mcpFile(), text);
        sync();
        return list();
    }

    /** Words of a command line, honoring quotes. */
    static List<String> split(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        char quote = 0;
        boolean any = false;
        for (char ch : (line + " ").toCharArray()) {
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    word.append(ch);
                }
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
                any = true;
            } else if (!Character.isWhitespace(ch)) {
                word.append(ch);
            } else if (word.length() > 0 || any) {
                out.add(word.toString());
                word.setLength(0);
                any = false;
            }
        }
        if (quote != 0) {
            throw new IllegalArgumentException("A quote is not closed");
        }
        return out;
    }

    private static String join(List<String> command) {
        List<String> words = new ArrayList<>();
        for (String word : command) {
            boolean plain = word.matches("(~/)?[A-Za-z0-9_@%+=:,./-]+");
            words.add(plain ? word : "'" + word.replace("'", "'\\''") + "'");
        }
        return String.join(" ", words);
    }

    // ------------------------------------------------------------------ skills

    private Skill skill(String name) {
        for (Skill skill : host.agent().skills()) {
            if (skill.name.equals(name)) {
                return skill;
            }
        }
        throw new IllegalArgumentException("There is no skill named \"" + name + "\"");
    }

    private JsonElement createSkill(String name, String description) throws IOException {
        String slug = name.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        if (slug.isEmpty()) {
            throw new IllegalArgumentException("Enter a name with letters or digits");
        }
        Path file = dirs.agent().resolve("skills").resolve(slug).resolve("SKILL.md");
        if (Files.exists(file)) {
            throw new IllegalArgumentException("There is already a skill named \"" + slug + "\"");
        }
        Files.createDirectories(file.getParent());
        String when = description.isBlank() ? "Describe when the agent should use this skill." : description.trim().replace('\n', ' ');
        Files.writeString(file, "---\nname: " + slug + "\ndescription: " + when + "\n---\n\n# " + name.trim()
                + "\n\n## Instructions\n1. Explain step by step what the agent should do.\n"
                + "2. Put helper scripts next to this file (e.g. scripts/run.sh) and reference them by relative path.\n");
        JsonObject o = list();
        o.addProperty("created", slug);
        return o;
    }

    private JsonObject list() {
        Map<String, McpHub.Status> states = new HashMap<>();
        mcp.statuses().forEach(s -> states.put(s.name, s));
        Set<String> fromPlugins = new HashSet<>();
        plugins.mcpServers().forEach(c -> fromPlugins.add(c.name));
        JsonArray servers = new JsonArray();
        List<McpServerConfig> configs = servers();
        for (McpServerConfig c : configs == null ? List.<McpServerConfig>of() : configs) {
            McpHub.Status state = states.get(c.name);
            JsonObject o = new JsonObject();
            o.addProperty("name", c.name);
            o.addProperty("type", c.type.name().toLowerCase(Locale.ROOT));
            o.addProperty("target", c.target());
            o.addProperty("enabled", c.enabled);
            o.addProperty("plugin", fromPlugins.contains(c.name));
            o.addProperty("state", !c.enabled ? "off" : state == null ? "idle" : state.state.name().toLowerCase(Locale.ROOT));
            o.addProperty("detail", state == null ? "" : state.detail);
            o.add("tools", gson.toJsonTree(mcp.toolNames(c.name)));
            servers.add(o);
        }
        JsonArray skills = new JsonArray();
        for (Skill s : host.agent().skills()) {
            JsonObject o = new JsonObject();
            o.addProperty("name", s.name);
            o.addProperty("description", s.description);
            o.addProperty("dir", s.dir.getPath());
            o.addProperty("plugin", s.dir.toPath().startsWith(pluginDir()));
            skills.add(o);
        }
        JsonObject o = new JsonObject();
        o.add("servers", servers);
        o.addProperty("mcpError", mcpError());
        o.add("skills", skills);
        return o;
    }

    // ------------------------------------------------------------------ plugins

    private List<String> repoUrls() {
        List<String> saved = host.settings().data().pluginRepos;
        return saved == null ? List.of(DEFAULT_REPO) : saved;
    }

    private void fetchRepos() {
        List<PluginRepo> found = new ArrayList<>();
        Map<String, String> errors = new LinkedHashMap<>();
        for (String url : repoUrls()) {
            try {
                found.add(PluginRepo.fetch(repoHttp, url));
            } catch (IOException | RuntimeException e) {
                errors.put(url, e.getMessage() == null ? e.toString() : e.getMessage());
            }
        }
        repos = found;
        repoErrors = errors;
    }

    private PluginRepo.Entry entry(String repo, String id) {
        for (PluginRepo r : repos) {
            for (PluginRepo.Entry e : r.plugins) {
                if (e.id.equals(id) && e.repoUrl.equals(repo)) {
                    return e;
                }
            }
        }
        throw new IllegalArgumentException("This plugin is no longer in its repository");
    }

    /** The newest version on offer, from the repository it came from if that still has it. */
    private PluginRepo.Entry available(String id, String repo) {
        PluginRepo.Entry best = null;
        for (PluginRepo r : repos) {
            for (PluginRepo.Entry e : r.plugins) {
                if (e.id.equals(id)) {
                    if (e.repoUrl.equals(repo)) {
                        return e;
                    }
                    if (best == null || PluginRepo.compareVersions(e.version, best.version) > 0) {
                        best = e;
                    }
                }
            }
        }
        return best;
    }

    private JsonObject listPlugins() {
        JsonArray installed = new JsonArray();
        Set<String> seen = new HashSet<>();
        for (Plugins.Installed p : plugins.list()) {
            seen.add(p.id);
            JsonObject o = p.manifest == null ? new JsonObject() : summary(p.manifest);
            o.addProperty("id", p.id);
            o.addProperty("error", p.manifest == null ? p.error : null);
            o.addProperty("dir", p.dir.getPath());
            o.addProperty("repo", p.repo);
            o.addProperty("enabled", p.enabled);
            o.addProperty("setup", p.setupDone() ? "ok" : p.setup == null ? "" : p.setup);
            JsonArray missing = new JsonArray();
            p.missing.forEach(f -> missing.add(f.label));
            o.add("missing", missing);
            o.addProperty("busy", busy.contains(p.id));
            PluginRepo.Entry newer = p.manifest == null ? null : available(p.id, p.repo);
            if (newer != null && PluginRepo.compareVersions(newer.version, p.manifest.version) > 0) {
                o.addProperty("update", newer.version);
                o.addProperty("updateRepo", newer.repoUrl);
            }
            installed.add(o);
        }
        JsonArray available = new JsonArray();
        for (PluginRepo r : repos) {
            for (PluginRepo.Entry e : r.plugins) {
                if (seen.add(e.id)) {
                    JsonObject o = new JsonObject();
                    o.addProperty("id", e.id);
                    o.addProperty("repo", e.repoUrl);
                    o.addProperty("repoName", e.repoName);
                    o.addProperty("name", e.name);
                    o.addProperty("version", e.version);
                    o.addProperty("author", e.author);
                    o.addProperty("description", e.description);
                    o.addProperty("busy", busy.contains(e.id));
                    available.add(o);
                }
            }
        }
        JsonObject o = new JsonObject();
        o.add("installed", installed);
        o.add("available", available);
        o.add("errors", gson.toJsonTree(repoErrors));
        o.add("repos", gson.toJsonTree(repoUrls()));
        return o;
    }

    /** The pages plugins show in the window's own panel: "view" in plugin.json, and how to start what serves them. */
    private JsonArray views() {
        JsonArray out = new JsonArray();
        for (Plugins.Installed p : plugins.list()) {
            if (!p.ready()) {
                continue;
            }
            try {
                JsonObject o = JsonParser.parseString(Files.readString(p.dir.toPath().resolve("plugin.json"))).getAsJsonObject()
                        .getAsJsonObject("view");
                if (o == null) {
                    continue;
                }
                JsonArray command = new JsonArray();
                command.add(text(o, "command"));
                if (o.has("args")) {
                    o.getAsJsonArray("args").forEach(a -> command.add(a.getAsString().replace("${PLUGIN_DIR}", p.dir.getPath())));
                }
                Map<String, String> env = new HashMap<>(plugins.env(p));
                env.put("PATH", UserEnv.path());
                JsonObject view = new JsonObject();
                view.addProperty("id", p.id);
                view.addProperty("title", o.has("title") ? text(o, "title") : p.manifest.name);
                view.addProperty("path", o.has("path") ? text(o, "path") : "");
                view.add("open", o.has("open") ? o.getAsJsonArray("open") : new JsonArray());
                view.add("command", command);
                view.add("env", gson.toJsonTree(env));
                out.add(view);
            } catch (IOException | RuntimeException e) {
                // A broken entry only costs the plugin its view.
            }
        }
        return out;
    }

    /** What a plugin does, to show before it is installed. */
    private JsonObject summary(PluginManifest m) {
        JsonObject o = new JsonObject();
        o.addProperty("id", m.id);
        o.addProperty("name", m.name);
        o.addProperty("version", m.version);
        o.addProperty("description", m.description);
        o.addProperty("author", m.author);
        o.addProperty("homepage", m.homepage);
        o.add("packages", gson.toJsonTree(m.packages));
        o.addProperty("install", m.install);
        JsonArray tools = new JsonArray();
        for (PluginManifest.ToolDef t : m.tools) {
            JsonObject tool = new JsonObject();
            tool.addProperty("name", m.toolName(t));
            tool.addProperty("auto", t.autoApprove);
            tools.add(tool);
        }
        o.add("tools", tools);
        o.add("servers", gson.toJsonTree(m.mcpServers.keySet()));
        o.addProperty("skills", !m.skills.isEmpty());
        o.add("shellEnv", gson.toJsonTree(m.shellEnv));
        JsonArray asks = new JsonArray();
        m.config.forEach(f -> asks.add(f.label));
        o.add("asks", asks);
        return o;
    }

    private JsonObject config(String id) {
        Plugins.Installed p = plugins.get(id);
        if (p == null || p.manifest == null) {
            throw new IllegalArgumentException("This plugin is not installed");
        }
        Map<String, String> saved = plugins.config(id);
        JsonArray fields = new JsonArray();
        for (PluginManifest.Field f : p.manifest.config) {
            boolean secret = f.type == PluginManifest.FieldType.SECRET;
            JsonObject o = new JsonObject();
            o.addProperty("key", f.key);
            o.addProperty("label", f.label);
            o.addProperty("type", f.type.name().toLowerCase(Locale.ROOT));
            o.addProperty("required", f.required);
            o.addProperty("help", f.help);
            o.addProperty("default", f.defaultValue);
            o.add("options", gson.toJsonTree(f.options));
            o.addProperty("saved", !saved.getOrDefault(f.key, "").isEmpty());
            o.addProperty("value", secret ? "" : saved.getOrDefault(f.key, f.defaultValue));
            fields.add(o);
        }
        JsonObject o = new JsonObject();
        o.addProperty("name", p.manifest.name);
        o.add("fields", fields);
        return o;
    }

    /** The picture as base64, or null. Fetched here, so windows never load anything from the network. */
    private String icon(String repo, String id) {
        return icons.computeIfAbsent(repo + "|" + id, key -> {
            Plugins.Installed p = plugins.get(id);
            try {
                byte[] bytes = null;
                if (p != null && p.iconFile() != null && p.iconFile().length() < MAX_ICON) {
                    bytes = Files.readAllBytes(p.iconFile().toPath());
                } else if (repo != null && !repo.isEmpty() && entry(repo, id).iconUrl != null && !entry(repo, id).iconUrl.isEmpty()) {
                    try (Response r = repoHttp.newCall(new Request.Builder().url(entry(repo, id).iconUrl).build()).execute()) {
                        if (r.isSuccessful() && r.body() != null && r.body().contentLength() < MAX_ICON) {
                            bytes = r.body().byteStream().readNBytes(MAX_ICON);
                        }
                    }
                }
                return bytes == null ? null : Base64.getEncoder().encodeToString(bytes);
            } catch (IOException | RuntimeException e) {
                return null;
            }
        });
    }

    private interface Work {
        boolean run(CommandOutputListener log) throws Exception;
    }

    /** Does it in the background, with what it prints sent to the windows. */
    private void work(String id, Work work) {
        if (!busy.add(id)) {
            throw new IllegalStateException("This plugin is still being worked on");
        }
        changed();
        CommandOutputListener log = new CommandOutputListener() {
            @Override
            public void onOutput(String text) {
                log(id, text, null);
            }

            @Override
            public void onError(String text) {
                log(id, text, null);
            }
        };
        host.threads().execute(() -> {
            boolean ok = false;
            try {
                ok = work.run(log);
            } catch (Exception e) {
                log.onError("\n" + (e.getMessage() == null ? e.toString() : e.getMessage()) + "\n");
            } finally {
                busy.remove(id);
                try {
                    protectState();
                } catch (IOException e) {
                    log.onError("\n" + e + "\n");
                }
                log(id, "", ok);
                changed();
            }
        });
    }

    private void log(String id, String text, Boolean ok) {
        JsonObject o = new JsonObject();
        o.addProperty("plugin", id);
        o.addProperty("text", text);
        if (ok != null) {
            o.addProperty("ok", ok);
        }
        host.broadcast("plugin.log", o);
    }

    private void changed() {
        host.broadcast("plugins", new JsonObject());
    }

    private boolean setup(String id, CommandOutputListener log) throws Exception {
        boolean ok = plugins.runSetup(id, setupShell(), log);
        log.onOutput(ok ? "\nSetup finished.\n" : "\nSetup failed.\n");
        return ok;
    }

    /** Not protected: a setup has to install things. The user saw what it runs and agreed. */
    private ShellRunner setupShell() throws IOException {
        Path bin = Files.createDirectories(dirs.cache.resolve("plugin-setup"));
        for (String name : List.of("apt-get", "pkg", "apt-cache", "dpkg-query")) {
            Path file = bin.resolve(name);
            try (InputStream in = Extensions.class.getResourceAsStream("/packages.sh")) {
                Files.copy(in, file, StandardCopyOption.REPLACE_EXISTING);
            }
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"));
        }
        ShellRunner shell = new ShellRunner(null, dirs.cache.resolve("tmp"), List.of());
        shell.environment.put("PATH", bin + ":" + UserEnv.path());
        return shell;
    }

    /** It holds the tokens of plugins. */
    private void protectState() throws IOException {
        Path state = dirs.data.resolve("plugins.json");
        if (Files.exists(state)) {
            Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rw-------"));
        }
    }

    // ------------------------------------------------------------------

    private static String text(JsonObject p, String key) {
        return p.has(key) && !p.get(key).isJsonNull() ? p.get(key).getAsString() : "";
    }

    private static void deleteTree(Path dir) throws IOException {
        try (var paths = Files.walk(dir)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
