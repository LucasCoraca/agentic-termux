package com.termux.app;

import android.content.Context;
import android.content.SharedPreferences;

import com.termux.agent.core.llm.ContextWindowDetector;

import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;

/** Detected context windows, cached per server + model in the agent preferences. */
public final class AgentContextWindows {

    public static final String PREFS_NAME = "agent";
    private static final String KEY_PREFIX = "ctx_detected:";
    private static final String SOURCE_PREFIX = "ctx_source:";

    private static OkHttpClient sHttp;

    private AgentContextWindows() {
    }

    private static synchronized OkHttpClient http() {
        if (sHttp == null) {
            sHttp = new OkHttpClient.Builder()
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(15, TimeUnit.SECONDS)
                    .build();
        }
        return sHttp;
    }

    private static String key(String baseUrl, String model) {
        return (baseUrl == null ? "" : baseUrl.trim()) + "|" + (model == null ? "" : model.trim());
    }

    /** Cached detected window, or 0 when unknown. */
    public static int cached(Context context, String baseUrl, String model) {
        return prefs(context).getInt(KEY_PREFIX + key(baseUrl, model), 0);
    }

    public static String cachedSource(Context context, String baseUrl, String model) {
        return prefs(context).getString(SOURCE_PREFIX + key(baseUrl, model), "");
    }

    /** Asks the server (blocking; call off the main thread) and caches the answer. */
    public static int detect(Context context, String baseUrl, String apiKey, String model) {
        if (AgentProviders.isClaudeCode(baseUrl)) {
            return 0; // Not a server to ask.
        }
        ContextWindowDetector.Result result = new ContextWindowDetector(http()).detect(baseUrl, apiKey, model);
        if (result == null) {
            return 0;
        }
        prefs(context).edit()
                .putInt(KEY_PREFIX + key(baseUrl, model), result.tokens)
                .putString(SOURCE_PREFIX + key(baseUrl, model), result.source)
                .apply();
        return result.tokens;
    }

    private static final String VISION_PREFIX = "vision_detected:";
    private static final String VISION_OVERRIDE_PREFIX = "vision_override:";
    public static final String VISION_AUTO = "auto";
    public static final String VISION_ON = "on";
    public static final String VISION_OFF = "off";

    /** User override for image input: {@link #VISION_AUTO}, {@link #VISION_ON} or {@link #VISION_OFF}. */
    public static String visionOverride(Context context, String baseUrl, String model) {
        return prefs(context).getString(VISION_OVERRIDE_PREFIX + key(baseUrl, model), VISION_AUTO);
    }

    public static void setVisionOverride(Context context, String baseUrl, String model, String mode) {
        prefs(context).edit().putString(VISION_OVERRIDE_PREFIX + key(baseUrl, model), mode).apply();
    }

    /** Detected image support: TRUE, FALSE, or null when not detected (yet). */
    public static Boolean cachedVision(Context context, String baseUrl, String model) {
        String v = prefs(context).getString(VISION_PREFIX + key(baseUrl, model), null);
        return v == null ? null : Boolean.valueOf(v);
    }

    /** Asks the server / models.dev (blocking) and caches a definite answer. */
    public static Boolean detectVision(Context context, String baseUrl, String apiKey, String model) {
        if (AgentProviders.isClaudeCode(baseUrl)) {
            return null; // Not a server to ask.
        }
        Boolean b = new ContextWindowDetector(http()).detectVision(baseUrl, apiKey, model);
        if (b != null) {
            prefs(context).edit().putString(VISION_PREFIX + key(baseUrl, model), b.toString()).apply();
        }
        return b;
    }

    /**
     * Whether images should be sent to the model: the override if set, else what was
     * detected, else {@code unknownDefault}. Never touches the network.
     */
    public static boolean visionEnabled(Context context, String baseUrl, String model, boolean unknownDefault) {
        String o = visionOverride(context, baseUrl, model);
        if (VISION_ON.equals(o)) {
            return true;
        }
        if (VISION_OFF.equals(o)) {
            return false;
        }
        Boolean b = cachedVision(context, baseUrl, model);
        return b == null ? unknownDefault : b;
    }

    /** Model ids the server lists (blocking; call off the main thread). */
    public static List<String> listModels(String baseUrl, String apiKey) {
        return new ContextWindowDetector(http()).listModels(baseUrl, apiKey);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
