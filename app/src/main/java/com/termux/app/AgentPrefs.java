package com.termux.app;

import android.content.Context;
import android.content.SharedPreferences;

/** Agent settings keys and defaults, shared by the chat and settings screens. */
public final class AgentPrefs {

    public static final String NAME = AgentContextWindows.PREFS_NAME;
    public static final String BASE_URL = "base_url";
    public static final String API_KEY = "api_key";
    public static final String MODEL = "model";
    public static final String THINKING = "thinking";
    /** Manual override; 0 or unset means "use the size detected from the server". */
    public static final String CONTEXT_WINDOW_OVERRIDE = "context_window_override";
    public static final String AUTO_COMPACT = "auto_compact";
    public static final String DEFAULT_FREE_MODE = "default_free_mode";
    public static final String SYSTEM_PROMPT = "system_prompt";
    public static final String TTS_MODEL = "tts_model";
    public static final String TTS_VOICE = "tts_voice";
    public static final String TTS_SPEED = "tts_speed";
    public static final String TTS_AUTO_READ = "tts_auto_read";
    public static final String TTS_LANGUAGE = "tts_language";
    public static final String STT_MODEL = "stt_model";
    public static final String STT_LANGUAGE = "stt_language";

    public static final String DEFAULT_BASE_URL = "http://127.0.0.1:8080/v1";
    public static final String DEFAULT_MODEL = "Qwen3.8-27B-coding";
    public static final String DEFAULT_SYSTEM_PROMPT = "You are an AI assistant running inside Termux. "
            + "Use tools when they help complete the user request. "
            + "Use termux_api for Termux:API actions when available.";
    /** Auto-compact once the conversation fills this share of the model's context window. */
    public static final double COMPACT_THRESHOLD = 0.95;

    private AgentPrefs() {
    }

    public static SharedPreferences get(Context context) {
        return context.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public static String baseUrl(Context c) {
        return get(c).getString(BASE_URL, DEFAULT_BASE_URL);
    }

    public static String apiKey(Context c) {
        return get(c).getString(API_KEY, "");
    }

    public static String model(Context c) {
        return get(c).getString(MODEL, DEFAULT_MODEL);
    }

    public static String systemPrompt(Context c) {
        String p = get(c).getString(SYSTEM_PROMPT, "");
        return p == null || p.trim().isEmpty() ? DEFAULT_SYSTEM_PROMPT : p;
    }
}
