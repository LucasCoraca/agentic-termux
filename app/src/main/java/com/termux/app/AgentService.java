package com.termux.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.text.TextUtils;

import androidx.core.content.ContextCompat;

import com.google.gson.JsonObject;
import com.termux.R;
import com.termux.agent.core.AgentEngine;
import com.termux.agent.core.AgentListener;
import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.context.TokenEstimator;
import com.termux.agent.core.llm.OpenAiClient;
import com.termux.agent.core.message.ToolCall;
import com.termux.agent.core.permission.PermissionDecision;
import com.termux.agent.core.session.Session;
import com.termux.agent.core.tool.ListTool;
import com.termux.agent.core.tool.ProcessCommandRunner;
import com.termux.agent.core.tool.ReadTool;
import com.termux.agent.core.tool.ShellTool;
import com.termux.agent.core.tool.TermuxApiTool;
import com.termux.agent.core.tool.ToolRegistry;
import com.termux.agent.core.skill.Skill;
import com.termux.agent.core.skill.SkillLoader;
import com.termux.agent.core.skill.SkillTool;
import com.termux.agent.core.tool.WriteTool;
import com.termux.app.activities.AgentActivity;

import java.io.File;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.OkHttpClient;

public final class AgentService extends Service {

    public interface PermissionCallback {
        void allow(boolean alwaysAllow);

        void deny();
    }

    public interface Callback {
        default void onRunningChanged(boolean running) {
        }

        default void onStatus(String status) {
        }

        default void onUserMessage(String prompt) {
        }

        default void onStep(int step) {
        }

        default void onAssistantTextDelta(String delta) {
        }

        default void onReasoningDelta(String delta) {
        }

        /** Generation speed of the response just received. */
        default void onGenerationStats(double tokensPerSecond, long outputTokens) {
        }

        default void onToolCallStart(String id, String name) {
        }

        default void onToolCallArgsComplete(String id, String toolName, String args) {
        }

        default void onCommandOutput(String toolCallId, String toolName, String delta) {
        }

        default void onCommandErrorOutput(String toolCallId, String toolName, String delta) {
        }

        default void onToolResult(String toolCallId, String toolName, String result) {
        }

        /**
         * A sub-agent started or ended. {@code toolCallId} is the agent call that started it and
         * {@code state} one of the {@link com.termux.agent.core.SubAgents} states.
         */
        default void onSubAgentState(String toolCallId, String agentId, String title, String state) {
        }

        /** A tool showed the model an image, saved as a JPEG at {@code path} (see {@link AgentConversations#seenImagesDir}). */
        default void onToolImage(String toolCallId, String toolName, String path) {
        }

        default void onComplete(String finalContent) {
        }

        default void onError(String message) {
        }

        /** The server could not be reached; the request is retried after {@code delayMs}. */
        default void onRetry(int attempt, int maxAttempts, long delayMs, String reason) {
        }

        default void onCleared() {
        }

        default void onContextUsage(long usedTokens, long contextWindow, boolean exact) {
        }

        default void onCompactionStart(boolean automatic) {
        }

        default void onCompactionComplete(long tokensBefore, long tokensAfter, String summary) {
        }

        default void onCompactionFailed(String message) {
        }

        default void onPermissionRequest(ToolCall call, JsonObject args, PermissionCallback permissionCallback) {
        }
    }

    private static final int NOTIFICATION_ID = 0x2A67;
    private static final String CHANNEL_ID = "agent";
    /** Alerting channel: reply finished / approval needed while the agent screen is not visible. */
    private static final int ALERT_NOTIFICATION_ID = 0x2A68;
    private static final String ALERT_CHANNEL_ID = "agent_alerts";
    public static final String EXTRA_CONVERSATION_ID = "com.termux.agent.CONVERSATION_ID";

    /** True while an agent screen is started (visible); alerts are only posted when it is not. */
    private static volatile boolean sUiVisible;

    public static void setUiVisible(Context context, boolean visible) {
        sUiVisible = visible;
        if (visible) {
            cancelAlert(context);
        } else {
            // A request that was raised while the UI was showing needs an alert now.
            AgentService service = sInstance;
            if (service != null) {
                service.showPermissionNotice();
            }
        }
    }

    /** Tool waiting for the user's approval, or null. */
    private volatile String mPendingPermissionTool;

    private void showPermissionNotice() {
        String tool = mPendingPermissionTool;
        if (tool == null) {
            return;
        }
        if (sUiVisible) {
            // Shown if the user leaves the app while the request is pending.
            startForegroundNotification(
                    getString(R.string.agent_notification_permission_title),
                    getString(R.string.agent_notification_permission_text),
                    true);
        } else {
            // The heads-up alert says it already; don't repeat it in the ongoing one.
            startForegroundNotification(
                    getString(R.string.agent_notification_running_title),
                    getString(R.string.agent_notification_running_text),
                    true);
            postAlert(
                    getString(R.string.agent_notification_permission_title),
                    preview(mRunPrompt),
                    getString(R.string.agent_notification_permission_tool, tool));
        }
    }

    public static void cancelAlert(Context context) {
        NotificationManager nm = (NotificationManager) context.getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(ALERT_NOTIFICATION_ID);
        }
    }

    private volatile String mRunPrompt = "";
    private volatile String mRunReply = "";
    private static final long WAKE_LOCK_TIMEOUT_MILLIS = 12L * 60L * 60L * 1000L;

    public static final String MODE_ASK = "ask";
    public static final String MODE_FREE = "free";
    public static final String COMPACT_COMMAND = "/compact";

    private static volatile AgentService sInstance;
    private static volatile String sPendingPrompt;
    private static volatile List<String> sPendingImages;
    private static volatile AgentConfig sPendingConfig;
    private static volatile String sPendingConversationId;
    private static volatile String sPendingPermissionMode;
    private static volatile Callback sPendingCallback;

    private final Map<String, Session> mSessions = new HashMap<>();
    private final Map<String, String> mPermissionModes = new ConcurrentHashMap<>();
    private volatile String mActiveConversationId = "";
    private final Set<String> mAlwaysAllowedTools = Collections.synchronizedSet(new HashSet<>());
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "agent-service-engine");
        thread.setDaemon(true);
        return thread;
    });
    private final Object mRunLock = new Object();

    private volatile Callback mCallback;
    private volatile AgentEngine mEngine;
    private volatile boolean mRunning;
    private volatile boolean mDestroyed;
    private final AtomicBoolean mRunFinished = new AtomicBoolean(true);
    private final AtomicReference<PermissionCallback> mPendingPermission = new AtomicReference<>();
    private PowerManager.WakeLock mWakeLock;

    public static void start(
            Context context,
            String prompt,
            AgentConfig config,
            String conversationId,
            String permissionMode,
            Callback callback) {
        start(context, prompt, null, config, conversationId, permissionMode, callback);
    }

    /** @param images paths of attached image files, sent to vision models */
    public static void start(
            Context context,
            String prompt,
            List<String> images,
            AgentConfig config,
            String conversationId,
            String permissionMode,
            Callback callback) {
        AgentService service = sInstance;
        if (service != null && !service.mDestroyed) {
            if (callback != null) {
                service.setCallback(callback);
            }
            service.sendPrompt(prompt, images, config, conversationId, permissionMode);
            return;
        }
        synchronized (AgentService.class) {
            sPendingPrompt = prompt;
            sPendingImages = images;
            sPendingConfig = config;
            sPendingConversationId = conversationId;
            sPendingPermissionMode = permissionMode;
            sPendingCallback = callback;
        }
        ContextCompat.startForegroundService(context, new Intent(context, AgentService.class));
    }

    public static AgentService getInstance() {
        AgentService service = sInstance;
        if (service != null && service.mDestroyed) {
            return null;
        }
        return service;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        mDestroyed = false;
        sInstance = this;
        createNotificationChannel();
        runStartForeground();
        attachPendingCallback();
        handlePending();
    }

    private void attachPendingCallback() {
        Callback callback;
        synchronized (AgentService.class) {
            callback = sPendingCallback;
            sPendingCallback = null;
        }
        if (callback != null && mCallback == null) {
            mCallback = callback;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        runStartForeground();
        handlePending();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        // Stop MCP server processes / sessions with the service.
        new Thread(() -> AgentExtensions.get(getApplicationContext()).hub().closeAll(), "mcp-close").start();
        AgentEngine engine = mEngine;
        if (engine != null) {
            engine.cancel();
        }
        mExecutor.shutdownNow();
        releaseWakeLock();
        stopForegroundCompat();
        if (sInstance == this) {
            sInstance = null;
        }
        mDestroyed = true;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    public void setCallback(Callback callback) {
        if (callback == null) {
            PermissionCallback pendingPermission = mPendingPermission.getAndSet(null);
            if (pendingPermission != null) {
                pendingPermission.deny();
            }
        }
        mCallback = callback;
    }

    public Callback getCallback() {
        return mCallback;
    }

    public void setActiveConversation(String conversationId) {
        mActiveConversationId = conversationId == null ? "" : conversationId;
    }

    public String getActiveConversationId() {
        return mActiveConversationId;
    }

    public void setPermissionMode(String conversationId, String mode) {
        if (conversationId == null) {
            return;
        }
        if (MODE_FREE.equals(mode)) {
            mPermissionModes.put(conversationId, MODE_FREE);
        } else {
            mPermissionModes.remove(conversationId);
        }
    }

    public String getPermissionMode(String conversationId) {
        return mPermissionModes.getOrDefault(conversationId == null ? "" : conversationId, MODE_ASK);
    }

    public Session getSession(String conversationId) {
        synchronized (mSessions) {
            return mSessions.get(conversationId == null ? "" : conversationId);
        }
    }

    public void removeConversation(String conversationId) {
        synchronized (mSessions) {
            mSessions.remove(conversationId == null ? "" : conversationId);
        }
    }

    /** Estimated tokens the conversation occupies, or -1 when the service has no history for it. */
    public long estimateContextTokens(String conversationId) {
        Session session = getSession(conversationId);
        if (session == null || session.size() == 0) {
            return -1;
        }
        return TokenEstimator.session(session, 0);
    }

    public boolean isRunning() {
        return mRunning;
    }

    /** Gives a running sub-agent a message from the user; false if it is no longer running. */
    public boolean steerSubAgent(String agentId, String text) {
        AgentEngine engine = mEngine;
        return engine != null && engine.subAgents().steerFromUser(agentId, text);
    }

    /** Stops one sub-agent and leaves the rest of the run going; false if it is no longer running. */
    public boolean stopSubAgent(String agentId) {
        AgentEngine engine = mEngine;
        return engine != null && engine.subAgents().stopFromUser(agentId);
    }

    public void stop() {
        mStopCount.incrementAndGet();
        AgentEngine engine = mEngine;
        if (engine != null) {
            engine.cancel();
        }
    }

    public void clearConversation(String conversationId) {
        if (mRunning || mDestroyed) {
            return;
        }
        synchronized (mSessions) {
            Session session = mSessions.get(conversationId == null ? "" : conversationId);
            if (session != null) {
                session.clear();
            }
        }
        mAlwaysAllowedTools.clear();
        Callback callback = mCallback;
        if (callback != null) {
            callback.onCleared();
        }
    }

    public void sendPrompt(String prompt, AgentConfig config, String conversationId, String permissionMode) {
        sendPrompt(prompt, null, config, conversationId, permissionMode);
    }

    public void sendPrompt(String prompt, List<String> images, AgentConfig config, String conversationId, String permissionMode) {
        if (mDestroyed || TextUtils.isEmpty(prompt) || config == null) {
            return;
        }
        synchronized (mRunLock) {
            if (mRunning) {
                return;
            }
            mRunning = true;
        }
        mActiveConversationId = conversationId == null ? "" : conversationId;
        setPermissionMode(mActiveConversationId, permissionMode);
        mRunPrompt = prompt;
        mRunReply = "";
        cancelAlert(this);
        mRunFinished.set(false);
        startForegroundNotification(
                getString(R.string.agent_notification_running_title),
                getString(R.string.agent_notification_running_text),
                true);
        acquireWakeLock();
        Callback callback = mCallback;
        if (callback != null) {
            callback.onRunningChanged(true);
            callback.onStatus(getString(R.string.agent_status_running));
        }
        try {
            boolean compactOnly = COMPACT_COMMAND.equalsIgnoreCase(prompt.trim());
            mExecutor.execute(() -> runEngine(prompt, images, config, compactOnly));
        } catch (Exception e) {
            Callback errorCallback = mCallback;
            if (errorCallback != null) {
                errorCallback.onError(errorMessage(e));
            }
            completeRun(getString(R.string.agent_status_stopped), true);
        }
    }

    private volatile List<Skill> mRunSkills = Collections.emptyList();

    private void runEngine(String prompt, List<String> imagePaths, AgentConfig config, boolean compactOnly) {
        // MCP servers and skills: connect (first run / after config changes) and describe them.
        AgentExtensions extensions = AgentExtensions.get(this);
        List<Skill> skills = Collections.emptyList();
        final String shownPrompt = prompt;
        if (!compactOnly) {
            if (extensions.needsConnecting()) {
                Callback cb = mCallback;
                if (cb != null) {
                    cb.onStatus(getString(R.string.agent_status_mcp_connecting));
                }
            }
            try {
                extensions.syncMcp(20_000);
            } catch (RuntimeException ignored) {
            }
            skills = extensions.skills();
            StringBuilder extra = new StringBuilder();
            extra.append("\n\n## Working directory\n").append(config.workingDir())
                    .append("\nShell commands start here, and relative paths in the file tools resolve against it. "
                            + "The read, write and list tools only work inside it (plus attachment and skill files); "
                            + "use the shell for anything elsewhere.\n"
                            + "The user can browse this folder in the app's file viewer. When you mention a file, write its "
                            + "path in inline code, relative to this folder (`src/main.py`, or `src/main.py:42` for a line): "
                            + "the user taps it to see the file.");
            if (AgentPrefs.get(this).getBoolean(AgentPrefs.OPENUI, true)) {
                extra.append("\n\n").append(com.termux.app.openui.OpenUiLibrary.systemPrompt());
            }
            String skillSection = SkillLoader.systemPromptSection(skills);
            if (!skillSection.isEmpty()) {
                extra.append("\n\n").append(skillSection);
            }
            String pluginNotes = extensions.plugins().systemPrompt();
            if (!pluginNotes.isEmpty()) {
                extra.append("\n\n").append(pluginNotes);
            }
            String mcpNotes = extensions.hub().instructions();
            if (!mcpNotes.isEmpty()) {
                extra.append("\n\n## MCP servers\nTools named mcp__<server>__<tool> come from these servers.\n\n").append(mcpNotes);
            }
            if (extra.length() > 0) {
                String base = config.systemPrompt() == null ? "" : config.systemPrompt();
                config = config.toBuilder().systemPrompt(base + extra).build();
            }
            try {
                String expanded = SkillLoader.expandCommand(prompt, skills);
                if (expanded != null) {
                    prompt = expanded;
                }
            } catch (java.io.IOException ignored) {
            }
            Callback cb = mCallback;
            if (cb != null) {
                cb.onStatus(getString(R.string.agent_status_running));
            }
        }
        mRunSkills = skills;
        if (config.contextWindow() <= 0) {
            // Unknown window (no override, nothing cached yet): ask the server once.
            int detected = AgentContextWindows.detect(this, config.baseUrl(), config.apiKey(), config.model());
            if (detected > 0) {
                config = config.toBuilder().contextWindow(detected).build();
            }
        }
        // Image input: user override, else detected support (asked once per model when images
        // are attached). Unknown models get the images; the server says so if it can't.
        List<String> images = new java.util.ArrayList<>();
        boolean hasImages = imagePaths != null && !imagePaths.isEmpty();
        if (hasImages && AgentContextWindows.VISION_AUTO.equals(
                AgentContextWindows.visionOverride(this, config.baseUrl(), config.model()))
                && AgentContextWindows.cachedVision(this, config.baseUrl(), config.model()) == null) {
            AgentContextWindows.detectVision(this, config.baseUrl(), config.apiKey(), config.model());
        }
        boolean vision = AgentContextWindows.visionEnabled(this, config.baseUrl(), config.model(), true);
        config = config.toBuilder().vision(vision).build();
        if (hasImages) {
            for (String path : imagePaths) {
                try {
                    images.add(AgentAttachments.dataUrl(path));
                } catch (java.io.IOException | RuntimeException | OutOfMemoryError e) {
                    android.util.Log.w("AgentService", "image not attached: " + path, e);
                }
            }
        }
        AgentEngine engine;
        try {
            engine = createEngine(config);
        } catch (Exception e) {
            Callback callback = mCallback;
            if (callback != null) {
                callback.onError(errorMessage(e));
            }
            completeRun(getString(R.string.agent_status_stopped), true);
            return;
        }
        mEngine = engine;
        try {
            AgentListener listener = new AgentListener() {
                @Override
                public void onUserMessage(String userPrompt) {
                    Callback callback = mCallback;
                    if (callback != null) {
                        // A /skill command is expanded for the model; show what the user typed.
                        callback.onUserMessage(shownPrompt != null ? shownPrompt : userPrompt);
                    }
                }

                @Override
                public void onStep(int step) {
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onStep(step);
                    }
                }

                @Override
                public void onAssistantTextDelta(String delta) {
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onAssistantTextDelta(delta);
                    }
                }

                @Override
                public void onReasoningDelta(String delta) {
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onReasoningDelta(delta);
                    }
                }

                @Override
                public void onToolCallStart(String id, String name) {
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onToolCallStart(id, name);
                    }
                }

                @Override
                public void onToolCallArgsComplete(String id, String toolName, String args) {
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onToolCallArgsComplete(id, toolName, args);
                    }
                }

                @Override
                public void onCommandOutput(String toolCallId, String toolName, String delta) {
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onCommandOutput(toolCallId, toolName, delta);
                    }
                }

                @Override
                public void onCommandErrorOutput(String toolCallId, String toolName, String delta) {
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onCommandErrorOutput(toolCallId, toolName, delta);
                    }
                }

                @Override
                public void onToolImage(String toolCallId, String toolName, String dataUrl) {
                    String path = AgentConversations.saveSeenImage(AgentService.this, dataUrl);
                    Callback callback = mCallback;
                    if (path != null && callback != null) {
                        callback.onToolImage(toolCallId, toolName, path);
                    }
                }

                @Override
                public void onToolResult(String toolCallId, String toolName, String result) {
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onToolResult(toolCallId, toolName, result);
                    }
                }

                @Override
                public void onComplete(String finalContent) {
                    mRunReply = finalContent == null ? "" : finalContent;
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onComplete(finalContent);
                    }
                    completeRun(
                            engine.isCancelled()
                                    ? getString(R.string.agent_status_stopped)
                                    : getString(R.string.agent_status_done),
                            false);
                }

                @Override
                public void onRetry(int attempt, int maxAttempts, long delayMs, Throwable error) {
                    startForegroundNotification(
                            getString(R.string.agent_notification_running_title),
                            getString(R.string.agent_status_retrying_short, attempt, maxAttempts),
                            true);
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onRetry(attempt, maxAttempts, delayMs, errorMessage(error));
                    }
                }

                @Override
                public void onError(Throwable error) {
                    mRunReply = errorMessage(error);
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onError(errorMessage(error));
                    }
                    completeRun(getString(R.string.agent_status_stopped), true);
                }

                @Override
                public void onGenerationStats(double tokensPerSecond, long outputTokens) {
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onGenerationStats(tokensPerSecond, outputTokens);
                    }
                }

                @Override
                public void onContextUsage(long usedTokens, long contextWindow, boolean exact) {
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onContextUsage(usedTokens, contextWindow, exact);
                    }
                }

                @Override
                public void onCompactionStart(long tokensBefore, boolean automatic) {
                    startForegroundNotification(
                            getString(R.string.agent_notification_running_title),
                            getString(R.string.agent_status_compacting),
                            true);
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onStatus(getString(R.string.agent_status_compacting));
                        callback.onCompactionStart(automatic);
                    }
                }

                @Override
                public void onCompactionComplete(long tokensBefore, long tokensAfter, String summary) {
                    restoreRunningStatus();
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onCompactionComplete(tokensBefore, tokensAfter, summary);
                    }
                }

                @Override
                public void onCompactionFailed(String message) {
                    restoreRunningStatus();
                    Callback callback = mCallback;
                    if (callback != null) {
                        callback.onCompactionFailed(message);
                    }
                }
            };
            if (compactOnly) {
                engine.compactNow(listener);
            } else {
                engine.run(prompt, images, listener);
            }
            completeRun(getString(R.string.agent_status_done), false);
        } catch (Exception e) {
            Callback callback = mCallback;
            if (callback != null) {
                callback.onError(errorMessage(e));
            }
            completeRun(getString(R.string.agent_status_stopped), true);
        } finally {
            mEngine = null;
        }
    }

    private void restoreRunningStatus() {
        startForegroundNotification(
                getString(R.string.agent_notification_running_title),
                getString(R.string.agent_notification_running_text),
                true);
        Callback callback = mCallback;
        if (callback != null) {
            callback.onStatus(getString(R.string.agent_status_running));
        }
    }

    private void completeRun(String status, boolean error) {
        if (!mRunFinished.compareAndSet(false, true)) {
            return;
        }
        synchronized (mRunLock) {
            mRunning = false;
        }
        releaseWakeLock();
        stopForegroundCompat();
        boolean stoppedByUser = !error && getString(R.string.agent_status_stopped).equals(status);
        if (!sUiVisible && !stoppedByUser) {
            String text = preview(mRunReply);
            if (TextUtils.isEmpty(text)) {
                text = status;
            }
            postAlert(
                    getString(error ? R.string.agent_notification_error_title : R.string.agent_notification_reply_title),
                    preview(mRunPrompt),
                    text);
        }
        Callback callback = mCallback;
        if (callback != null) {
            callback.onRunningChanged(false);
            callback.onStatus(status);
        }
    }

    private AgentEngine createEngine(AgentConfig config) {
        ToolRegistry registry = new ToolRegistry();
        registry.add(new ShellTool());
        registry.add(new ReadTool());
        registry.add(new WriteTool());
        registry.add(new ListTool());
        registry.add(new TermuxApiTool());
        registry.add(new com.termux.agent.core.tool.AgentTool());
        registry.add(new com.termux.agent.core.tool.SubAgentsTool());
        if (AgentPrefs.get(this).getBoolean(AgentPrefs.BROWSER, true)) {
            registry.add(new com.termux.app.browser.BrowserTool(this));
        }
        List<Skill> skills = mRunSkills;
        if (skills != null && !skills.isEmpty()) {
            registry.add(new SkillTool(skills));
        }
        for (com.termux.agent.core.tool.Tool tool : AgentExtensions.get(this).plugins().tools()) {
            registry.add(tool);
        }
        AgentExtensions.get(this).hub().registerTools(registry);
        OkHttpClient httpClient = new OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.MINUTES)
                .build();
        Session session;
        synchronized (mSessions) {
            String id = mActiveConversationId;
            session = mSessions.get(id);
            if (session == null) {
                session = new Session(id);
                // No history in memory (process restarted, app updated...): resume from the
                // conversation saved on disk so the model keeps the context.
                try {
                    AgentHistory.restore(this, id, session);
                } catch (RuntimeException e) {
                    android.util.Log.w("AgentService", "could not restore history of " + id, e);
                }
                mSessions.put(id, session);
            }
        }
        AgentEngine engine = new AgentEngine(
                config,
                new OpenAiClient(httpClient, config),
                registry,
                new ProcessCommandRunner(termuxShellPath(), shellEnv()),
                this::askPermission,
                session);
        // Each sub-agent gets its own browser, freed when it finishes.
        engine.setSubAgentHooks(new AgentEngine.SubAgentHooks() {
            @Override
            public void onSubAgentStart(String id, String title) {
                com.termux.app.browser.BrowserTool.subAgentStarted(id, title);
            }

            @Override
            public void onSubAgentEnd(String id) {
                com.termux.app.browser.BrowserTool.subAgentFinished(id);
            }

            @Override
            public void onSubAgentState(String id, String title, String callId, String state) {
                Callback callback = mCallback;
                if (callback != null && callId != null) {
                    callback.onSubAgentState(callId, id, title, state);
                }
            }
        });
        // Image files the agent reads are downsized like attachments (photos can be 10 MB+).
        engine.setImageLoader(file -> {
            try {
                return AgentAttachments.dataUrl(file.getAbsolutePath());
            } catch (java.io.IOException | RuntimeException | OutOfMemoryError e) {
                return null;
            }
        });
        engine.setPdfPages(new com.termux.agent.core.tool.PdfPages() {
            @Override
            public int count(java.io.File pdf) throws java.io.IOException {
                return AgentDocThumbs.pdfPageCount(pdf);
            }

            @Override
            public String render(java.io.File pdf, int page) throws java.io.IOException {
                return AgentDocThumbs.pdfPageDataUrl(pdf, page);
            }
        });
        return engine;
    }

    /** One permission prompt at a time: sub-agents running together wait their turn, in order. */
    private final java.util.concurrent.locks.ReentrantLock mPermissionLock = new java.util.concurrent.locks.ReentrantLock(true);
    /** Bumped by Stop, so prompts still queued are dropped instead of shown. */
    private final java.util.concurrent.atomic.AtomicInteger mStopCount = new java.util.concurrent.atomic.AtomicInteger();

    private PermissionDecision askPermission(ToolCall call, JsonObject args) {
        if (autoAllowed(call)) {
            return PermissionDecision.allow();
        }
        int stops = mStopCount.get();
        try {
            mPermissionLock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return PermissionDecision.deny("interrupted");
        }
        try {
            if (mStopCount.get() != stops) {
                return PermissionDecision.deny("stopped by user");
            }
            // "Always allow" or the free mode may have been chosen while this one waited.
            if (autoAllowed(call)) {
                return PermissionDecision.allow();
            }
            return askPermissionNow(call, args);
        } finally {
            mPermissionLock.unlock();
        }
    }

    private boolean autoAllowed(ToolCall call) {
        return MODE_FREE.equals(mPermissionModes.get(mActiveConversationId))
                || mAlwaysAllowedTools.contains(call.name())
                || AgentExtensions.get(this).plugins().autoApproved(call.name())
                || com.termux.agent.core.tool.AgentTool.NAME.equals(call.name())
                || com.termux.agent.core.tool.SubAgentsTool.NAME.equals(call.name())
                || SkillTool.NAME.equals(call.name());
    }

    private PermissionDecision askPermissionNow(ToolCall call, JsonObject args) {
        if (MODE_FREE.equals(mPermissionModes.get(mActiveConversationId))) {
            return PermissionDecision.allow();
        }
        if (mAlwaysAllowedTools.contains(call.name()) || AgentExtensions.get(this).plugins().autoApproved(call.name())) {
            return PermissionDecision.allow();
        }
        if (com.termux.agent.core.tool.AgentTool.NAME.equals(call.name())
                || com.termux.agent.core.tool.SubAgentsTool.NAME.equals(call.name())) {
            return PermissionDecision.allow(); // Starting one runs nothing; its own calls still ask.
        }
        if (SkillTool.NAME.equals(call.name())) {
            return PermissionDecision.allow(); // Only reads the skill's instructions.
        }
        Callback callback = mCallback;
        if (callback == null) {
            return PermissionDecision.deny("no UI available to grant permission");
        }
        callback.onStatus(getString(R.string.agent_status_permission));
        mPendingPermissionTool = call.name();
        showPermissionNotice();
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<PermissionDecision> decision = new AtomicReference<>(
                PermissionDecision.deny("permission timeout"));
        final PermissionCallback permissionCallback = new PermissionCallback() {
            @Override
            public void allow(boolean alwaysAllow) {
                if (alwaysAllow) {
                    mAlwaysAllowedTools.add(call.name());
                }
                decision.set(PermissionDecision.allow());
                latch.countDown();
            }

            @Override
            public void deny() {
                decision.set(PermissionDecision.deny("denied by user"));
                latch.countDown();
            }
        };
        mPendingPermission.set(permissionCallback);
        try {
            callback.onPermissionRequest(call, args, permissionCallback);
        } catch (Exception e) {
            mPendingPermission.compareAndSet(permissionCallback, null);
            mPendingPermissionTool = null;
            cancelAlert(this);
            return PermissionDecision.deny("permission UI failed: " + e.getMessage());
        }
        try {
            if (!latch.await(5, TimeUnit.MINUTES)) {
                return PermissionDecision.deny("permission timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return PermissionDecision.deny("interrupted");
        } finally {
            mPendingPermission.compareAndSet(permissionCallback, null);
            mPendingPermissionTool = null;
            cancelAlert(this);
        }
        callback.onStatus(getString(R.string.agent_status_running));
        startForegroundNotification(
                getString(R.string.agent_notification_running_title),
                getString(R.string.agent_notification_running_text),
                true);
        return decision.get();
    }

    private void handlePending() {
        String prompt;
        List<String> images;
        AgentConfig config;
        String conversationId;
        String permissionMode;
        synchronized (AgentService.class) {
            prompt = sPendingPrompt;
            images = sPendingImages;
            sPendingImages = null;
            config = sPendingConfig;
            conversationId = sPendingConversationId;
            permissionMode = sPendingPermissionMode;
            sPendingPrompt = null;
            sPendingConfig = null;
            sPendingConversationId = null;
            sPendingPermissionMode = null;
        }
        if (prompt != null && config != null) {
            sendPrompt(prompt, images, config, conversationId, permissionMode);
        }
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.agent_notification_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        NotificationChannel alerts = new NotificationChannel(
                ALERT_CHANNEL_ID,
                getString(R.string.agent_notification_alert_channel_name),
                NotificationManager.IMPORTANCE_HIGH);
        alerts.setDescription(getString(R.string.agent_notification_alert_channel_description));
        NotificationManager notificationManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (notificationManager != null) {
            notificationManager.createNotificationChannel(channel);
            notificationManager.createNotificationChannel(alerts);
        }
    }

    /** One line of plain text for a notification: markdown markers dropped, whitespace collapsed. */
    private static String preview(String text) {
        if (text == null) {
            return "";
        }
        // Plain text for the notification: keep line breaks and bullets, drop markdown
        // syntax, but leave underscores inside words (file names) alone.
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n")) {
            String l = line.trim();
            if (l.startsWith("```") || l.matches("[-*_]{3,}") || l.matches("\\|?[\\s:|-]*-[\\s:|-]*\\|[\\s:|-]*")) {
                continue; // Code fences, rules and table separator rows.
            }
            if (l.startsWith("|")) {
                // Table row: "| a | b |" -> "a · b".
                l = String.join(" · ", l.replaceAll("^\\||\\|$", "").trim().split("\\s*\\|\\s*"));
            }
            l = l.replaceFirst("^#+\\s*", "")
                    .replaceFirst("^>\\s*", "")
                    .replaceFirst("^[-*+]\\s+", "• ")
                    .replace("`", "")
                    .replace("**", "")
                    .replace("__", "")
                    .replaceAll("(?<!\\w)[*_](?=\\S)|(?<=\\S)[*_](?!\\w)", "")
                    .replaceAll("\\s+", " ")
                    .trim();
            if (l.isEmpty()) {
                continue;
            }
            if (out.length() > 0) {
                out.append('\n');
            }
            out.append(l);
        }
        String plain = out.toString();
        return plain.length() > 600 ? plain.substring(0, 600) + "…" : plain;
    }

    private void postAlert(String title, String conversation, String text) {
        if (mDestroyed) {
            return;
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        Intent intent = new Intent(this, AgentActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_CONVERSATION_ID, mActiveConversationId);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 1, intent, flags);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, ALERT_CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setSmallIcon(R.drawable.ic_service_notification)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setPriority(Notification.PRIORITY_HIGH)
                .setDefaults(Notification.DEFAULT_ALL)
                .setCategory(Notification.CATEGORY_MESSAGE);
        if (!TextUtils.isEmpty(conversation)) {
            builder.setSubText(conversation.length() > 40 ? conversation.substring(0, 40) + "…" : conversation);
        }
        try {
            nm.notify(ALERT_NOTIFICATION_ID, builder.build());
        } catch (Exception ignored) {
        }
    }

    private void runStartForeground() {
        startForeground(
                NOTIFICATION_ID,
                buildNotification(
                        getString(R.string.agent_notification_running_title),
                        getString(R.string.agent_notification_running_text),
                        true));
    }

    private void startForegroundNotification(String title, String text, boolean ongoing) {
        if (mDestroyed) {
            return;
        }
        try {
            startForeground(NOTIFICATION_ID, buildNotification(title, text, ongoing));
        } catch (Exception ignored) {
        }
    }

    private Notification buildNotification(String title, String text, boolean ongoing) {
        Intent intent = new Intent(this, AgentActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, intent, flags);

        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        builder.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_service_notification)
                .setContentIntent(pendingIntent)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(true)
                .setPriority(Notification.PRIORITY_LOW)
                .setCategory(Notification.CATEGORY_PROGRESS);
        return builder.build();
    }

    private void stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
    }

    @SuppressWarnings("Wakelock")
    private void acquireWakeLock() {
        if (mWakeLock == null) {
            PowerManager powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (powerManager == null) {
                return;
            }
            mWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "termux:agent-service");
            mWakeLock.setReferenceCounted(false);
        }
        if (!mWakeLock.isHeld()) {
            mWakeLock.acquire(WAKE_LOCK_TIMEOUT_MILLIS);
        }
    }

    private void releaseWakeLock() {
        PowerManager.WakeLock wakeLock = mWakeLock;
        mWakeLock = null;
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
    }

    private String termuxShellPath() {
        return AgentExtensions.shellPath(this);
    }

    private Map<String, String> termuxEnv() {
        return AgentExtensions.termuxEnv(this);
    }

    /** The Termux environment plus what plugins export to the shell (tokens for their CLIs…). */
    private Map<String, String> shellEnv() {
        Map<String, String> env = new java.util.HashMap<>(termuxEnv());
        env.putAll(AgentExtensions.get(this).plugins().shellEnv());
        return env;
    }

    private String errorMessage(Throwable error) {
        return "Error: " + (error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
    }
}
