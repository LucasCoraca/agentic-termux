package com.termux.agent.core.mcp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * MCP "Streamable HTTP" transport: every message is POSTed; the reply is JSON or an SSE stream.
 * Also implements the legacy HTTP+SSE transport (GET an event stream, POST to its endpoint).
 */
public final class HttpTransport implements McpTransport {

    private static final MediaType JSON = MediaType.get("application/json");

    private final OkHttpClient http;
    private final String url;
    private final Map<String, String> headers;
    private final boolean legacySse;
    private final Set<Call> calls = java.util.Collections.newSetFromMap(new ConcurrentHashMap<Call, Boolean>());
    private volatile Receiver receiver;
    private volatile String sessionId;
    private volatile String protocolVersion;
    private volatile String postUrl;
    private volatile boolean closed;
    private volatile String lastError = "";

    public HttpTransport(OkHttpClient http, String url, Map<String, String> headers, boolean legacySse) {
        this.http = http;
        this.url = url;
        this.headers = headers;
        this.legacySse = legacySse;
    }

    void setProtocolVersion(String version) {
        protocolVersion = version;
    }

    @Override
    public void start(Receiver receiver) throws IOException {
        this.receiver = receiver;
        if (!legacySse) {
            postUrl = url;
            return;
        }
        // Legacy transport: the stream's first "endpoint" event says where to POST.
        final Object lock = new Object();
        final String[] endpoint = new String[1];
        final String[] failure = new String[1];
        OkHttpClient streaming = http.newBuilder().readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS).build();
        Request.Builder rb = new Request.Builder().url(url).header("Accept", "text/event-stream");
        for (Map.Entry<String, String> h : headers.entrySet()) {
            rb.header(h.getKey(), h.getValue());
        }
        Call call = streaming.newCall(rb.build());
        calls.add(call);
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call c, IOException e) {
                synchronized (lock) {
                    failure[0] = e.getMessage();
                    lock.notifyAll();
                }
                if (!closed) {
                    receiver.onClosed("event stream failed: " + e.getMessage());
                }
            }

            @Override
            public void onResponse(Call c, Response response) {
                try (ResponseBody body = response.body()) {
                    if (!response.isSuccessful() || body == null) {
                        synchronized (lock) {
                            failure[0] = "HTTP " + response.code() + " " + snippet(body);
                            lock.notifyAll();
                        }
                        return;
                    }
                    BufferedReader in = new BufferedReader(new InputStreamReader(body.byteStream(), StandardCharsets.UTF_8));
                    SseParser.read(in, (event, data) -> {
                        if ("endpoint".equals(event)) {
                            synchronized (lock) {
                                endpoint[0] = data.trim();
                                lock.notifyAll();
                            }
                        } else {
                            deliver(data);
                        }
                        return !closed;
                    });
                } catch (IOException e) {
                    lastError = e.getMessage();
                } finally {
                    calls.remove(c);
                    if (!closed) {
                        receiver.onClosed("event stream ended");
                    }
                }
            }
        });
        long deadline = System.currentTimeMillis() + 20_000;
        synchronized (lock) {
            while (endpoint[0] == null && failure[0] == null && System.currentTimeMillis() < deadline) {
                try {
                    lock.wait(Math.max(1, deadline - System.currentTimeMillis()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
        }
        if (failure[0] != null) {
            throw new IOException(failure[0]);
        }
        if (endpoint[0] == null) {
            throw new IOException("server did not send an endpoint event");
        }
        okhttp3.HttpUrl resolved = okhttp3.HttpUrl.get(url).resolve(endpoint[0]);
        if (resolved == null) {
            throw new IOException("bad endpoint: " + endpoint[0]);
        }
        postUrl = resolved.toString();
    }

    @Override
    public void send(JsonObject message) throws IOException {
        if (closed) {
            throw new IOException("connection closed");
        }
        Request.Builder rb = new Request.Builder()
                .url(postUrl)
                .post(RequestBody.create(message.toString(), JSON))
                .header("Accept", "application/json, text/event-stream");
        for (Map.Entry<String, String> h : headers.entrySet()) {
            rb.header(h.getKey(), h.getValue());
        }
        if (sessionId != null) {
            rb.header("Mcp-Session-Id", sessionId);
        }
        if (protocolVersion != null) {
            rb.header("MCP-Protocol-Version", protocolVersion);
        }
        final JsonElement id = message.get("id");
        final boolean isRequest = id != null && message.has("method");
        Call call = http.newCall(rb.build());
        calls.add(call);
        call.enqueue(new Callback() {
            @Override
            public void onFailure(Call c, IOException e) {
                calls.remove(c);
                if (isRequest && !closed) {
                    deliver(error(id, e.getMessage() == null ? "request failed" : e.getMessage()));
                }
            }

            @Override
            public void onResponse(Call c, Response response) {
                try (ResponseBody body = response.body()) {
                    String sid = response.header("Mcp-Session-Id");
                    if (sid != null && !sid.isEmpty()) {
                        sessionId = sid;
                    }
                    if (!response.isSuccessful()) {
                        String detail = "HTTP " + response.code() + " " + snippet(body);
                        lastError = detail;
                        if (isRequest) {
                            deliver(error(id, detail));
                        }
                        return;
                    }
                    if (legacySse || body == null || response.code() == 202) {
                        return; // Replies arrive on the event stream (legacy) or there is none.
                    }
                    String type = response.header("Content-Type", "");
                    if (type != null && type.startsWith("text/event-stream")) {
                        BufferedReader in = new BufferedReader(new InputStreamReader(body.byteStream(), StandardCharsets.UTF_8));
                        final boolean[] answered = {false};
                        SseParser.read(in, (event, data) -> {
                            JsonObject msg = deliver(data);
                            if (msg != null && isRequest && id.equals(msg.get("id")) && !msg.has("method")) {
                                answered[0] = true;
                                return false;
                            }
                            return !closed;
                        });
                        if (isRequest && !answered[0] && !closed) {
                            deliver(error(id, "stream ended without a response"));
                        }
                    } else {
                        String text = body.string();
                        if (!text.trim().isEmpty()) {
                            deliver(text);
                        } else if (isRequest) {
                            deliver(error(id, "empty response"));
                        }
                    }
                } catch (IOException e) {
                    if (isRequest && !closed) {
                        deliver(error(id, e.getMessage()));
                    }
                } finally {
                    calls.remove(c);
                }
            }
        });
    }

    /** Parses and hands over a JSON message (or batch); returns the last object delivered. */
    private JsonObject deliver(String data) {
        try {
            return deliver(JsonParser.parseString(data));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private JsonObject deliver(JsonElement e) {
        Receiver r = receiver;
        JsonObject last = null;
        if (e.isJsonArray()) {
            for (JsonElement item : (JsonArray) e) {
                if (item.isJsonObject()) {
                    last = item.getAsJsonObject();
                    r.onMessage(last);
                }
            }
        } else if (e.isJsonObject()) {
            last = e.getAsJsonObject();
            r.onMessage(last);
        }
        return last;
    }

    private static JsonObject error(JsonElement id, String message) {
        JsonObject err = new JsonObject();
        err.addProperty("code", -32000);
        err.addProperty("message", message);
        JsonObject msg = new JsonObject();
        msg.addProperty("jsonrpc", "2.0");
        msg.add("id", id);
        msg.add("error", err);
        return msg;
    }

    private static String snippet(ResponseBody body) {
        if (body == null) {
            return "";
        }
        try {
            String s = body.string().trim();
            return s.length() > 300 ? s.substring(0, 300) + "…" : s;
        } catch (IOException e) {
            return "";
        }
    }

    @Override
    public void close() {
        closed = true;
        for (Call c : calls) {
            c.cancel();
        }
        calls.clear();
        if (!legacySse && sessionId != null) {
            // Best effort: tell the server the session is over.
            Request.Builder rb = new Request.Builder().url(url).delete().header("Mcp-Session-Id", sessionId);
            for (Map.Entry<String, String> h : headers.entrySet()) {
                rb.header(h.getKey(), h.getValue());
            }
            http.newCall(rb.build()).enqueue(new Callback() {
                @Override
                public void onFailure(Call call, IOException e) {
                }

                @Override
                public void onResponse(Call call, Response response) {
                    response.close();
                }
            });
        }
    }

    @Override
    public String diagnostics() {
        return lastError == null ? "" : lastError;
    }
}
