package com.termux.app;

import android.content.Context;
import android.content.SharedPreferences;

import com.termux.shared.termux.TermuxConstants;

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
    /** Experimental: turns are run by the Claude Code the user installed in Termux. */
    public static final String ENGINE_CLAUDE_CODE = "engine_claude_code";
    public static final String CLAUDE_CODE_MODEL = "claude_code_model";
    public static final String SYSTEM_PROMPT = "system_prompt";
    public static final String TTS_MODEL = "tts_model";
    public static final String TTS_VOICE = "tts_voice";
    public static final String TTS_SPEED = "tts_speed";
    public static final String TTS_AUTO_READ = "tts_auto_read";
    public static final String TTS_LANGUAGE = "tts_language";
    public static final String STT_MODEL = "stt_model";
    public static final String STT_LANGUAGE = "stt_language";
    /** Working directory last chosen; new conversations start in it. */
    public static final String LAST_WORK_DIR = "last_work_dir";
    /** Teach the model OpenUI Lang so it can answer with native UI. */
    public static final String OPENUI = "openui";
    /** Whether the agent gets the browser tool (default true). */
    public static final String BROWSER = "browser_tool";
    /** Plugin repository index URLs, one per line. */
    public static final String PLUGIN_REPOS = "plugin_repos";
    public static final String DEFAULT_PLUGIN_REPO = "https://raw.githubusercontent.com/LucasCoraca/agentic-termux/main/plugins/index.json";

    public static final String DEFAULT_BASE_URL = "http://127.0.0.1:8080/v1";
    public static final String DEFAULT_MODEL = "Qwen3.8-27B-coding";
    public static final String DEFAULT_SYSTEM_PROMPT = "You are an agent on the user's Android phone, inside Termux, with a full "
            + "Linux shell. Finish tasks end to end: act instead of describing, make sensible choices instead of "
            + "asking, and check the result before you say it is done.\n"
            + "- Shell: install what you need (pkg, pip, npm), run code, start servers. Read a file before changing it.\n"
            + "- Phone: termux_api reaches the device (notifications, clipboard, location, camera, battery, sensors, "
            + "text-to-speech, SMS) when Termux:API is installed. The calendar tool reads and adds to the user's "
            + "agenda, the notifications tool reads what other apps notified them of, and the alarm tool sets "
            + "alarms and timers.\n"
            + "- Web: use the browser to look things up, read docs, and test pages or servers you started; check its "
            + "screenshots.\n"
            + "- Sub-agents: give a self-contained subtask to the agent tool; ask for independent ones in the same "
            + "response so they run in parallel, or start one in the background and keep working while you watch "
            + "and correct it with the subagents tool. Do quick things yourself.\n"
            + "- Passwords and keys: when a task needs one, get it with the secrets tool and use it as "
            + "{{secret:NAME}}; you never see the value. Never ask for one in the conversation.\n"
            + "- Skills: when one fits the task, load it first and follow it. After working out something hard that "
            + "will come up again, save it as a skill with skill_manage.\n"
            + "- Memory: keep lasting facts about the user and this phone with the memory tool as you learn them; "
            + "look up earlier conversations with the conversations tool when the user refers to them.\n"
            + "- Later and regularly: for a reminder, a daily briefing or a regular check, set up a routine with the "
            + "routines tool instead of telling the user to remember.\n"
            + "Reply in the user's language, short and to the point.";
    /** Earlier defaults: a saved copy of one of these still means "use the current default". */
    private static final String[] OLD_DEFAULT_PROMPTS = {
            "You are an agent on the user's Android phone, inside Termux, with a full "
                    + "Linux shell. Finish tasks end to end: act instead of describing, make sensible choices instead of "
                    + "asking, and check the result before you say it is done.\n"
                    + "- Shell: install what you need (pkg, pip, npm), run code, start servers. Read a file before changing it.\n"
                    + "- Phone: termux_api reaches the device (notifications, clipboard, location, camera, battery, sensors, "
                    + "text-to-speech, SMS) when Termux:API is installed.\n"
                    + "- Web: use the browser to look things up, read docs, and test pages or servers you started; check its "
                    + "screenshots.\n"
                    + "- Sub-agents: give a self-contained subtask to the agent tool; ask for independent ones in the same "
                    + "response so they run in parallel, or start one in the background and keep working while you watch "
                    + "and correct it with the subagents tool. Do quick things yourself.\n"
                    + "- Passwords and keys: when a task needs one, get it with the secrets tool and use it as "
                    + "{{secret:NAME}}; you never see the value. Never ask for one in the conversation.\n"
                    + "- Skills: when one fits the task, load it first and follow it. After working out something hard that "
                    + "will come up again, save it as a skill with skill_manage.\n"
                    + "- Memory: keep lasting facts about the user and this phone with the memory tool as you learn them; "
                    + "look up earlier conversations with the conversations tool when the user refers to them.\n"
                    + "- Later and regularly: for a reminder, a daily briefing or a regular check, set up a routine with the "
                    + "routines tool instead of telling the user to remember.\n"
                    + "Reply in the user's language, short and to the point.",
            "You are an agent on the user's Android phone, inside Termux, with a full "
                    + "Linux shell. Finish tasks end to end: act instead of describing, make sensible choices instead of "
                    + "asking, and check the result before you say it is done.\n"
                    + "- Shell: install what you need (pkg, pip, npm), run code, start servers. Read a file before changing it.\n"
                    + "- Phone: termux_api reaches the device (notifications, clipboard, location, camera, battery, sensors, "
                    + "text-to-speech, SMS) when Termux:API is installed.\n"
                    + "- Web: use the browser to look things up, read docs, and test pages or servers you started; check its "
                    + "screenshots.\n"
                    + "- Sub-agents: give a self-contained subtask to the agent tool; ask for independent ones in the same "
                    + "response so they run in parallel, or start one in the background and keep working while you watch "
                    + "and correct it with the subagents tool. Do quick things yourself.\n"
                    + "- Passwords and keys: when a task needs one, get it with the secrets tool and use it as "
                    + "{{secret:NAME}}; you never see the value. Never ask for one in the conversation.\n"
                    + "- Skills: when one fits the task, load it first and follow it.\n"
                    + "Reply in the user's language, short and to the point.",
            "You are an agent on the user's Android phone, inside Termux, with a full "
                    + "Linux shell. Finish tasks end to end: act instead of describing, make sensible choices instead of "
                    + "asking, and check the result before you say it is done.\n"
                    + "- Shell: install what you need (pkg, pip, npm), run code, start servers. Read a file before changing it.\n"
                    + "- Phone: termux_api reaches the device (notifications, clipboard, location, camera, battery, sensors, "
                    + "text-to-speech, SMS) when Termux:API is installed.\n"
                    + "- Web: use the browser to look things up, read docs, and test pages or servers you started; check its "
                    + "screenshots.\n"
                    + "- Sub-agents: give a self-contained subtask to the agent tool; ask for independent ones in the same "
                    + "response so they run in parallel, or start one in the background and keep working while you watch "
                    + "and correct it with the subagents tool. Do quick things yourself.\n"
                    + "- Skills: when one fits the task, load it first and follow it.\n"
                    + "Reply in the user's language, short and to the point.",
            "You are an agent on the user's Android phone, inside Termux, with a full "
                    + "Linux shell. Finish tasks end to end: act instead of describing, make sensible choices instead of "
                    + "asking, and check the result before you say it is done.\n"
                    + "- Shell: install what you need (pkg, pip, npm), run code, start servers. Read a file before changing it.\n"
                    + "- Phone: termux_api reaches the device (notifications, clipboard, location, camera, battery, sensors, "
                    + "text-to-speech, SMS) when Termux:API is installed.\n"
                    + "- Web: use the browser to look things up, read docs, and test pages or servers you started; check its "
                    + "screenshots.\n"
                    + "- Sub-agents: give a self-contained subtask to the agent tool; ask for independent ones in the same "
                    + "response so they run in parallel. Do quick things yourself.\n"
                    + "- Skills: when one fits the task, load it first and follow it.\n"
                    + "Reply in the user's language, short and to the point.",
            "You are an AI assistant running inside Termux. Use tools when they help complete the user request. "
                    + "Use termux_api for Termux:API actions when available."
    };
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

    /** Where conversations work when none was chosen: the Termux home, like a new terminal. */
    public static String defaultWorkDir(Context c) {
        return TermuxConstants.TERMUX_HOME_DIR_PATH;
    }

    /** Working directory for new conversations: the last one chosen, else the default. */
    public static String newConversationWorkDir(Context c) {
        String dir = get(c).getString(LAST_WORK_DIR, "");
        return dir == null || dir.isEmpty() ? defaultWorkDir(c) : dir;
    }

    /** The conversation's working directory (empty means the default). */
    public static String workDir(Context c, String conversationDir) {
        return conversationDir == null || conversationDir.isEmpty() ? defaultWorkDir(c) : conversationDir;
    }

    /** Shows a path with the Termux home as "~". */
    public static String displayPath(Context c, String path) {
        // Android names the app's files dir both /data/data/<pkg> and /data/user/0/<pkg>.
        for (String home : new String[]{TermuxConstants.TERMUX_HOME_DIR_PATH, AgentExtensions.home(c).getAbsolutePath()}) {
            if (path.equals(home)) {
                return "~";
            }
            if (path.startsWith(home + "/")) {
                return "~" + path.substring(home.length());
            }
        }
        return path;
    }

    public static String systemPrompt(Context c) {
        String p = get(c).getString(SYSTEM_PROMPT, "");
        if (p == null || p.trim().isEmpty()) {
            return DEFAULT_SYSTEM_PROMPT;
        }
        for (String old : OLD_DEFAULT_PROMPTS) {
            if (old.equals(p.trim())) {
                return DEFAULT_SYSTEM_PROMPT; // Saved unchanged from the settings: follow the new default.
            }
        }
        return p;
    }
}
