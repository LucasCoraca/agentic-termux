package com.termux.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.text.TextUtils;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Several OpenAI-compatible API providers (name, base URL, key). One is active at a time; its
 * URL, key and model are mirrored into the classic {@link AgentPrefs#BASE_URL},
 * {@link AgentPrefs#API_KEY} and {@link AgentPrefs#MODEL} keys, so everything that reads those
 * keeps working. Each provider remembers the model last used with it and caches its model list
 * so the picker opens instantly.
 */
public final class AgentProviders {

    private static final String KEY_PROVIDERS = "providers";
    private static final String KEY_ACTIVE = "provider_active";
    private static final String KEY_MODELS_PREFIX = "provider_models:";

    @androidx.annotation.Keep
    public static final class Provider {
        public String id;
        public String name;
        public String baseUrl;
        public String apiKey;
        /** Model last selected with this provider. */
        public String model;
        /** One of the EFFORT_* values; null = not chosen yet (see {@link #effort}). */
        public String reasoningEffort;

        public Provider copy() {
            Provider p = new Provider();
            p.id = id;
            p.name = name;
            p.baseUrl = baseUrl;
            p.apiKey = apiKey;
            p.model = model;
            p.reasoningEffort = reasoningEffort;
            return p;
        }
    }

    /**
     * Not a server: turns are run by Claude Code in Termux, signed in with the user's own Claude
     * account. The app installs it and opens its sign-in the first time.
     */
    public static final String CLAUDE_CODE_URL = "claude-code://termux";
    public static final String CLAUDE_CODE_NAME = "Claude Code";
    /** Offered until Claude Code is installed and can say what it has; "default" leaves the choice to it. */
    private static final String[] CLAUDE_CODE_MODELS = {"default", "opus", "sonnet", "haiku"};
    /**
     * The current models by their full names, offered besides what Claude Code lists: the Claude
     * Code that runs in Termux is an older one and only lists the models of its day.
     */
    private static final String[] CLAUDE_CODE_NEWER = {
            "claude-fable-5-2", "claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5"};

    public static boolean isClaudeCode(String baseUrl) {
        return baseUrl != null && baseUrl.startsWith("claude-code://");
    }

    /** Known endpoints offered when adding a provider: Claude Code, then OpenAI-compatible servers. */
    public static final String[][] PRESETS = {
            {CLAUDE_CODE_NAME, CLAUDE_CODE_URL},
            {"OpenCode Zen", "https://opencode.ai/zen/v1"},
            {"OpenCode Go", "https://opencode.ai/zen/go/v1"},
            {"OpenRouter", "https://openrouter.ai/api/v1"},
            {"OpenAI", "https://api.openai.com/v1"},
            {"Google Gemini", "https://generativelanguage.googleapis.com/v1beta/openai"},
            {"Groq", "https://api.groq.com/openai/v1"},
            {"DeepSeek", "https://api.deepseek.com/v1"},
            {"Mistral", "https://api.mistral.ai/v1"},
            {"Ollama (this phone)", "http://127.0.0.1:11434/v1"},
    };

    public static final String EFFORT_DEFAULT = "default";
    public static final String EFFORT_OFF = "off";
    public static final String EFFORT_LOW = "low";
    public static final String EFFORT_MEDIUM = "medium";
    public static final String EFFORT_HIGH = "high";
    public static final String[] EFFORTS = {EFFORT_DEFAULT, EFFORT_OFF, EFFORT_LOW, EFFORT_MEDIUM, EFFORT_HIGH};

    private AgentProviders() {
    }

    /**
     * Reasoning effort for a provider. Providers saved before this setting existed keep their old
     * behaviour: local servers had thinking switched off unless "Enable model thinking" was on.
     */
    public static String effort(Context c, Provider p) {
        if (p != null && p.reasoningEffort != null) {
            return p.reasoningEffort;
        }
        boolean legacyThinking = prefs(c).getBoolean(AgentPrefs.THINKING, false);
        return p != null && isLocal(c, p.baseUrl) && !legacyThinking ? EFFORT_OFF : EFFORT_DEFAULT;
    }

    public static synchronized void setEffort(Context c, String providerId, String effort) {
        for (Provider p : list(c)) {
            if (p.id.equals(providerId)) {
                Provider copy = p.copy();
                copy.reasoningEffort = effort;
                save(c, copy);
                return;
            }
        }
    }

    /**
     * Request fields for the chosen effort. {@code reasoning_effort} is the OpenAI-style field
     * (also read by llama.cpp's gpt-oss templates). Local llama.cpp/Ollama servers additionally get
     * {@code chat_template_kwargs.enable_thinking}, the switch Qwen-style templates use; hosted APIs
     * never get it because some reject unknown fields.
     */
    public static JsonObject reasoningBody(Context c, Provider p, String model) {
        JsonObject body = new JsonObject();
        String effort = effort(c, p);
        if (EFFORT_DEFAULT.equals(effort)) {
            return body;
        }
        boolean off = EFFORT_OFF.equals(effort);
        body.addProperty("reasoning_effort", off ? "none" : effort);
        if (p != null && isLocal(c, p.baseUrl, model)) {
            JsonObject kwargs = new JsonObject();
            kwargs.addProperty("enable_thinking", !off);
            if (!off) {
                kwargs.addProperty("reasoning_effort", effort);
            }
            body.add("chat_template_kwargs", kwargs);
        }
        return body;
    }

    private static boolean isLocal(Context c, String baseUrl) {
        return isLocal(c, baseUrl, null);
    }

    /** A server on this phone or the LAN, or one detected as llama.cpp/Ollama. */
    static boolean isLocal(Context c, String baseUrl, String model) {
        if (baseUrl == null) {
            return false;
        }
        if (model != null) {
            String source = AgentContextWindows.cachedSource(c, baseUrl, model);
            if (source != null && (source.contains("llama.cpp") || source.toLowerCase(java.util.Locale.ROOT).contains("ollama"))) {
                return true;
            }
        }
        String host;
        try {
            host = android.net.Uri.parse(baseUrl).getHost();
        } catch (Exception e) {
            return false;
        }
        if (host == null) {
            return false;
        }
        host = host.toLowerCase(java.util.Locale.ROOT);
        if (host.equals("localhost") || host.endsWith(".local") || host.equals("::1") || host.startsWith("127.")
                || host.startsWith("10.") || host.startsWith("192.168.")) {
            return true;
        }
        if (host.startsWith("172.")) {
            String[] parts = host.split("\\.");
            try {
                int second = Integer.parseInt(parts[1]);
                return second >= 16 && second <= 31;
            } catch (Exception ignored) {
                return false;
            }
        }
        return false;
    }

    private static SharedPreferences prefs(Context c) {
        return AgentPrefs.get(c);
    }

    /** All providers; on first use, migrates the single URL/key configured before. */
    public static synchronized List<Provider> list(Context c) {
        List<Provider> list = parse(prefs(c).getString(KEY_PROVIDERS, null));
        if (list.isEmpty()) {
            Provider p = new Provider();
            p.id = newId();
            p.baseUrl = AgentPrefs.baseUrl(c);
            p.apiKey = AgentPrefs.apiKey(c);
            p.name = guessName(p.baseUrl);
            p.model = AgentPrefs.model(c);
            list.add(p);
            prefs(c).edit().putString(KEY_PROVIDERS, toJson(list)).putString(KEY_ACTIVE, p.id).apply();
        }
        return list;
    }

    public static Provider get(Context c, String id) {
        for (Provider p : list(c)) {
            if (p.id.equals(id)) {
                return p;
            }
        }
        return null;
    }

    public static synchronized Provider active(Context c) {
        List<Provider> list = list(c);
        String id = prefs(c).getString(KEY_ACTIVE, null);
        for (Provider p : list) {
            if (p.id.equals(id)) {
                return p;
            }
        }
        return list.get(0);
    }

    /** Makes {@code id} active with {@code model} (null: the provider's last model). */
    public static synchronized void activate(Context c, String id, String model) {
        List<Provider> list = list(c);
        for (Provider p : list) {
            if (p.id.equals(id)) {
                if (!TextUtils.isEmpty(model)) {
                    p.model = model;
                }
                String useModel = TextUtils.isEmpty(p.model) ? AgentPrefs.model(c) : p.model;
                p.model = useModel;
                prefs(c).edit()
                        .putString(KEY_PROVIDERS, toJson(list))
                        .putString(KEY_ACTIVE, p.id)
                        .putString(AgentPrefs.BASE_URL, p.baseUrl)
                        .putString(AgentPrefs.API_KEY, p.apiKey == null ? "" : p.apiKey)
                        .putString(AgentPrefs.MODEL, useModel)
                        .apply();
                return;
            }
        }
    }

    /** Sets the model of the active provider. */
    public static void setModel(Context c, String model) {
        activate(c, active(c).id, model);
    }

    /** Adds or replaces (by id) a provider; keeps the active mirror in sync. */
    public static synchronized Provider save(Context c, Provider provider) {
        List<Provider> list = list(c);
        if (TextUtils.isEmpty(provider.id)) {
            provider.id = newId();
        }
        if (TextUtils.isEmpty(provider.name)) {
            provider.name = guessName(provider.baseUrl);
        }
        boolean replaced = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(provider.id)) {
                Provider old = list.get(i);
                if (!TextUtils.equals(old.baseUrl, provider.baseUrl) || !TextUtils.equals(old.apiKey, provider.apiKey)) {
                    prefs(c).edit().remove(KEY_MODELS_PREFIX + provider.id).apply();
                }
                list.set(i, provider);
                replaced = true;
            }
        }
        if (!replaced) {
            list.add(provider);
        }
        prefs(c).edit().putString(KEY_PROVIDERS, toJson(list)).apply();
        if (provider.id.equals(active(c).id)) {
            activate(c, provider.id, null);
        }
        return provider;
    }

    /** Removes a provider (never the last one). Activates another if it was active. */
    public static synchronized boolean delete(Context c, String id) {
        List<Provider> list = list(c);
        if (list.size() <= 1) {
            return false;
        }
        boolean wasActive = id.equals(active(c).id);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).id.equals(id)) {
                list.remove(i);
                break;
            }
        }
        prefs(c).edit().putString(KEY_PROVIDERS, toJson(list)).remove(KEY_MODELS_PREFIX + id).apply();
        if (wasActive) {
            activate(c, list.get(0).id, null);
        }
        return true;
    }

    // ------------------------------------------------------------------ model list cache

    public static List<String> cachedModels(Context c, String id) {
        List<String> out = new ArrayList<>();
        String json = prefs(c).getString(KEY_MODELS_PREFIX + id, null);
        if (json == null) {
            return out;
        }
        try {
            for (JsonElement e : JsonParser.parseString(json).getAsJsonArray()) {
                out.add(e.getAsString());
            }
        } catch (RuntimeException ignored) {
        }
        return out;
    }

    public static void cacheModels(Context c, String id, List<String> models) {
        JsonArray array = new JsonArray();
        for (String m : models) {
            array.add(m);
        }
        prefs(c).edit().putString(KEY_MODELS_PREFIX + id, array.toString()).apply();
    }

    /** Fetches a provider's model list (blocking); sorted, cached when non-empty. */
    public static List<String> fetchModels(Context c, Provider p) {
        if (isClaudeCode(p.baseUrl)) {
            // Asked of Claude Code itself, so the list follows the account and the installed version.
            List<String> listed = com.termux.agent.core.claudecode.ClaudeCodeEngine.models(
                    AgentExtensions.shellPath(c), AgentExtensions.termuxEnv(c), 45_000);
            if (listed.isEmpty()) {
                listed.addAll(java.util.Arrays.asList(CLAUDE_CODE_MODELS));
            }
            for (String newer : CLAUDE_CODE_NEWER) {
                if (!listed.contains(newer)) {
                    listed.add(newer);
                }
            }
            cacheModels(c, p.id, listed);
            return listed;
        }
        List<String> models = new ArrayList<>(AgentContextWindows.listModels(p.baseUrl, p.apiKey));
        Collections.sort(models, String.CASE_INSENSITIVE_ORDER);
        if (!models.isEmpty()) {
            cacheModels(c, p.id, models);
        }
        return models;
    }

    // ------------------------------------------------------------------ helpers

    static String newId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    /** "api.openai.com" → preset name or host, for providers added without a name. */
    public static String guessName(String baseUrl) {
        if (baseUrl == null) {
            return "Provider";
        }
        for (String[] preset : PRESETS) {
            if (normalize(preset[1]).equals(normalize(baseUrl))) {
                return preset[0];
            }
        }
        try {
            Uri uri = Uri.parse(baseUrl.trim());
            String host = uri.getHost();
            if (host != null) {
                return uri.getPort() > 0 ? host + ":" + uri.getPort() : host;
            }
        } catch (RuntimeException ignored) {
        }
        return baseUrl;
    }

    private static String normalize(String url) {
        return url.trim().replaceAll("/+$", "").toLowerCase(java.util.Locale.ROOT);
    }

    private static List<Provider> parse(String json) {
        List<Provider> out = new ArrayList<>();
        if (TextUtils.isEmpty(json)) {
            return out;
        }
        try {
            Gson gson = new Gson();
            for (JsonElement e : JsonParser.parseString(json).getAsJsonArray()) {
                Provider p = gson.fromJson(e, Provider.class);
                if (p != null && !TextUtils.isEmpty(p.id) && !TextUtils.isEmpty(p.baseUrl)) {
                    out.add(p);
                }
            }
        } catch (RuntimeException ignored) {
        }
        return out;
    }

    private static String toJson(List<Provider> list) {
        JsonArray array = new JsonArray();
        Gson gson = new Gson();
        for (Provider p : list) {
            JsonObject o = gson.toJsonTree(p).getAsJsonObject();
            array.add(o);
        }
        return array.toString();
    }
}
