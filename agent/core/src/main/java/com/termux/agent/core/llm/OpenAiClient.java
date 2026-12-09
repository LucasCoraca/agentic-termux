package com.termux.agent.core.llm;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.message.Message;
import com.termux.agent.core.message.Role;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.tool.ToolSpec;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;

public final class OpenAiClient implements LlmClient {

    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final OkHttpClient httpClient;
    private final String completionsUrl;
    private final String apiKey;
    private final boolean vision;
    private final Gson gson = new Gson();

    public OpenAiClient(OkHttpClient httpClient, AgentConfig config) {
        this.httpClient = httpClient;
        String base = config.baseUrl().trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (!base.endsWith("/v1")) {
            base += "/v1";
        }
        this.completionsUrl = base + "/chat/completions";
        this.apiKey = config.apiKey();
        this.vision = config.vision();
    }

    @Override
    public LlmResponse chat(LlmRequest request, LlmStreamListener listener) {
        Request httpRequest = buildRequest(request);
        try (Response response = httpClient.newCall(httpRequest).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) {
                String err = body == null ? "" : body.string();
                Throwable error = new IOException("LLM request failed: HTTP " + response.code() + " " + err);
                listener.onError(error);
                throw new LlmException(error.getMessage(), response.code(),
                        LlmException.parseRetryAfter(response.header("Retry-After")), error);
            }
            return parseStream(body, listener);
        } catch (IOException e) {
            listener.onError(e);
            throw new LlmException("LLM request I/O error: " + e.getMessage(), -1, 0, e);
        }
    }

    private Request buildRequest(LlmRequest request) {
        JsonObject body = new JsonObject();
        for (Map.Entry<String, JsonElement> entry : request.extraBody().entrySet()) {
            body.add(entry.getKey(), entry.getValue());
        }
        body.addProperty("model", request.model());
        body.addProperty("stream", true);
        if (!body.has("stream_options")) {
            // Ask for a final usage chunk so the UI can show real context usage.
            JsonObject streamOptions = new JsonObject();
            streamOptions.addProperty("include_usage", true);
            body.add("stream_options", streamOptions);
        }
        body.addProperty("temperature", request.temperature());
        if (request.toolChoice() != null) {
            body.addProperty("tool_choice", request.toolChoice());
        }

        JsonArray messages = new JsonArray();
        for (Message m : request.messages()) {
            if (m.role() == Role.ASSISTANT && m.content().isEmpty() && !m.hasToolCalls()) {
                // The server rejects assistant messages that have neither content nor tool
                // calls; drop them instead of sending an invalid request.
                continue;
            }
            messages.add(toWireMessage(m));
        }
        body.add("messages", messages);

        if (!request.tools().isEmpty()) {
            JsonArray tools = new JsonArray();
            for (ToolSpec spec : request.tools()) {
                JsonObject fn = new JsonObject();
                fn.addProperty("name", spec.name());
                fn.addProperty("description", spec.description());
                fn.add("parameters", spec.parameters());
                JsonObject t = new JsonObject();
                t.addProperty("type", "function");
                t.add("function", fn);
                tools.add(t);
            }
            body.add("tools", tools);
        }

        Request.Builder builder = new Request.Builder()
                .url(completionsUrl)
                .post(RequestBody.create(gson.toJson(body), JSON));
        if (apiKey != null && !apiKey.isEmpty()) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        String sessionId = request.sessionId();
        if (sessionId != null && !sessionId.isEmpty()) {
            // OpenCode Go/Zen rejects requests without this header (MissingSessionID); other
            // OpenAI-compatible servers ignore unknown headers.
            builder.header("x-opencode-session", sessionId);
        }
        return builder.build();
    }

    private JsonObject toWireMessage(Message m) {
        JsonObject jm = new JsonObject();
        jm.addProperty("role", m.role().wire());
        if (m.hasImages() && vision) {
            // OpenAI multi-part content: text first, then the images.
            JsonArray parts = new JsonArray();
            if (!m.content().isEmpty()) {
                JsonObject text = new JsonObject();
                text.addProperty("type", "text");
                text.addProperty("text", m.content());
                parts.add(text);
            }
            for (String url : m.images()) {
                JsonObject image = new JsonObject();
                image.addProperty("url", url);
                JsonObject part = new JsonObject();
                part.addProperty("type", "image_url");
                part.add("image_url", image);
                parts.add(part);
            }
            jm.add("content", parts);
        } else if (m.hasImages()) {
            int n = m.images().size();
            jm.addProperty("content", m.content() + (m.content().isEmpty() ? "" : "\n\n") + "[" + n
                    + (n == 1 ? " image was" : " images were")
                    + " attached, but the current model has no image input, so it was not sent]");
        } else if (!m.content().isEmpty()) {
            jm.addProperty("content", m.content());
        } else if (m.role() == Role.TOOL) {
            // Servers reject non-assistant messages without content; say the result was empty.
            jm.addProperty("content", "(no output)");
        } else if (m.role() != Role.ASSISTANT) {
            jm.addProperty("content", "");
        }
        if (m.hasToolCalls()) {
            JsonArray tcs = new JsonArray();
            for (ToolCall tc : m.toolCalls()) {
                JsonObject fn = new JsonObject();
                fn.addProperty("name", tc.name());
                fn.addProperty("arguments", tc.arguments());
                JsonObject jtc = new JsonObject();
                jtc.addProperty("id", tc.id());
                jtc.addProperty("type", "function");
                jtc.add("function", fn);
                tcs.add(jtc);
            }
            jm.add("tool_calls", tcs);
        }
        if (m.role() == Role.TOOL && m.toolCallId() != null) {
            jm.addProperty("tool_call_id", m.toolCallId());
        }
        return jm;
    }

    private LlmResponse parseStream(ResponseBody body, LlmStreamListener listener) throws IOException {
        BufferedSource source = body.source();
        StringBuilder content = new StringBuilder();
        Map<Integer, ToolCallAccumulator> toolCalls = new TreeMap<>();
        String finishReason = null;
        long promptTokens = 0;
        long completionTokens = 0;
        // Generation speed: from the first to the last generated chunk.
        long firstChunkNanos = 0;
        long lastChunkNanos = 0;
        long chunks = 0;
        double serverTokensPerSecond = 0;

        while (!source.exhausted()) {
            String line = source.readUtf8LineStrict();
            if (line == null || line.isEmpty() || !line.startsWith("data:")) {
                continue;
            }
            String data = line.substring(5).trim();
            if (data.equals("[DONE]")) {
                break;
            }
            JsonObject obj;
            try {
                obj = JsonParser.parseString(data).getAsJsonObject();
            } catch (RuntimeException e) {
                continue;
            }
            if (obj.has("usage") && obj.get("usage").isJsonObject()) {
                JsonObject usage = obj.getAsJsonObject("usage");
                promptTokens = longField(usage, "prompt_tokens", promptTokens);
                completionTokens = longField(usage, "completion_tokens", completionTokens);
            }
            if (obj.has("timings") && obj.get("timings").isJsonObject()) {
                // llama.cpp measures decoding itself; the most accurate figure when present.
                JsonObject timings = obj.getAsJsonObject("timings");
                if (timings.has("predicted_per_second") && timings.get("predicted_per_second").isJsonPrimitive()) {
                    try {
                        serverTokensPerSecond = timings.get("predicted_per_second").getAsDouble();
                    } catch (RuntimeException ignored) {
                    }
                }
            }
            JsonArray choices = obj.has("choices") && obj.get("choices").isJsonArray()
                    ? obj.getAsJsonArray("choices")
                    : null;
            if (choices == null || choices.size() == 0) {
                continue;
            }
            JsonObject choice = choices.get(0).getAsJsonObject();
            JsonObject delta = choice.has("delta") && choice.get("delta").isJsonObject()
                    ? choice.getAsJsonObject("delta")
                    : new JsonObject();
            if (isGenerated(delta)) {
                long now = System.nanoTime();
                if (chunks == 0) {
                    firstChunkNanos = now;
                }
                lastChunkNanos = now;
                chunks++;
            }

            if (delta.has("reasoning_content") && !delta.get("reasoning_content").isJsonNull()) {
                String r = delta.get("reasoning_content").getAsString();
                if (!r.isEmpty()) {
                    listener.onReasoningDelta(r);
                }
            }

            if (delta.has("content") && !delta.get("content").isJsonNull()) {
                String c = delta.get("content").getAsString();
                content.append(c);
                listener.onTextDelta(c);
            }

            if (delta.has("tool_calls") && delta.get("tool_calls").isJsonArray()) {
                JsonArray tcs = delta.getAsJsonArray("tool_calls");
                for (JsonElement el : tcs) {
                    if (!el.isJsonObject()) {
                        continue;
                    }
                    JsonObject tc = el.getAsJsonObject();
                    int idx = tc.has("index") && tc.get("index").isJsonPrimitive()
                            ? tc.get("index").getAsInt()
                            : 0;
                    ToolCallAccumulator acc = toolCalls.computeIfAbsent(idx, k -> new ToolCallAccumulator());
                    if (tc.has("id") && !tc.get("id").isJsonNull()) {
                        acc.id = tc.get("id").getAsString();
                    }
                    if (tc.has("function") && tc.get("function").isJsonObject()) {
                        JsonObject fn = tc.getAsJsonObject("function");
                        if (fn.has("name") && !fn.get("name").isJsonNull()) {
                            acc.name = fn.get("name").getAsString();
                            listener.onToolCallStart(acc.id, acc.name);
                        }
                        if (fn.has("arguments") && !fn.get("arguments").isJsonNull()) {
                            String argDelta = fn.get("arguments").getAsString();
                            acc.args.append(argDelta);
                            listener.onToolCallArgsDelta(acc.id, argDelta);
                        }
                    }
                }
            }

            if (choice.has("finish_reason") && !choice.get("finish_reason").isJsonNull()) {
                finishReason = choice.get("finish_reason").getAsString();
            }
        }

        List<ToolCall> calls = new ArrayList<>();
        for (ToolCallAccumulator acc : toolCalls.values()) {
            calls.add(new ToolCall(acc.id, acc.name, acc.args.toString()));
        }
        double tokensPerSecond = serverTokensPerSecond;
        if (tokensPerSecond <= 0 && chunks > 1) {
            // The first chunk only marks the start; the rest took (last - first).
            double seconds = (lastChunkNanos - firstChunkNanos) / 1e9;
            long tokens = completionTokens > 0 ? completionTokens : chunks;
            if (seconds > 0.05) {
                tokensPerSecond = (tokens - 1) / seconds;
            }
        }
        LlmResponse response = new LlmResponse(content.toString(), calls, finishReason, promptTokens,
                completionTokens, tokensPerSecond);
        listener.onComplete(response);
        return response;
    }

    /** A chunk that carries generated tokens (text, reasoning or tool-call arguments). */
    private static boolean isGenerated(JsonObject delta) {
        for (String key : new String[]{"content", "reasoning_content", "reasoning"}) {
            if (delta.has(key) && delta.get(key).isJsonPrimitive() && !delta.get(key).getAsString().isEmpty()) {
                return true;
            }
        }
        return delta.has("tool_calls") && delta.get("tool_calls").isJsonArray();
    }

    private static long longField(JsonObject obj, String key, long fallback) {
        try {
            if (obj.has(key) && obj.get(key).isJsonPrimitive()) {
                return obj.get(key).getAsLong();
            }
        } catch (RuntimeException ignored) {
        }
        return fallback;
    }

    private static final class ToolCallAccumulator {
        String id;
        String name;
        final StringBuilder args = new StringBuilder();
    }
}
