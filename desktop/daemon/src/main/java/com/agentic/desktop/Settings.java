package com.agentic.desktop;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.termux.agent.core.llm.ContextWindowDetector;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import okhttp3.Cache;
import okhttp3.OkHttpClient;
import okhttp3.Response;

/** Providers and preferences, in a file only the user can read. */
final class Settings {

    static final String[][] PRESETS = {
            {ClaudeCode.NAME, ClaudeCode.URL},
            {"llama.cpp (this computer)", "http://127.0.0.1:8080/v1"},
            {"Ollama (this computer)", "http://127.0.0.1:11434/v1"},
            {"OpenRouter", "https://openrouter.ai/api/v1"},
            {"OpenAI", "https://api.openai.com/v1"},
            {"Google Gemini", "https://generativelanguage.googleapis.com/v1beta/openai"},
            {"Groq", "https://api.groq.com/openai/v1"},
            {"DeepSeek", "https://api.deepseek.com/v1"},
            {"Mistral", "https://api.mistral.ai/v1"},
            {"OpenCode Zen", "https://opencode.ai/zen/v1"},
            {"OpenCode Go", "https://opencode.ai/zen/go/v1"},
    };

    static final class Provider {
        String id;
        String name = "";
        String baseUrl = "";
        /** Only while the system keyring cannot be used. */
        String apiKey = "";
        /** The key is in the system keyring. */
        boolean inKeyring;
        /** The key from there, once it was needed. */
        transient String key;
        String model = "";
        /** default, off, low, medium or high. */
        String effort = "default";
        List<String> models = new ArrayList<>();
    }

    /** What a server said about a model. */
    static final class ModelInfo {
        int contextWindow;
        String source = "";
        Boolean vision;
    }

    static final class Data {
        List<Provider> providers = new ArrayList<>();
        String active = "";
        boolean sandbox = true;
        boolean autoCompact = true;
        boolean defaultFree = false;
        boolean memory = true;
        /** Answers may be cards, charts and forms. */
        boolean openUi = true;
        /** The agent may use the calendar, and see what other apps notify the user of. */
        boolean calendar;
        boolean notifications;
        boolean camera;
        boolean location;
        boolean browser = true;
        /** Null uses the default one. */
        List<String> pluginRepos;
        /** auto asks the server; on or off decides it. */
        String vision = "auto";
        /** Tokens; 0 asks the server. */
        int contextWindow = 0;
        /** Empty uses the built-in one. */
        String systemPrompt = "";
        String lastWorkDir = "";
        Map<String, ModelInfo> modelInfo = new HashMap<>();
    }

    /** The system keyring, for the keys of providers. */
    interface Keys {
        /** Whether it works without asking the user anything. */
        boolean usable();

        java.util.Map<String, String> read() throws IOException;

        /** Returns only when the key was read back. */
        void write(String provider, String key) throws IOException;

        void remove(String provider) throws IOException;
    }

    private Keys keys;
    /** Asks Claude Code what it has. */
    java.util.function.Supplier<List<String>> claudeModels = List::of;
    private final Path file;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private final ContextWindowDetector detector;
    /** Models being asked about, so a message does not ask again what a window just did. */
    private final Map<String, CompletableFuture<ModelInfo>> asking = new HashMap<>();
    private Data data;

    Settings(Path config, Path cache) throws IOException {
        detector = detector(cache);
        Dirs.makePrivate(config);
        file = config.resolve("settings.json");
        try {
            data = gson.fromJson(Files.readString(file), Data.class);
        } catch (NoSuchFileException e) {
            // First start.
        } catch (RuntimeException e) {
            Path kept = file.resolveSibling("settings.broken.json");
            Files.move(file, kept, StandardCopyOption.REPLACE_EXISTING);
            System.err.println("settings were unreadable, kept as " + kept + ": " + e);
        }
        if (data == null) {
            data = new Data();
        }
        if (data.providers.isEmpty()) {
            Provider p = new Provider();
            p.id = newId();
            p.name = PRESETS[1][0];
            p.baseUrl = PRESETS[1][1];
            data.providers.add(p);
            data.active = p.id;
        }
    }

    synchronized Data data() {
        return data;
    }

    synchronized void save() throws IOException {
        Dirs.write(file, gson.toJson(data));
    }

    /** For the UI: everything except the keys themselves. */
    synchronized JsonObject view() {
        JsonObject o = gson.toJsonTree(data).getAsJsonObject();
        o.remove("modelInfo");
        for (int i = 0; i < data.providers.size(); i++) {
            JsonObject p = o.getAsJsonArray("providers").get(i).getAsJsonObject();
            p.remove("apiKey");
            p.remove("inKeyring");
            p.addProperty("hasKey", data.providers.get(i).inKeyring || !data.providers.get(i).apiKey.isEmpty());
        }
        Provider active = active();
        ModelInfo info = info(active, active.model);
        o.addProperty("detectedWindow", info == null ? 0 : info.contextWindow);
        o.addProperty("window", window(info));
        o.addProperty("detectedVision", info == null ? null : info.vision);
        o.addProperty("canSee", canSee(info));
        o.add("presets", gson.toJsonTree(PRESETS));
        o.addProperty("defaultPrompt", Prompt.DEFAULT);
        return o;
    }

    /** Whether to send pictures; unknown counts as yes, and the server says so if not. */
    synchronized boolean canSee(ModelInfo info) {
        return "on".equals(data.vision) || !"off".equals(data.vision) && (info == null || info.vision == null || info.vision);
    }

    private int window(ModelInfo info) {
        return data.contextWindow > 0 ? data.contextWindow : info == null ? 0 : info.contextWindow;
    }

    synchronized Provider active() {
        for (Provider p : data.providers) {
            if (p.id.equals(data.active)) {
                return p;
            }
        }
        return data.providers.get(0);
    }

    synchronized Provider provider(String id) {
        for (Provider p : data.providers) {
            if (p.id.equals(id)) {
                return p;
            }
        }
        throw new IllegalArgumentException("no such provider");
    }

    /** Adds a provider, or changes the one with this id. A missing apiKey keeps the saved one. */
    synchronized Provider saveProvider(JsonObject in) throws IOException {
        String baseUrl = in.get("baseUrl").getAsString().trim().replaceAll("/+$", "");
        if (ClaudeCode.is(baseUrl)) {
            baseUrl = ClaudeCode.URL; // Not a server: no address to enter, and no key.
        } else if (!baseUrl.matches("https?://[^/\\s]+.*")) {
            throw new IllegalArgumentException("The address must start with http:// or https://");
        }
        boolean added = !in.has("id") || in.get("id").isJsonNull();
        Provider p = added ? new Provider() : provider(in.get("id").getAsString());
        if (added) {
            p.id = newId();
        }
        boolean moved = !baseUrl.equals(p.baseUrl);
        p.baseUrl = baseUrl;
        if (in.has("apiKey") && !in.get("apiKey").isJsonNull()) {
            setKey(p, in.get("apiKey").getAsString().trim());
        } else if (moved) {
            setKey(p, ""); // A key is never sent to a server it was not entered for.
        }
        String name = in.has("name") ? in.get("name").getAsString().trim() : "";
        p.name = name.isEmpty() ? guessName(baseUrl) : name;
        if (moved) {
            p.models = new ArrayList<>();
        }
        if (moved && ClaudeCode.is(baseUrl)) {
            p.model = "default";
        }
        if (added) {
            data.providers.add(p);
            data.active = p.id;
        }
        save();
        return p;
    }

    synchronized void deleteProvider(String id) throws IOException {
        if (data.providers.size() <= 1) {
            throw new IllegalArgumentException("The last provider cannot be removed");
        }
        setKey(provider(id), "");
        data.providers.removeIf(p -> p.id.equals(id));
        if (id.equals(data.active)) {
            data.active = data.providers.get(0).id;
        }
        save();
    }

    synchronized void useKeyring(Keys keys) {
        this.keys = keys;
    }

    /** The provider's key, from wherever it is. May ask the user to unlock their keyring. */
    synchronized String key(Provider p) throws IOException {
        if (!p.inKeyring) {
            return p.apiKey;
        }
        if (p.key == null) {
            java.util.Map<String, String> saved = keys.read();
            for (Provider each : data.providers) {
                if (each.inKeyring) {
                    each.key = saved.get(each.id);
                }
            }
            if (p.key == null) {
                throw new IOException("The API key of " + p.name + " is no longer in the system keyring. Enter it again in Settings.");
            }
        }
        return p.key;
    }

    private void setKey(Provider p, String key) {
        boolean had = p.inKeyring;
        p.inKeyring = false;
        p.key = null;
        p.apiKey = key;
        if (keys != null && !key.isEmpty() && keys.usable()) {
            moveKey(p);
        }
        if (had && !p.inKeyring) {
            try {
                keys.remove(p.id);
            } catch (IOException e) {
                System.err.println("an old key stays in the keyring: " + e.getMessage());
            }
        }
    }

    /** Out of the file only once the keyring has it. */
    private void moveKey(Provider p) {
        try {
            keys.write(p.id, p.apiKey);
            p.key = p.apiKey;
            p.apiKey = "";
            p.inKeyring = true;
        } catch (IOException e) {
            System.err.println("the key stays in the settings file: " + e.getMessage());
        }
    }

    /** Moves keys saved in the file to the keyring. */
    synchronized void moveKeys() {
        boolean moved = false;
        for (Provider p : data.providers) {
            if (!p.apiKey.isEmpty()) {
                moveKey(p);
                moved |= p.inKeyring;
            }
        }
        if (moved) {
            try {
                save();
            } catch (IOException e) {
                System.err.println("could not save settings: " + e);
            }
        }
    }

    private static String guessName(String baseUrl) {
        for (String[] preset : PRESETS) {
            if (preset[1].equalsIgnoreCase(baseUrl)) {
                return preset[0];
            }
        }
        return URI.create(baseUrl).getAuthority();
    }

    private static String newId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /** Asks the provider for its models. Blocking. */
    List<String> fetchModels(String providerId) throws IOException {
        Provider p = provider(providerId);
        String baseUrl = p.baseUrl;
        boolean claude = ClaudeCode.is(baseUrl); // Its own order: the newest first.
        List<String> models = new ArrayList<>(claude ? claudeModels.get() : detector.listModels(baseUrl, key(p)));
        if (!claude) {
            models.sort(String.CASE_INSENSITIVE_ORDER);
        }
        synchronized (this) {
            if (!models.isEmpty() && baseUrl.equals(p.baseUrl)) {
                p.models = models;
                if (p.model.isEmpty() && models.size() == 1) {
                    p.model = models.get(0);
                }
                save();
            }
        }
        return models;
    }

    synchronized ModelInfo info(Provider p, String model) {
        return data.modelInfo.get(p.baseUrl + "|" + model);
    }

    /** The public list of models, asked only when the server itself says nothing, is kept for a day. */
    private static ContextWindowDetector detector(Path cache) {
        String list = System.getenv().getOrDefault("AGENTIC_MODELS_DEV", ContextWindowDetector.MODELS_DEV_URL);
        return new ContextWindowDetector(new OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .cache(new Cache(cache.resolve("models").toFile(), 20_000_000))
                .addNetworkInterceptor(chain -> {
                    Response response = chain.proceed(chain.request());
                    boolean keep = chain.request().url().toString().equals(list) && response.isSuccessful();
                    return response.newBuilder().removeHeader("Pragma")
                            .header("Cache-Control", keep ? "public, max-age=86400" : "no-store").build();
                }).build(), list);
    }

    /** As {@link #detect}, but a message does not wait long for it: the next one uses what comes later. */
    ModelInfo detectSoon(Provider p, String model) {
        ModelInfo known = info(p, model);
        if (known != null) {
            return known;
        }
        if (ClaudeCode.is(p.baseUrl)) {
            return new ModelInfo(); // Not a server to ask.
        }
        CompletableFuture<ModelInfo> answer;
        String id = p.baseUrl + "|" + model;
        synchronized (asking) {
            answer = asking.get(id);
            if (answer == null) {
                CompletableFuture<ModelInfo> started = new CompletableFuture<>();
                asking.put(id, answer = started);
                Thread thread = new Thread(() -> {
                    try {
                        started.complete(detect(p, model, false));
                    } catch (RuntimeException e) {
                        started.complete(new ModelInfo());
                    } finally {
                        synchronized (asking) {
                            asking.remove(id);
                        }
                    }
                }, "model-info");
                thread.setDaemon(true);
                thread.start();
            }
        }
        try {
            return answer.get(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            // Goes on without knowing.
        }
        return new ModelInfo();
    }

    /** What is known about a model, asking its server the first time. Blocking. */
    ModelInfo detect(Provider p, String model, boolean again) {
        ModelInfo known = info(p, model);
        if (known != null && !again) {
            return known;
        }
        ModelInfo info = new ModelInfo();
        if (ClaudeCode.is(p.baseUrl)) {
            return info;
        }
        String key;
        try {
            key = key(p);
        } catch (IOException e) {
            return info;
        }
        ContextWindowDetector.Result window = detector.detect(p.baseUrl, key, model);
        if (window != null) {
            info.contextWindow = window.tokens;
            info.source = window.source;
        }
        info.vision = detector.detectVision(p.baseUrl, key, model);
        if (window == null && info.vision == null) {
            return info; // Nothing learned: ask again next time.
        }
        synchronized (this) {
            data.modelInfo.put(p.baseUrl + "|" + model, info);
            try {
                save();
            } catch (IOException e) {
                System.err.println("could not save settings: " + e);
            }
        }
        return info;
    }

    /**
     * Request fields for the chosen reasoning effort. Local servers also get the switch Qwen-style
     * chat templates use; hosted ones do not, because some reject fields they do not know.
     */
    synchronized JsonObject reasoningBody(Provider p, String model) {
        JsonObject body = new JsonObject();
        ModelInfo info = info(p, model);
        String source = info == null ? "" : info.source.toLowerCase(Locale.ROOT);
        boolean local = source.contains("llama") || isLocal(p.baseUrl);
        int budget = com.termux.agent.core.llm.LlmRequest.thinkingBudget(p.effort);
        if (local && budget > 0) {
            body.addProperty("thinking_budget_tokens", budget);
        }
        if ("default".equals(p.effort)) {
            return body;
        }
        boolean off = "off".equals(p.effort);
        body.addProperty("reasoning_effort", off ? "none" : p.effort);
        if (local) {
            JsonObject kwargs = new JsonObject();
            kwargs.addProperty("enable_thinking", !off);
            if (!off) {
                kwargs.addProperty("reasoning_effort", p.effort);
            }
            body.add("chat_template_kwargs", kwargs);
        }
        return body;
    }

    /** A server on this computer or the local network. */
    static boolean isLocal(String baseUrl) {
        String host;
        try {
            host = URI.create(baseUrl).getHost();
        } catch (IllegalArgumentException e) {
            return false;
        }
        return host != null && (host.equalsIgnoreCase("localhost") || host.endsWith(".local") || host.equals("[::1]")
                || host.matches("(127|10)\\.\\d+\\.\\d+\\.\\d+|192\\.168\\.\\d+\\.\\d+|172\\.(1[6-9]|2\\d|3[01])\\.\\d+\\.\\d+"));
    }
}
