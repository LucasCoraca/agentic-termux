package com.termux.agent.core.llm;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Finds a model's context window by asking the server. OpenAI-compatible APIs have no standard
 * field for it, so this tries, in order:
 * <ol>
 *   <li>llama.cpp {@code GET /props} (the runtime {@code n_ctx}), also via llama-swap's
 *       {@code /upstream/<model>/props};</li>
 *   <li>{@code GET /v1/models}: vLLM {@code max_model_len}, OpenRouter/Together
 *       {@code context_length}, Groq {@code context_window}, LM Studio
 *       {@code loaded_context_length}, Mistral {@code max_context_length}, ...;</li>
 *   <li>Ollama {@code POST /api/show} ({@code num_ctx} or {@code *.context_length});</li>
 *   <li>the models.dev registry (used by OpenCode) for hosted models that report nothing.</li>
 * </ol>
 */
public final class ContextWindowDetector {

    public static final String MODELS_DEV_URL = "https://models.dev/api.json";

    /** Detected window and where it came from (shown to the user). */
    public static final class Result {
        public final int tokens;
        public final String source;

        public Result(int tokens, String source) {
            this.tokens = tokens;
            this.source = source;
        }
    }

    /** Runtime-size fields first: they reflect what the server was started with. */
    private static final String[] MODEL_FIELDS = {
            "loaded_context_length", "max_model_len", "context_length", "context_window",
            "max_context_length", "max_input_tokens", "input_token_limit", "inputTokenLimit",
            "context_size", "n_ctx", "max_seq_len", "max_tokens_context",
    };

    private final OkHttpClient httpClient;
    private final String modelsDevUrl;

    public ContextWindowDetector(OkHttpClient httpClient) {
        this(httpClient, MODELS_DEV_URL);
    }

    public ContextWindowDetector(OkHttpClient httpClient, String modelsDevUrl) {
        this.httpClient = httpClient;
        this.modelsDevUrl = modelsDevUrl;
    }

    /** Returns null when nothing reported a context size. Never throws. */
    public Result detect(String baseUrl, String apiKey, String model) {
        String v1 = normalizeV1(baseUrl);
        String root = v1.endsWith("/v1") ? v1.substring(0, v1.length() - 3) : v1;
        String encodedModel = model == null ? "" : urlEncode(model);

        int n = llamaCppProps(get(root + "/props?model=" + encodedModel, apiKey));
        if (n > 0) {
            return new Result(n, "llama.cpp /props");
        }
        n = llamaCppProps(get(root + "/upstream/" + encodedModel + "/props", apiKey));
        if (n > 0) {
            return new Result(n, "llama-swap /props");
        }
        n = fromModelsList(get(v1 + "/models", apiKey), model);
        if (n > 0) {
            return new Result(n, "/v1/models");
        }
        n = ollamaShow(post(root + "/api/show", apiKey, "{\"model\":" + jsonString(model) + "}"));
        if (n > 0) {
            return new Result(n, "Ollama /api/show");
        }
        if (modelsDevUrl != null && !modelsDevUrl.isEmpty()) {
            n = fromModelsDev(get(modelsDevUrl, null), model, hostOf(v1));
            if (n > 0) {
                return new Result(n, "models.dev");
            }
        }
        return null;
    }

    /**
     * Whether {@code model} accepts images: {@code TRUE}/{@code FALSE} when the server (or
     * models.dev) says so, otherwise a guess from the model name, or {@code null} if unknown.
     * Never throws.
     */
    public Boolean detectVision(String baseUrl, String apiKey, String model) {
        String v1 = normalizeV1(baseUrl);
        String root = v1.endsWith("/v1") ? v1.substring(0, v1.length() - 3) : v1;
        String encodedModel = model == null ? "" : urlEncode(model);
        Boolean b = visionFromEntry(findModelEntry(get(v1 + "/models", apiKey), model));
        if (b != null) {
            return b;
        }
        b = visionFromProps(get(root + "/props?model=" + encodedModel, apiKey));
        if (b == null) {
            b = visionFromProps(get(root + "/upstream/" + encodedModel + "/props", apiKey));
        }
        if (b != null) {
            return b;
        }
        b = visionFromOllama(post(root + "/api/show", apiKey, "{\"model\":" + jsonString(model) + "}"));
        if (b != null) {
            return b;
        }
        if (modelsDevUrl != null && !modelsDevUrl.isEmpty()) {
            b = visionFromModelsDev(get(modelsDevUrl, null), model, hostOf(v1));
            if (b != null) {
                return b;
            }
        }
        return visionFromName(model);
    }

    /**
     * Reads vision support from one {@code /v1/models} entry: OpenRouter/llama-swap
     * {@code architecture.input_modalities}, models.dev/OpenCode {@code modalities.input},
     * llama-swap {@code capabilities.vision}, or a capabilities array containing "vision".
     */
    static Boolean visionFromEntry(JsonObject m) {
        if (m == null) {
            return null;
        }
        JsonObject arch = obj(m, "architecture");
        if (arch != null && arch.has("input_modalities") && arch.get("input_modalities").isJsonArray()) {
            return containsImage(arch.getAsJsonArray("input_modalities"));
        }
        JsonElement modalities = m.get("modalities");
        if (modalities != null && modalities.isJsonObject()) {
            JsonObject mo = modalities.getAsJsonObject();
            if (mo.has("input") && mo.get("input").isJsonArray()) {
                return containsImage(mo.getAsJsonArray("input"));
            }
            if (mo.has("vision") && mo.get("vision").isJsonPrimitive()) {
                return mo.get("vision").getAsBoolean();
            }
        } else if (modalities != null && modalities.isJsonArray()) {
            return containsImage(modalities.getAsJsonArray());
        }
        JsonElement caps = m.get("capabilities");
        if (caps != null && caps.isJsonObject()) {
            JsonElement v = caps.getAsJsonObject().get("vision");
            if (v != null && v.isJsonPrimitive()) {
                return v.getAsBoolean();
            }
        } else if (caps != null && caps.isJsonArray()) {
            return containsImage(caps.getAsJsonArray());
        }
        return null;
    }

    /** llama.cpp {@code /props}: {@code "modalities": {"vision": true}}. */
    static Boolean visionFromProps(JsonObject props) {
        JsonObject mo = props == null ? null : obj(props, "modalities");
        if (mo != null && mo.has("vision") && mo.get("vision").isJsonPrimitive()) {
            return mo.get("vision").getAsBoolean();
        }
        return null;
    }

    /** Ollama {@code /api/show}: {@code "capabilities": ["completion", "vision"]}. */
    static Boolean visionFromOllama(JsonObject show) {
        if (show != null && show.has("capabilities") && show.get("capabilities").isJsonArray()) {
            return containsImage(show.getAsJsonArray("capabilities"));
        }
        return null;
    }

    static Boolean visionFromModelsDev(JsonObject registry, String model, String host) {
        if (registry == null || model == null) {
            return null;
        }
        String wanted = stripProvider(model);
        Boolean any = null;
        for (Map.Entry<String, JsonElement> provider : registry.entrySet()) {
            if (!provider.getValue().isJsonObject()) {
                continue;
            }
            JsonObject p = provider.getValue().getAsJsonObject();
            JsonObject models = obj(p, "models");
            if (models == null) {
                continue;
            }
            JsonElement m = models.get(model);
            if (m == null) {
                m = models.get(wanted);
            }
            if (m == null || !m.isJsonObject()) {
                continue;
            }
            Boolean b = visionFromEntry(m.getAsJsonObject());
            if (b == null) {
                continue;
            }
            String api = str(p, "api");
            if (host != null && api != null && host.equals(hostOf(api))) {
                return b;
            }
            if (any == null) {
                any = b;
            }
        }
        return any;
    }

    /** Last resort: well-known vision model names. Null when the name says nothing. */
    static Boolean visionFromName(String model) {
        if (model == null) {
            return null;
        }
        String n = stripProvider(model).toLowerCase(java.util.Locale.ROOT);
        if (n.matches(".*(vision|[-_.]vl([-_.]|$)|llava|pixtral|bakllava|moondream|minicpm-v|gpt-4o|gpt-4\\.1|gpt-5"
                + "|claude|gemini|gemma-?3|llama-?4|glm-\\d(\\.\\d)?v|internvl|qvq|omni).*")) {
            return Boolean.TRUE;
        }
        return null;
    }

    private static boolean containsImage(JsonArray values) {
        for (JsonElement e : values) {
            if (e.isJsonPrimitive()) {
                String v = e.getAsString().toLowerCase(java.util.Locale.ROOT);
                if (v.equals("image") || v.equals("vision") || v.startsWith("image")) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The {@code /v1/models} entry for {@code model} (or the only entry), or null. */
    static JsonObject findModelEntry(JsonObject list, String model) {
        if (list == null) {
            return null;
        }
        JsonArray data = list.has("data") && list.get("data").isJsonArray()
                ? list.getAsJsonArray("data")
                : list.has("models") && list.get("models").isJsonArray() ? list.getAsJsonArray("models") : null;
        if (data == null) {
            return null;
        }
        for (JsonElement el : data) {
            if (!el.isJsonObject()) {
                continue;
            }
            JsonObject m = el.getAsJsonObject();
            String id = str(m, "id");
            if (id == null) {
                id = str(m, "name");
            }
            if (id != null && model != null && (id.equals(model) || stripProvider(id).equals(stripProvider(model)))) {
                return m;
            }
        }
        return data.size() == 1 && data.get(0).isJsonObject() ? data.get(0).getAsJsonObject() : null;
    }

    /** Model ids from {@code GET /v1/models}; empty when the server does not list them. */
    public List<String> listModels(String baseUrl, String apiKey) {
        List<String> ids = new ArrayList<>();
        JsonObject list = get(normalizeV1(baseUrl) + "/models", apiKey);
        if (list == null) {
            return ids;
        }
        JsonArray data = list.has("data") && list.get("data").isJsonArray()
                ? list.getAsJsonArray("data")
                : list.has("models") && list.get("models").isJsonArray() ? list.getAsJsonArray("models") : null;
        if (data == null) {
            return ids;
        }
        for (JsonElement el : data) {
            if (el.isJsonObject()) {
                String id = str(el.getAsJsonObject(), "id");
                if (id == null) {
                    id = str(el.getAsJsonObject(), "name");
                }
                if (id != null && !id.isEmpty() && !ids.contains(id)) {
                    ids.add(id);
                }
            } else if (el.isJsonPrimitive()) {
                ids.add(el.getAsString());
            }
        }
        return ids;
    }

    static int llamaCppProps(JsonObject props) {
        if (props == null) {
            return 0;
        }
        JsonObject settings = obj(props, "default_generation_settings");
        int n = settings == null ? 0 : positiveInt(settings, "n_ctx");
        if (n <= 0) {
            n = positiveInt(props, "n_ctx");
        }
        if (n > 0 && settings != null) {
            // n_ctx is shared by all slots; each request gets n_ctx / total_slots.
            int slots = positiveInt(props, "total_slots");
            if (slots > 1 && !bool(props, "kv_unified")) {
                n = n / slots;
            }
        }
        return n;
    }

    static int fromModelsList(JsonObject list, String model) {
        if (list == null) {
            return 0;
        }
        JsonArray data = list.has("data") && list.get("data").isJsonArray()
                ? list.getAsJsonArray("data")
                : list.has("models") && list.get("models").isJsonArray() ? list.getAsJsonArray("models") : null;
        if (data == null) {
            return 0;
        }
        JsonObject match = null;
        for (JsonElement el : data) {
            if (!el.isJsonObject()) {
                continue;
            }
            JsonObject m = el.getAsJsonObject();
            String id = str(m, "id");
            if (id == null) {
                id = str(m, "name");
            }
            if (id != null && model != null && (id.equals(model) || stripProvider(id).equals(stripProvider(model)))) {
                match = m;
                break;
            }
        }
        if (match == null && data.size() == 1 && data.get(0).isJsonObject()) {
            match = data.get(0).getAsJsonObject();
        }
        if (match == null) {
            return 0;
        }
        int n = firstField(match);
        if (n > 0) {
            return n;
        }
        for (String nested : new String[]{"top_provider", "meta", "limit", "limits", "capabilities"}) {
            JsonObject o = obj(match, nested);
            if (o != null) {
                n = firstField(o);
                if (n <= 0) {
                    n = positiveInt(o, "context");
                }
                if (n <= 0 && "meta".equals(nested)) {
                    // llama.cpp: the model's training context, an upper bound.
                    n = positiveInt(o, "n_ctx_train");
                }
                if (n > 0) {
                    return n;
                }
            }
        }
        return 0;
    }

    static int ollamaShow(JsonObject show) {
        if (show == null) {
            return 0;
        }
        String params = str(show, "parameters");
        if (params != null) {
            for (String line : params.split("\n")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length == 2 && parts[0].equals("num_ctx")) {
                    try {
                        return Integer.parseInt(parts[1]);
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }
        JsonObject info = obj(show, "model_info");
        if (info != null) {
            for (Map.Entry<String, JsonElement> e : info.entrySet()) {
                if (e.getKey().endsWith(".context_length")) {
                    int n = asInt(e.getValue());
                    if (n > 0) {
                        return n;
                    }
                }
            }
        }
        return 0;
    }

    /** models.dev: {provider: {api?, models: {id: {limit: {context}}}}}. Prefers the matching host. */
    static int fromModelsDev(JsonObject registry, String model, String host) {
        if (registry == null || model == null) {
            return 0;
        }
        String wanted = stripProvider(model);
        int any = 0;
        for (Map.Entry<String, JsonElement> provider : registry.entrySet()) {
            if (!provider.getValue().isJsonObject()) {
                continue;
            }
            JsonObject p = provider.getValue().getAsJsonObject();
            JsonObject models = obj(p, "models");
            if (models == null) {
                continue;
            }
            JsonElement m = models.get(model);
            if (m == null) {
                m = models.get(wanted);
            }
            if (m == null || !m.isJsonObject()) {
                continue;
            }
            JsonObject limit = obj(m.getAsJsonObject(), "limit");
            int n = limit == null ? 0 : positiveInt(limit, "context");
            if (n <= 0) {
                continue;
            }
            String api = str(p, "api");
            if (host != null && api != null && host.equals(hostOf(api))) {
                return n;
            }
            if (any == 0) {
                any = n;
            }
        }
        return any;
    }

    private JsonObject get(String url, String apiKey) {
        Request.Builder b;
        try {
            b = new Request.Builder().url(url).get();
        } catch (IllegalArgumentException e) {
            return null;
        }
        return execute(b, apiKey);
    }

    private JsonObject post(String url, String apiKey, String json) {
        Request.Builder b;
        try {
            b = new Request.Builder().url(url)
                    .post(RequestBody.create(json, MediaType.get("application/json; charset=utf-8")));
        } catch (IllegalArgumentException e) {
            return null;
        }
        return execute(b, apiKey);
    }

    private JsonObject execute(Request.Builder b, String apiKey) {
        if (apiKey != null && !apiKey.isEmpty()) {
            b.header("Authorization", "Bearer " + apiKey);
        }
        try (Response r = httpClient.newCall(b.build()).execute()) {
            ResponseBody body = r.body();
            if (!r.isSuccessful() || body == null) {
                return null;
            }
            JsonElement el = JsonParser.parseString(body.string());
            return el.isJsonObject() ? el.getAsJsonObject() : null;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static String normalizeV1(String baseUrl) {
        String base = baseUrl == null ? "" : baseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (!base.endsWith("/v1")) {
            base += "/v1";
        }
        return base;
    }

    private static int firstField(JsonObject o) {
        for (String f : MODEL_FIELDS) {
            int n = positiveInt(o, f);
            if (n > 0) {
                return n;
            }
        }
        return 0;
    }

    private static String stripProvider(String id) {
        int slash = id.lastIndexOf('/');
        return slash >= 0 ? id.substring(slash + 1) : id;
    }

    private static String hostOf(String url) {
        try {
            return URI.create(url).getHost();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            return s;
        }
    }

    private static String jsonString(String s) {
        JsonObject o = new JsonObject();
        o.addProperty("v", s == null ? "" : s);
        String json = o.toString();
        return json.substring(5, json.length() - 1);
    }

    private static JsonObject obj(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonObject() ? o.getAsJsonObject(key) : null;
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
    }

    private static boolean bool(JsonObject o, String key) {
        try {
            return o.has(key) && o.get(key).isJsonPrimitive() && o.get(key).getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static int positiveInt(JsonObject o, String key) {
        return o.has(key) ? asInt(o.get(key)) : 0;
    }

    private static int asInt(JsonElement e) {
        try {
            if (e != null && e.isJsonPrimitive()) {
                long v = e.getAsLong();
                return v > 0 && v < Integer.MAX_VALUE ? (int) v : 0;
            }
        } catch (RuntimeException ignored) {
        }
        return 0;
    }
}
