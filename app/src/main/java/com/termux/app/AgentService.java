package com.termux.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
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

    /** Answers a request to enter a secret; see {@link Callback#onSecretRequest}. */
    public interface SecretCallback {
        /** The user entered it; {@code login} is the account's login name when that was asked for too. */
        void save(String login, String value);

        void cancel();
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

        /**
         * The agent needs a password or other private value: ask the user to enter it. The value
         * goes to {@code secretCallback} and is never shown to the model. {@code reason} is the
         * agent's explanation of what it is for; with {@code withLogin} the account's login name is
         * asked for as well.
         */
        default void onSecretRequest(String name, String reason, boolean withLogin, SecretCallback secretCallback) {
            secretCallback.cancel();
        }
    }

    /** Told about every conversation's run, shown or not: for the conversation list and notices. */
    public interface RunsListener {
        /** A run started or ended. */
        default void onRunsChanged() {
        }

        /** A conversation that is not on screen finished its reply (or failed). */
        default void onBackgroundFinished(String conversationId, boolean error) {
        }

        /** A conversation that is not on screen waits for a tool to be allowed. */
        default void onBackgroundPermission(String conversationId, String toolName) {
        }
    }

    /**
     * One conversation's run. Several can be going at once; each has its own engine, stop switch
     * and permission prompts, and reports to its log, which the chat screen reads when it shows
     * the conversation.
     */
    private static final class Run {
        final String id;
        final AgentRunLog log;
        final AtomicBoolean finished = new AtomicBoolean();
        /** One permission prompt at a time: sub-agents running together wait their turn, in order. */
        final java.util.concurrent.locks.ReentrantLock permissionLock = new java.util.concurrent.locks.ReentrantLock(true);
        /** Bumped by Stop, so prompts still queued are dropped instead of shown. */
        final java.util.concurrent.atomic.AtomicInteger stopCount = new java.util.concurrent.atomic.AtomicInteger();
        /** Messages the user sent before the engine existed. */
        final java.util.Queue<String> earlySteer = new java.util.concurrent.ConcurrentLinkedQueue<>();
        volatile AgentEngine engine;
        /** Set instead of {@link #engine} while Claude Code runs the turn. */
        volatile com.termux.agent.core.claudecode.ClaudeCodeEngine claudeCode;
        volatile boolean running = true;
        volatile boolean stopRequested;
        volatile String prompt = "";
        volatile String reply = "";
        volatile List<Skill> skills = Collections.emptyList();
        /** The prompt waiting for an answer, if any. Guarded by this. */
        ToolCall pendingCall;
        JsonObject pendingArgs;
        PermissionCallback pendingPermission;
        String pendingTitle;
        Callback pendingShownTo;
        /** The secret the user is asked to enter, if any. Guarded by this. */
        String pendingSecretName;
        String pendingSecretReason;
        boolean pendingSecretLogin;
        SecretCallback pendingSecret;
        Callback pendingSecretShownTo;
        /** Set when a routine started this run: nobody is watching, and nobody can be asked. */
        volatile String routineId;
        volatile String routineName = "";
        volatile boolean routineAllTools;
        /** Set when the prompt was an answer to a notification: said to the model next to it. */
        volatile String replyNote;

        Run(String id, AgentRunLog log) {
            this.id = id;
            this.log = log;
        }
    }

    private static final int NOTIFICATION_ID = 0x2A67;
    private static final String CHANNEL_ID = "agent";
    /** Alerting channel: reply finished / approval needed while the agent screen is not visible. */
    static final int ALERT_NOTIFICATION_ID = 0x2A68;
    static final String ALERT_CHANNEL_ID = "agent_alerts";
    public static final String EXTRA_CONVERSATION_ID = "com.termux.agent.CONVERSATION_ID";
    /** Starts the service to run a routine. */
    public static final String EXTRA_ROUTINE_ID = "com.termux.agent.ROUTINE_ID";
    /** What a routine may use unless the user allowed it every tool: looking, not changing. */
    private static final Set<String> ROUTINE_READ_TOOLS = new HashSet<>(java.util.Arrays.asList(
            "read", "list", SkillTool.NAME, AgentConversationsTool.NAME, com.termux.app.browser.BrowserTool.NAME,
            com.termux.agent.core.tool.AgentTool.NAME, com.termux.agent.core.tool.SubAgentsTool.NAME));
    /** A routine keeps the conversations of this many of its latest runs. */
    private static final int ROUTINE_KEPT_RUNS = 3;

    /** True while an agent screen is started (visible); alerts are only posted when it is not. */
    private static volatile boolean sUiVisible;

    public static void setUiVisible(Context context, boolean visible) {
        sUiVisible = visible;
        if (visible && !AgentCar.connected()) {
            // In a car the conversation stays up: the screen being looked at is the car's.
            cancelAlert(context);
        } else if (!visible) {
            // A request that was raised while the UI was showing needs an alert now.
            AgentService service = sInstance;
            if (service != null) {
                service.showPermissionNotice();
            }
        }
    }

    /** Shows that a run waits for approval: in the ongoing notification, or as an alert when the app is away. */
    private void showPermissionNotice() {
        Run waiting = null;
        String tool = null;
        String secret = null;
        for (Run run : mRuns.values()) {
            synchronized (run) {
                if (run.pendingCall != null) {
                    waiting = run;
                    tool = run.pendingCall.name();
                    break;
                }
                if (run.pendingSecretName != null) {
                    waiting = run;
                    secret = run.pendingSecretName;
                    break;
                }
            }
        }
        if (waiting == null) {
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
                    waiting.id,
                    getString(R.string.agent_notification_permission_title),
                    preview(waiting.prompt),
                    secret != null
                            ? getString(R.string.agent_notification_secret, secret)
                            : getString(R.string.agent_notification_permission_tool, tool));
        }
    }

    public static void cancelAlert(Context context) {
        NotificationManager nm = (NotificationManager) context.getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.cancel(ALERT_NOTIFICATION_ID);
        }
        AgentCar.cleared();
    }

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
    private static volatile int sPendingBaseItems;

    private final Map<String, Session> mSessions = new HashMap<>();
    private final Map<String, String> mPermissionModes = new ConcurrentHashMap<>();
    private volatile String mActiveConversationId = "";
    private final Set<String> mAlwaysAllowedTools = Collections.synchronizedSet(new HashSet<>());
    /** Per conversation: the secrets the user said its tools may use without asking each time. */
    private final Map<String, Set<String>> mAllowedSecrets = new java.util.concurrent.ConcurrentHashMap<>();
    /** Runs by conversation id: the ones going on, and finished ones no screen has shown yet. */
    private final Map<String, Run> mRuns = new ConcurrentHashMap<>();
    private static volatile RunsListener mRunsListener;
    private final ExecutorService mExecutor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "agent-service-engine");
        thread.setDaemon(true);
        return thread;
    });
    private final Object mRunLock = new Object();

    /** The chat screen, which shows the conversation {@link #mActiveConversationId}. */
    private volatile Callback mCallback;
    private volatile boolean mDestroyed;
    private PowerManager.WakeLock mWakeLock;

    /**
     * Starts a run in a conversation; other conversations' runs keep going.
     *
     * @param images paths of attached image files, sent to vision models
     * @param baseItems how many items the conversation has now, before the run adds its own
     */
    public static void start(
            Context context,
            String prompt,
            List<String> images,
            AgentConfig config,
            String conversationId,
            String permissionMode,
            int baseItems,
            Callback callback) {
        AgentService service = sInstance;
        if (service != null && !service.mDestroyed) {
            service.sendPrompt(prompt, images, config, conversationId, permissionMode, baseItems, callback);
            return;
        }
        synchronized (AgentService.class) {
            sPendingPrompt = prompt;
            sPendingImages = images;
            sPendingConfig = config;
            sPendingConversationId = conversationId;
            sPendingPermissionMode = permissionMode;
            sPendingBaseItems = baseItems;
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
        handlePending();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        runStartForeground();
        handlePending();
        String routineId = intent == null ? null : intent.getStringExtra(EXTRA_ROUTINE_ID);
        if (routineId != null) {
            startRoutine(routineId);
        }
        String reply = intent == null ? null : intent.getStringExtra(AgentCar.EXTRA_REPLY_TEXT);
        if (reply != null) {
            startReply(intent.getStringExtra(EXTRA_CONVERSATION_ID), reply);
        }
        if (!isAnyRunning()) {
            stopForegroundCompat(); // Nothing was started after all.
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        // Stop MCP server processes / sessions with the service.
        new Thread(() -> AgentExtensions.get(getApplicationContext()).hub().closeAll(), "mcp-close").start();
        for (Run run : mRuns.values()) {
            AgentEngine engine = run.engine;
            if (engine != null) {
                engine.cancel();
            }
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

    /**
     * The chat screen now shows this conversation. If it has a run (going on, or finished unseen),
     * the screen is first given the whole run so far, then what comes next; a permission prompt
     * waiting for an answer is shown again. Call {@link #runBaseItems} first to know where the
     * replay starts from.
     */
    public void attach(String conversationId, Callback callback) {
        String id = conversationId == null ? "" : conversationId;
        for (Run other : mRuns.values()) {
            if (!other.id.equals(id)) {
                detach(other, callback);
            }
        }
        mActiveConversationId = id;
        mCallback = callback;
        Run run = mRuns.get(id);
        if (run != null && callback != null) {
            run.log.attach(callback);
            presentPermission(run);
            presentSecret(run);
        }
    }

    /** The chat screen went away or shows another conversation: runs go on, unwatched. */
    public void detach(Callback callback) {
        for (Run run : mRuns.values()) {
            detach(run, callback);
        }
        if (mCallback == callback) {
            mCallback = null;
        }
    }

    private void detach(Run run, Callback callback) {
        if (!run.running && run.log.live() == callback) {
            // It ended on a screen that may not have saved it yet: keep it until one has.
            run.log.save(this, run.id);
        }
        run.log.detach(callback);
        synchronized (run) {
            if (run.pendingShownTo == callback) {
                run.pendingShownTo = null; // Shown again when the conversation is opened.
            }
            if (run.pendingSecretShownTo == callback) {
                run.pendingSecretShownTo = null;
            }
        }
    }

    /**
     * How many items the conversation had when its current run started, or -1 if it has no run
     * the screen still needs to show. The screen cuts the conversation back to that before
     * {@link #attach} replays the run.
     */
    public int runBaseItems(String conversationId) {
        Run run = mRuns.get(conversationId == null ? "" : conversationId);
        return run == null ? -1 : run.log.baseItems();
    }

    /** The screen has shown the conversation's finished run and saved it: forget the run. */
    public void consumeRun(String conversationId) {
        String id = conversationId == null ? "" : conversationId;
        Run run = mRuns.get(id);
        if (run != null && !run.running) {
            mRuns.remove(id, run);
            AgentRunLog.delete(this, id);
        }
    }

    /** Whether this conversation's run waits for the user to allow a tool. */
    public boolean isWaitingForPermission(String conversationId) {
        Run run = mRuns.get(conversationId == null ? "" : conversationId);
        if (run == null) {
            return false;
        }
        synchronized (run) {
            return run.pendingCall != null || run.pendingSecretName != null;
        }
    }

    public static void setRunsListener(RunsListener listener) {
        mRunsListener = listener;
    }

    public static void clearRunsListener(RunsListener listener) {
        if (mRunsListener == listener) {
            mRunsListener = null;
        }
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
        mAllowedSecrets.remove(conversationId == null ? "" : conversationId);
    }

    /** Estimated tokens the conversation occupies, or -1 when the service has no history for it. */
    public long estimateContextTokens(String conversationId) {
        Session session = getSession(conversationId);
        if (session == null || session.size() == 0) {
            return -1;
        }
        return TokenEstimator.session(session, 0);
    }

    /** Whether this conversation has a run going on. */
    public boolean isRunning(String conversationId) {
        Run run = mRuns.get(conversationId == null ? "" : conversationId);
        return run != null && run.running;
    }

    /** Whether any conversation has a run going on. */
    public boolean isAnyRunning() {
        for (Run run : mRuns.values()) {
            if (run.running) {
                return true;
            }
        }
        return false;
    }

    /**
     * Gives the conversation's running agent a message from the user: it reads it before its next
     * step and the chat shows it then. False if the conversation is not running.
     */
    public boolean steer(String conversationId, String text) {
        Run run = mRuns.get(conversationId == null ? "" : conversationId);
        if (run == null || !run.running || TextUtils.isEmpty(text) || run.claudeCode != null) {
            return false; // Claude Code takes one message a turn.
        }
        AgentEngine engine = run.engine;
        if (engine != null) {
            engine.steer("user", text);
        } else {
            run.earlySteer.add(text); // Still connecting: handed over when the engine starts.
        }
        return true;
    }

    /** Gives a running sub-agent a message from the user; false if it is no longer running. */
    public boolean steerSubAgent(String agentId, String text) {
        for (Run run : mRuns.values()) {
            AgentEngine engine = run.engine;
            if (run.running && engine != null && engine.subAgents().steerFromUser(agentId, text)) {
                return true;
            }
        }
        return false;
    }

    /** Stops one sub-agent and leaves the rest of the run going; false if it is no longer running. */
    public boolean stopSubAgent(String agentId) {
        for (Run run : mRuns.values()) {
            AgentEngine engine = run.engine;
            if (run.running && engine != null && engine.subAgents().stopFromUser(agentId)) {
                return true;
            }
        }
        return false;
    }

    /** Stops this conversation's run; the others go on. */
    public void stop(String conversationId) {
        Run run = mRuns.get(conversationId == null ? "" : conversationId);
        if (run == null) {
            return;
        }
        run.stopRequested = true;
        run.stopCount.incrementAndGet();
        AgentEngine engine = run.engine;
        if (engine != null) {
            engine.cancel();
        }
        com.termux.agent.core.claudecode.ClaudeCodeEngine claudeCode = run.claudeCode;
        if (claudeCode != null) {
            claudeCode.cancel();
        }
        PermissionCallback pending;
        SecretCallback pendingSecret;
        synchronized (run) {
            pending = run.pendingPermission;
            pendingSecret = run.pendingSecret;
        }
        if (pending != null) {
            pending.deny(); // Nothing stays waiting on a prompt of a stopped run.
        }
        if (pendingSecret != null) {
            pendingSecret.cancel();
        }
    }

    public void clearConversation(String conversationId) {
        if (isRunning(conversationId) || mDestroyed) {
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

    public void sendPrompt(String prompt, List<String> images, AgentConfig config, String conversationId,
                           String permissionMode, int baseItems, Callback callback) {
        sendPrompt(prompt, images, config, conversationId, permissionMode, baseItems, callback, null, null);
    }

    /**
     * The user answered the agent's notification, from the phone, a watch or by voice in a car:
     * their next message in that conversation, with nobody looking at the chat.
     */
    private void startReply(String conversationId, String text) {
        text = text == null ? "" : text.trim();
        if (mDestroyed || text.isEmpty()) {
            return;
        }
        String id = conversationId == null ? "" : conversationId;
        if (!id.isEmpty() && steer(id, text)) {
            AgentCar.replied(this, id, text); // Still working: it reads this before its next step.
            return;
        }
        AgentConversations.Conversation conversation = null;
        if (!id.isEmpty()) {
            for (AgentConversations.Conversation c : AgentConversations.load(this)) {
                if (id.equals(c.id)) {
                    conversation = c;
                }
            }
        }
        if (conversation == null) {
            conversation = AgentConversations.create();
            conversation.title = text.length() > 40 ? text.substring(0, 40) + "…" : text;
            conversation.workDir = AgentPrefs.defaultWorkDir(this);
            conversation.permissionMode = AgentPrefs.get(this).getBoolean(AgentPrefs.DEFAULT_FREE_MODE, false)
                    ? MODE_FREE : MODE_ASK;
            AgentConversations.addFromBackground(this, conversation);
            AgentCar.rename(id, conversation.id);
            id = conversation.id;
        }
        AgentCar.replied(this, id, text);
        AgentConfig config = backgroundConfig(TextUtils.isEmpty(conversation.workDir)
                ? AgentPrefs.defaultWorkDir(this) : conversation.workDir);
        if (config == null) {
            postAlert(id, getString(R.string.agent_notification_error_title), "", getString(R.string.agent_status_config_required));
            return;
        }
        // What the last run did unseen is kept in front of what this one does, for the chat to show both.
        AgentRunLog log = null;
        Run old = mRuns.get(id);
        if (old != null && !old.running && old.log.live() == null && AgentRunLog.load(this, id) != null) {
            log = old.log;
        } else if (old == null) {
            log = AgentRunLog.load(this, id);
        }
        if (log == null) {
            log = new AgentRunLog(conversation.items.size());
        }
        String note = AgentCar.connected()
                ? "(The user said this by voice while driving. Your answer is read aloud to them and they cannot look"
                + " at a screen: answer in a few short spoken sentences, with no markdown, lists, tables, code or"
                + " links, and nothing they would have to read. They cannot approve anything now, so do not start"
                + " work that needs their approval; say what you would do and that it waits for them.)"
                : "(The user answered from a notification and will read your answer in one: keep it short and plain.)";
        sendPrompt(text, null, config, id, conversation.permissionMode, log.baseItems(), null, null, log, note);
    }

    /** The settings as they are now, for a run nobody started from the chat; null when no model is set up. */
    private AgentConfig backgroundConfig(String workDir) {
        SharedPreferences prefs = AgentPrefs.get(this);
        String baseUrl = AgentPrefs.baseUrl(this);
        String model = AgentPrefs.model(this);
        if (TextUtils.isEmpty(baseUrl) || TextUtils.isEmpty(model)) {
            return null;
        }
        List<String> extraDirs = new java.util.ArrayList<>();
        extraDirs.add(AgentAttachments.dir().getAbsolutePath());
        for (java.io.File root : AgentExtensions.get(this).skillRoots()) {
            extraDirs.add(root.getAbsolutePath());
        }
        return AgentConfig.builder()
                .baseUrl(baseUrl)
                .apiKey(AgentPrefs.apiKey(this))
                .model(model)
                .systemPrompt(AgentPrefs.systemPrompt(this))
                .workingDir(workDir)
                .extraDirs(extraDirs)
                .extraBody(AgentProviders.reasoningBody(this, AgentProviders.active(this), model))
                .contextWindow(prefs.getInt(AgentPrefs.CONTEXT_WINDOW_OVERRIDE, 0))
                .compactThreshold(prefs.getBoolean(AgentPrefs.AUTO_COMPACT, true) ? AgentPrefs.COMPACT_THRESHOLD : 2.0)
                .build();
    }

    /**
     * Runs a routine: a new conversation with its prompt, and nobody to ask. Its final message is
     * what the user is told, unless it says there is nothing to tell.
     */
    private void startRoutine(String routineId) {
        com.termux.agent.core.routine.RoutineStore store = AgentAssistant.routines(this);
        com.termux.agent.core.routine.Routine routine = store.get(routineId);
        if (routine == null || mDestroyed) {
            return;
        }
        for (Run other : mRuns.values()) {
            if (other.running && routineId.equals(other.routineId)) {
                return; // Its last run is still going.
            }
        }
        AgentConversations.Conversation conversation = AgentConversations.create();
        conversation.title = routine.name;
        String workDir = AgentPrefs.defaultWorkDir(this);
        conversation.workDir = workDir;
        long now = System.currentTimeMillis();
        try {
            routine = store.started(routineId, conversation.id, now);
            if (backgroundConfig(workDir) == null) {
                store.finished(routineId, com.termux.agent.core.routine.Routine.STATUS_ERROR,
                        getString(R.string.agent_status_config_required));
                store.forgetConversation(routineId, conversation.id);
                postAlert("", getString(R.string.agent_routine_failed_title, routine.name), routine.name,
                        getString(R.string.agent_status_config_required));
                return;
            }
            // Older runs make room.
            while (routine.conversations.size() > ROUTINE_KEPT_RUNS) {
                String old = routine.conversations.get(0);
                routine.conversations.remove(0);
                store.forgetConversation(routineId, old);
                Run oldRun = mRuns.get(old);
                if (oldRun != null && oldRun.running) {
                    continue;
                }
                mRuns.remove(old);
                AgentRunLog.delete(this, old);
                AgentConversations.removeFromBackground(this, old);
            }
        } catch (java.io.IOException | RuntimeException e) {
            android.util.Log.w("AgentService", "routine not started: " + routineId, e);
            return;
        }
        AgentConversations.addFromBackground(this, conversation);
        AgentConfig config = backgroundConfig(workDir);
        if (config == null) {
            return;
        }
        sendPrompt(routine.prompt, null, config, conversation.id, MODE_ASK, 0, null, routine, null);
    }

    private void sendPrompt(String prompt, List<String> images, AgentConfig config, String conversationId,
                            String permissionMode, int baseItems, Callback callback,
                            com.termux.agent.core.routine.Routine routine, AgentRunLog continued) {
        sendPrompt(prompt, images, config, conversationId, permissionMode, baseItems, callback, routine, continued, null);
    }

    private void sendPrompt(String prompt, List<String> images, AgentConfig config, String conversationId,
                            String permissionMode, int baseItems, Callback callback,
                            com.termux.agent.core.routine.Routine routine, AgentRunLog continued, String replyNote) {
        if (mDestroyed || TextUtils.isEmpty(prompt) || config == null) {
            return;
        }
        final String id = conversationId == null ? "" : conversationId;
        final Run run;
        synchronized (mRunLock) {
            Run old = mRuns.get(id);
            if (old != null && old.running) {
                return;
            }
            run = new Run(id, continued != null ? continued : new AgentRunLog(baseItems));
            run.replyNote = replyNote;
            if (routine != null) {
                run.routineId = routine.id;
                run.routineName = routine.name;
                run.routineAllTools = routine.allTools();
            }
            mRuns.put(id, run);
        }
        if (continued == null) {
            AgentRunLog.delete(this, id);
        }
        setPermissionMode(id, permissionMode);
        run.prompt = prompt;
        if (routine == null && replyNote == null) {
            cancelAlert(this);
        }
        startForegroundNotification(
                getString(R.string.agent_notification_running_title),
                getString(R.string.agent_notification_running_text),
                true);
        acquireWakeLock();
        if (callback != null) {
            // The screen that sent the prompt is showing this conversation.
            attach(id, callback);
        }
        run.log.onRunningChanged(true);
        run.log.onStatus(getString(R.string.agent_status_running));
        notifyRunsChanged();
        try {
            boolean compactOnly = COMPACT_COMMAND.equalsIgnoreCase(prompt.trim());
            mExecutor.execute(() -> runEngine(run, prompt, images, config, compactOnly));
        } catch (Exception e) {
            run.log.onError(errorMessage(e));
            completeRun(run, getString(R.string.agent_status_stopped), true);
        }
    }

    private void notifyRunsChanged() {
        RunsListener listener = mRunsListener;
        if (listener != null) {
            listener.onRunsChanged();
        }
    }

    private void runEngine(final Run run, String prompt, List<String> imagePaths, AgentConfig config, boolean compactOnly) {
        // MCP servers and skills: connect (first run / after config changes) and describe them.
        AgentExtensions extensions = AgentExtensions.get(this);
        List<Skill> skills = Collections.emptyList();
        final String shownPrompt = prompt;
        if (!compactOnly) {
            if (extensions.needsConnecting()) {
                Callback cb = run.log;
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
            java.text.SimpleDateFormat nowFormat = new java.text.SimpleDateFormat("EEEE yyyy-MM-dd HH:mm", java.util.Locale.US);
            extra.append("\n\n## Now\n").append(nowFormat.format(new java.util.Date())).append(" (time zone ")
                    .append(java.util.TimeZone.getDefault().getID()).append("), when this message was sent.");
            if (AgentAssistant.memoryEnabled(this)) {
                extra.append("\n\n").append(AgentAssistant.memory(this).promptSection(run.routineId == null));
            }
            if (run.routineId != null) {
                extra.append("\n\n## Scheduled run\nThis is your routine \"").append(run.routineName)
                        .append("\", started by its schedule. The user is not watching and cannot answer questions,"
                                + " so do not ask any: do the task below and end with the message for the user,"
                                + " which they get as a notification. Put what matters in its first sentence. If"
                                + " there is nothing worth telling them, answer exactly ")
                        .append(com.termux.agent.core.routine.Routine.STATUS_SILENT_REPLY)
                        .append(" and nothing else. ")
                        .append(run.routineAllTools
                                ? "Saved passwords are not available in a scheduled run."
                                : "You can read files, load skills, look at earlier conversations, read the calendar"
                                + " and the phone's notifications, and use the browser."
                                + " Tools that change things (shell, write and others) and saved passwords are refused"
                                + " here: do not retry them, finish with what you have and say what you could not do.");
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
            if (run.routineId != null) {
                // Said again next to the task, where models heed it; the chat shows the task alone.
                prompt = prompt + "\n\n(This is a scheduled run and nobody is reading along. Your last message is"
                        + " sent to the user as a notification. If the task leaves nothing worth telling them,"
                        + " that last message must be exactly "
                        + com.termux.agent.core.routine.Routine.STATUS_SILENT_REPLY + " and nothing else.)";
            }
            if (run.replyNote != null) {
                prompt = prompt + "\n\n" + run.replyNote;
            }
            try {
                String expanded = SkillLoader.expandCommand(prompt, skills);
                if (expanded != null) {
                    prompt = expanded;
                }
            } catch (java.io.IOException ignored) {
            }
            Callback cb = run.log;
            if (cb != null) {
                cb.onStatus(getString(R.string.agent_status_running));
            }
        }
        run.skills = skills;
        if (AgentProviders.isClaudeCode(config.baseUrl())) {
            if (compactOnly) {
                run.log.onError("Error: Claude Code looks after its own context; there is nothing to compact here.");
                completeRun(run, getString(R.string.agent_status_stopped), true);
            } else {
                runClaudeCode(run, shownPrompt, prompt, config);
            }
            return;
        }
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
            engine = createEngine(run, config);
        } catch (Exception e) {
            Callback callback = run.log;
            if (callback != null) {
                callback.onError(errorMessage(e));
            }
            completeRun(run, getString(R.string.agent_status_stopped), true);
            return;
        }
        run.engine = engine;
        if (run.stopRequested) {
            engine.cancel(); // Stopped while it was still connecting.
        }
        for (String early; (early = run.earlySteer.poll()) != null; ) {
            engine.steer("user", early);
        }
        try {
            AgentListener listener = new AgentListener() {
                @Override
                public void onUserMessage(String userPrompt) {
                    Callback callback = run.log;
                    if (callback != null) {
                        // A /skill command is expanded for the model; show what the user typed.
                        callback.onUserMessage(shownPrompt != null ? shownPrompt : userPrompt);
                    }
                }

                @Override
                public void onSteerMessage(String from, String text) {
                    if ("user".equals(from)) {
                        run.log.onUserMessage(text); // Shown where the agent read it.
                    }
                }

                @Override
                public void onStep(int step) {
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onStep(step);
                    }
                }

                @Override
                public void onAssistantTextDelta(String delta) {
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onAssistantTextDelta(delta);
                    }
                }

                @Override
                public void onReasoningDelta(String delta) {
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onReasoningDelta(delta);
                    }
                }

                @Override
                public void onToolCallStart(String id, String name) {
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onToolCallStart(id, name);
                    }
                }

                @Override
                public void onToolCallArgsComplete(String id, String toolName, String args) {
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onToolCallArgsComplete(id, toolName, args);
                    }
                }

                @Override
                public void onCommandOutput(String toolCallId, String toolName, String delta) {
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onCommandOutput(toolCallId, toolName, delta);
                    }
                }

                @Override
                public void onCommandErrorOutput(String toolCallId, String toolName, String delta) {
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onCommandErrorOutput(toolCallId, toolName, delta);
                    }
                }

                @Override
                public void onToolImage(String toolCallId, String toolName, String dataUrl) {
                    String path = AgentConversations.saveSeenImage(AgentService.this, dataUrl);
                    Callback callback = run.log;
                    if (path != null && callback != null) {
                        callback.onToolImage(toolCallId, toolName, path);
                    }
                }

                @Override
                public void onToolResult(String toolCallId, String toolName, String result) {
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onToolResult(toolCallId, toolName, result);
                    }
                }

                @Override
                public void onComplete(String finalContent) {
                    run.reply = finalContent == null ? "" : finalContent;
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onComplete(finalContent);
                    }
                    completeRun(run, 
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
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onRetry(attempt, maxAttempts, delayMs, errorMessage(error));
                    }
                }

                @Override
                public void onError(Throwable error) {
                    run.reply = errorMessage(error);
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onError(errorMessage(error));
                    }
                    completeRun(run, getString(R.string.agent_status_stopped), true);
                }

                @Override
                public void onGenerationStats(double tokensPerSecond, long outputTokens) {
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onGenerationStats(tokensPerSecond, outputTokens);
                    }
                }

                @Override
                public void onContextUsage(long usedTokens, long contextWindow, boolean exact) {
                    Callback callback = run.log;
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
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onStatus(getString(R.string.agent_status_compacting));
                        callback.onCompactionStart(automatic);
                    }
                }

                @Override
                public void onCompactionComplete(long tokensBefore, long tokensAfter, String summary) {
                    restoreRunningStatus();
                    Callback callback = run.log;
                    if (callback != null) {
                        callback.onCompactionComplete(tokensBefore, tokensAfter, summary);
                    }
                }

                @Override
                public void onCompactionFailed(String message) {
                    restoreRunningStatus();
                    Callback callback = run.log;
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
            completeRun(run, getString(R.string.agent_status_done), false);
        } catch (Exception e) {
            Callback callback = run.log;
            if (callback != null) {
                callback.onError(errorMessage(e));
            }
            completeRun(run, getString(R.string.agent_status_stopped), true);
        } finally {
            run.engine = null;
            // The main browser is free for another conversation; a browser of its own goes away.
            com.termux.app.browser.BrowserTool.runFinished(run.id);
        }
    }

    /**
     * A turn run by Claude Code, as the user installed it in Termux and signed in to it, instead
     * of the built-in engine. It brings its own tools; the app's own are not offered to it yet.
     */
    private void runClaudeCode(final Run run, String shownPrompt, String prompt, AgentConfig config) {
        final com.termux.agent.core.claudecode.ClaudeCodeEngine claude =
                new com.termux.agent.core.claudecode.ClaudeCodeEngine(termuxShellPath(), shellEnv(), config.workingDir());
        run.claudeCode = claude;
        if (run.stopRequested) {
            claude.cancel();
        }
        SharedPreferences sessions = getSharedPreferences("agent_claude_code", MODE_PRIVATE);
        final String toolsToken = java.util.UUID.randomUUID().toString();
        try {
            run.log.onUserMessage(shownPrompt);
            String waiting = prepareClaudeCode(run, false);
            if (waiting != null) {
                run.log.onAssistantTextDelta(waiting);
                run.reply = waiting;
                run.log.onComplete(waiting);
                completeRun(run, getString(R.string.agent_status_done), false);
                return;
            }
            AgentListener listener = new AgentListener() {
                @Override
                public void onStep(int step) {
                    run.log.onStep(step);
                }

                @Override
                public void onAssistantTextDelta(String delta) {
                    run.log.onAssistantTextDelta(delta);
                }

                @Override
                public void onReasoningDelta(String delta) {
                    run.log.onReasoningDelta(delta);
                }

                @Override
                public void onToolCallStart(String id, String name) {
                    run.log.onToolCallStart(id, phoneTool(name));
                }

                @Override
                public void onToolCallArgsComplete(String id, String toolName, String args) {
                    run.log.onToolCallArgsComplete(id, phoneTool(toolName), args);
                }

                @Override
                public void onToolResult(String toolCallId, String toolName, String result) {
                    run.log.onToolResult(toolCallId, phoneTool(toolName), result);
                }

                @Override
                public void onComplete(String finalContent) {
                    run.reply = finalContent == null ? "" : finalContent;
                    run.log.onComplete(finalContent);
                }
            };
            boolean free = run.routineId != null ? run.routineAllTools : MODE_FREE.equals(mPermissionModes.get(run.id));
            ClaudeTools tools = new ClaudeTools();
            tools.run = run;
            tools.config = config;
            tools.secrets = secretStore(run);
            tools.registry = new ToolRegistry();
            tools.registry.add(new ShellTool());
            tools.registry.add(new TermuxApiTool());
            addAppTools(tools.registry, run);
            mClaudeTools.put(toolsToken, tools);
            String mcpUrl = mClaudeToolServer.url(toolsToken);
            // What the app tells its own engine about the moment, memory, skills and the run, minus
            // the part that describes the built-in engine's tools.
            String base = AgentPrefs.systemPrompt(this);
            String whole = config.systemPrompt() == null ? "" : config.systemPrompt();
            String system = "You are the agent of Agentic Termux, an app on the user's Android phone; the shell is Termux."
                    + " Besides your own tools you have the phone's, named mcp__phone__<tool>: memory, conversations,"
                    + " calendar, notifications, alarm, routines, secrets, skill, skill_manage, browser, termux_api and"
                    + " shell. Where the notes below name a tool, such as memory, that is mcp__phone__memory. Use your"
                    + " own tools for files and commands. Passwords and keys the user saved are used as"
                    + " {{secret:NAME}}, which only the phone's tools fill in: for a command that needs one, use"
                    + " mcp__phone__shell instead of your own Bash."
                    + (base != null && whole.startsWith(base) ? whole.substring(base.length()) : "");
            String model = "default".equals(config.model()) ? "" : config.model();
            String session = sessions.getString(run.id, null);
            com.termux.agent.core.claudecode.ClaudeCodeEngine.Result result;
            try {
                result = claude.run(prompt, session, free, system, model, mcpUrl, listener);
            } catch (java.io.IOException e) {
                String why = e.getMessage() == null ? "" : e.getMessage();
                if (claude.isCancelled()) {
                    throw e;
                } else if (why.contains("claude_code_version_too_old") || why.contains("or newer is required")) {
                    // The model needs a newer Claude Code than the one installed: fetch it and ask again.
                    String waiting2 = prepareClaudeCode(run, true);
                    if (waiting2 != null) {
                        throw e;
                    }
                    result = claude.run(prompt, session, free, system, model, mcpUrl, listener);
                } else if (session != null && why.contains("No conversation found")) {
                    // Claude Code no longer has that session (reinstalled, cleaned up): start a new one.
                    sessions.edit().remove(run.id).apply();
                    result = claude.run(prompt, null, free, system, model, mcpUrl, listener);
                } else {
                    throw e;
                }
            }
            if (result.sessionId != null) {
                sessions.edit().putString(run.id, result.sessionId).apply();
            }
            completeRun(run, getString(claude.isCancelled() ? R.string.agent_status_stopped : R.string.agent_status_done), false);
        } catch (Exception e) {
            run.log.onError(errorMessage(e));
            completeRun(run, getString(R.string.agent_status_stopped), true);
        } finally {
            run.claudeCode = null;
            mClaudeTools.remove(toolsToken);
            com.termux.app.browser.BrowserTool.runFinished(run.id);
        }
    }

    /**
     * Installs the current Claude Code in Termux. Its Linux build needs glibc, which Android does
     * not have, so it is started with Termux's own glibc loader. The file is the one Anthropic
     * publishes, checked against its checksum and left as it is.
     */
    /** Writes the command that starts it; run again by every build, so an older install gets the current one. */
    private static final String CLAUDE_CODE_WRAPPER = ""
                    + "LOADER=$(ls \"$PREFIX\"/glibc/lib/ld-linux-*.so.* | head -n 1)\n"
                    + "DIR=\"$HOME/.agent/claude-code\"\n"
                    + "rm -f \"$PREFIX/bin/claude\"\n"
                    + "cat > \"$PREFIX/bin/claude\" <<WRAPPER\n"
                    + "#!$PREFIX/bin/bash\n"
                    + "# Runs Claude Code, as published, with Termux's glibc. Written by Agentic Termux.\n"
                    + "unset LD_PRELOAD\n"
                    + "export SHELL=\"$PREFIX/bin/bash\" DISABLE_AUTOUPDATER=1\n"
                    + "# While the app runs, connections go through its tunnel, which looks names up the Android way.\n"
                    + "if [ -r \"$DIR/proxy\" ]; then\n"
                    + "  port=\\$(cat \"$DIR/proxy\")\n"
                    + "  if (exec 3<>/dev/tcp/127.0.0.1/\\$port) 2>/dev/null; then\n"
                    + "    export HTTPS_PROXY=\"http://127.0.0.1:\\$port\" https_proxy=\"http://127.0.0.1:\\$port\"\n"
                    + "  fi\n"
                    + "fi\n"
                    + "exec \"$LOADER\" --library-path \"$PREFIX/glibc/lib\" \"$DIR/claude.bin\" \"\\$@\"\n"
                    + "WRAPPER\n"
                    + "chmod 700 \"$PREFIX/bin/claude\"\n";

    private static final String CLAUDE_CODE_INSTALL = ""
                    + "set -e\n"
                    + "export DEBIAN_FRONTEND=noninteractive\n"
                    + "BASE=https://downloads.claude.ai/claude-code-releases\n"
                    + "DIR=\"$HOME/.agent/claude-code\"\n"
                    + "case \"$(uname -m)\" in aarch64|arm64) ARCH=arm64 ;; x86_64) ARCH=x64 ;; *) echo \"Claude Code has no build for $(uname -m).\"; exit 1 ;; esac\n"
                    + "echo \"Installing the glibc libraries Claude Code needs...\"\n"
                    + "pkg install -y -o Dpkg::Options::=--force-confold glibc-repo\n"
                    + "pkg install -y -o Dpkg::Options::=--force-confold glibc-runner curl\n"
                    + "LOADER=$(ls \"$PREFIX\"/glibc/lib/ld-linux-*.so.* | head -n 1)\n"
                    + "[ -x \"$LOADER\" ] || { echo \"The glibc loader is missing.\"; exit 1; }\n"
                    + "VERSION=$(curl -fsSL \"$BASE/latest\")\n"
                    + "case \"$VERSION\" in [0-9]*.[0-9]*.[0-9]*) ;; *) echo \"Could not find the current Claude Code version.\"; exit 1 ;; esac\n"
                    + "SUM=$(curl -fsSL \"$BASE/$VERSION/manifest.json\" | tr -d '\\n ' | grep -o \"\\\"linux-$ARCH\\\":{[^{}]*\" | grep -o '\"checksum\":\"[a-f0-9]*' | cut -d'\"' -f4)\n"
                    + "[ ${#SUM} -eq 64 ] || { echo \"Could not read the checksum of Claude Code $VERSION.\"; exit 1; }\n"
                    + "mkdir -p \"$DIR\"\n"
                    + "echo \"Downloading Claude Code $VERSION (linux-$ARCH)...\"\n"
                    + "curl -fL --progress-bar -o \"$DIR/claude.new\" \"$BASE/$VERSION/linux-$ARCH/claude\"\n"
                    + "[ \"$(sha256sum \"$DIR/claude.new\" | cut -c1-64)\" = \"$SUM\" ] || { rm -f \"$DIR/claude.new\"; echo \"The download does not match its checksum.\"; exit 1; }\n"
                    + "chmod 700 \"$DIR/claude.new\"\n"
                    + "mv \"$DIR/claude.new\" \"$DIR/claude.bin\"\n"
                    + "npm uninstall -g @anthropic-ai/claude-code >/dev/null 2>&1 || true\n"
                    + "rm -f \"$PREFIX/bin/claude\"\n"
                    + CLAUDE_CODE_WRAPPER
                    + "if claude --version; then exit 0; fi\n"
                    // Android stops some Linux programs it was not built for. The older Claude Code is
                    // plain JavaScript and runs anywhere Node does, but only knows the older models.
                    + "echo \"Claude Code $VERSION does not start on this device. Installing the older 2.1.112 instead; it only has the older models.\"\n"
                    + "rm -f \"$PREFIX/bin/claude\" \"$DIR/claude.bin\"\n"
                    + "node --version >/dev/null 2>&1 || { pkg upgrade -y -o Dpkg::Options::=--force-confold; pkg install -y -o Dpkg::Options::=--force-confold nodejs; }\n"
                    + "npm install -g @anthropic-ai/claude-code@2.1.112\n"
                    + "claude --version\n";

    /**
     * Gets Claude Code ready by itself: installs it in Termux when it is missing, and opens its
     * sign-in in a terminal when nobody is signed in. Signing in is Claude Code's own doing, in
     * its own screen; the app does not see it.
     *
     * @param update true to fetch the current version even when one is installed
     * @return null when it is ready, else what to tell the user instead of an answer
     */
    private String prepareClaudeCode(final Run run, boolean update) throws Exception {
        ProcessCommandRunner shell = new ProcessCommandRunner(termuxShellPath(), shellEnv());
        java.util.function.BooleanSupplier stopped = () -> run.stopRequested;
        String home = AgentPrefs.defaultWorkDir(this);
        if (update || shell.run("command -v claude >/dev/null 2>&1", home, 20_000).exitCode() != 0) {
            final String id = "claude-code-setup-" + System.currentTimeMillis();
            final String name = "claude_code_setup";
            run.log.onToolCallStart(id, name);
            JsonObject args = new JsonObject();
            args.addProperty("command", update ? "Update Claude Code" : "Install Claude Code");
            run.log.onToolCallArgsComplete(id, name, args.toString());
            com.termux.agent.core.tool.CommandResult result = shell.run(CLAUDE_CODE_INSTALL, home, 30 * 60_000,
                    new com.termux.agent.core.tool.CommandOutputListener() {
                        @Override
                        public void onOutput(String delta) {
                            run.log.onCommandOutput(id, name, delta);
                        }

                        @Override
                        public void onError(String delta) {
                            run.log.onCommandErrorOutput(id, name, delta);
                        }
                    }, stopped);
            String[] lines = result.stdout().trim().split("\n");
            run.log.onToolResult(id, name, result.exitCode() == 0 ? "Installed Claude Code " + lines[lines.length - 1].trim()
                    : "Exit " + result.exitCode() + ": " + lines[lines.length - 1].trim());
            if (run.stopRequested) {
                return getString(R.string.agent_claude_code_setup_stopped);
            }
            if (result.exitCode() != 0) {
                throw new java.io.IOException(getString(R.string.agent_claude_code_setup_failed));
            }
        }
        int tunnel = AgentClaudeProxy.start();
        shell.run("if [ -x \"$HOME/.agent/claude-code/claude.bin\" ]; then\n" + CLAUDE_CODE_WRAPPER
                + (tunnel > 0 ? "echo " + tunnel + " > \"$DIR/proxy\"\n" : "rm -f \"$DIR/proxy\"\n") + "fi", home, 20_000);
        com.termux.agent.core.tool.CommandResult status = shell.run("claude auth status 2>&1", home, 60_000);
        String said = status.stdout().replaceAll("\\s+", "");
        boolean signedOut = said.contains("\"loggedIn\":false") || said.toLowerCase(java.util.Locale.ROOT).contains("notloggedin");
        if (!signedOut) {
            return null; // Signed in, or this version cannot say: the run itself will tell.
        }
        try {
            String bash = com.termux.shared.termux.TermuxConstants.TERMUX_BIN_PREFIX_DIR_PATH + "/bash";
            Intent open = new Intent(com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE.ACTION_SERVICE_EXECUTE,
                    android.net.Uri.fromFile(new java.io.File(bash)));
            open.setClass(this, TermuxService.class);
            open.putExtra(com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_ARGUMENTS, new String[] {"-c",
                    // The older one is a script for Node, which this terminal cannot start by its first line.
                    "if [ -x \"$HOME/.agent/claude-code/claude.bin\" ]; then claude auth login;"
                            + " else node \"$(command -v claude)\" auth login; fi; echo; echo 'When you are signed in, go back to the agent and send your message again.'; exec bash"});
            open.putExtra(com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_RUNNER, "terminal-session");
            open.putExtra(com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_SESSION_ACTION, "0");
            open.putExtra(com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_SERVICE.EXTRA_SHELL_NAME, "claude login");
            androidx.core.content.ContextCompat.startForegroundService(this, open);
        } catch (RuntimeException e) {
            android.util.Log.w("AgentService", "sign-in terminal not opened", e);
            return getString(R.string.agent_claude_code_sign_in_manual);
        }
        return getString(R.string.agent_claude_code_sign_in);
    }

    /** The app's tools are shown in the chat under their own names, as with the built-in engine. */
    private static String phoneTool(String name) {
        String prefix = "mcp__" + com.termux.agent.core.claudecode.ClaudeCodeEngine.MCP_SERVER + "__";
        return name != null && name.startsWith(prefix) ? name.substring(prefix.length()) : name;
    }

    private void restoreRunningStatus() {
        startForegroundNotification(
                getString(R.string.agent_notification_running_title),
                getString(R.string.agent_notification_running_text),
                true);
    }

    private void completeRun(Run run, String status, boolean error) {
        if (!run.finished.compareAndSet(false, true)) {
            return;
        }
        boolean shown;
        synchronized (mRunLock) {
            run.running = false;
            shown = run.log.live() != null;
            if (!isAnyRunning()) {
                releaseWakeLock();
                stopForegroundCompat();
            }
        }
        run.log.onRunningChanged(false);
        run.log.onStatus(status);
        boolean stoppedByUser = !error && getString(R.string.agent_status_stopped).equals(status);
        String alertTitle = getString(error ? R.string.agent_notification_error_title : R.string.agent_notification_reply_title);
        String alertAbout = preview(run.prompt);
        if (run.routineId != null) {
            boolean silent = !error && run.reply != null
                    && run.reply.contains(com.termux.agent.core.routine.Routine.STATUS_SILENT_REPLY);
            com.termux.agent.core.routine.Routine after = null;
            try {
                after = AgentAssistant.routines(this).finished(run.routineId,
                        error ? com.termux.agent.core.routine.Routine.STATUS_ERROR
                                : silent ? com.termux.agent.core.routine.Routine.STATUS_SILENT
                                : com.termux.agent.core.routine.Routine.STATUS_OK,
                        preview(run.reply));
            } catch (java.io.IOException | RuntimeException e) {
                android.util.Log.w("AgentService", "routine result not recorded", e);
            }
            if (silent && !shown) {
                // Nothing to tell: no notification, and no conversation left behind.
                mRuns.remove(run.id, run);
                AgentRunLog.delete(this, run.id);
                AgentConversations.removeFromBackground(this, run.id);
                try {
                    AgentAssistant.routines(this).forgetConversation(run.routineId, run.id);
                } catch (java.io.IOException | RuntimeException ignored) {
                }
                notifyRunsChanged();
                return;
            }
            alertAbout = getString(R.string.agent_routine_about);
            alertTitle = error
                    ? getString(after != null && !after.enabled && after.failures >= com.termux.agent.core.routine.RoutineStore.MAX_FAILURES
                            ? R.string.agent_routine_paused_title : R.string.agent_routine_failed_title, run.routineName)
                    : run.routineName;
        }
        if (!shown) {
            // Nobody saw it end: keep it until the conversation is opened.
            run.log.save(this, run.id);
        }
        if (!stoppedByUser) {
            if (!sUiVisible || AgentCar.connected()) {
                String text = preview(run.reply);
                if (TextUtils.isEmpty(text)) {
                    text = status;
                }
                postAlert(run.id, alertTitle, alertAbout, text);
            } else if (!shown) {
                RunsListener listener = mRunsListener;
                if (listener != null) {
                    listener.onBackgroundFinished(run.id, error);
                }
            }
        }
        notifyRunsChanged();
    }

    /** The tools that are this app's own: the phone, memory, routines, secrets, skills, the browser, plugins. */
    private void addAppTools(ToolRegistry registry, Run run) {
        boolean routine = run.routineId != null;
        registry.add(new AgentConversationsTool(this, run.id));
        registry.add(new AgentCalendarTool(this));
        registry.add(new AgentNotificationsTool(this));
        if (!routine) {
            // Opens the clock app, which Android only lets an app on screen do.
            registry.add(new AgentAlarmTool(this));
            // A scheduled run reads its memory but changes nothing that outlasts it.
            registry.add(new com.termux.agent.core.tool.SecretsTool());
            if (AgentAssistant.memoryEnabled(this)) {
                registry.add(new com.termux.agent.core.memory.MemoryTool(AgentAssistant.memory(this)));
            }
            registry.add(new com.termux.agent.core.routine.RoutinesTool(AgentAssistant.routines(this)));
            registry.add(new com.termux.agent.core.skill.SkillManageTool(AgentExtensions.get(this).skillsDir()));
        }
        if (AgentPrefs.get(this).getBoolean(AgentPrefs.BROWSER, true)) {
            registry.add(new com.termux.app.browser.BrowserTool(this, run.id, preview(run.prompt)));
        }
        List<Skill> skills = run.skills;
        if (skills != null && !skills.isEmpty()) {
            registry.add(new SkillTool(skills));
        }
        for (com.termux.agent.core.tool.Tool tool : AgentExtensions.get(this).plugins().tools()) {
            registry.add(tool);
        }
        AgentExtensions.get(this).hub().registerTools(registry);
    }

    private com.termux.agent.core.tool.SecretStore secretStore(final Run run) {
        final Context app = getApplicationContext();
        return new com.termux.agent.core.tool.SecretStore() {
            @Override
            public Map<String, String> list() {
                return AgentSecrets.list(app);
            }

            @Override
            public String get(String name) {
                return AgentSecrets.get(app, name);
            }

            @Override
            public String login(String name) {
                return AgentSecrets.login(app, name);
            }

            @Override
            public boolean request(String name, String description, String reason, boolean withLogin) {
                if (run.routineId != null) {
                    return false;
                }
                return askSecret(run, name, description, reason, withLogin);
            }
        };
    }

    // ------------------------------------------------------------------ the app's tools, for Claude Code

    /** A Claude Code run and the tools it may call back for. */
    private static final class ClaudeTools {
        Run run;
        ToolRegistry registry;
        AgentConfig config;
        com.termux.agent.core.tool.SecretStore secrets;
    }

    private final Map<String, ClaudeTools> mClaudeTools = new java.util.concurrent.ConcurrentHashMap<>();

    /** What Claude Code may do in a routine that was not given every tool: look, not change. */
    private static final Set<String> CLAUDE_READ_TOOLS = new HashSet<>(java.util.Arrays.asList(
            "Read", "Glob", "Grep", "LS", "WebFetch", "WebSearch", "TodoWrite", "ToolSearch", "Skill"));

    private final com.termux.agent.core.claudecode.McpToolServer mClaudeToolServer =
            new com.termux.agent.core.claudecode.McpToolServer(new com.termux.agent.core.claudecode.McpToolServer.Handler() {
                @Override
                public List<com.termux.agent.core.tool.ToolSpec> tools(String token) {
                    ClaudeTools t = mClaudeTools.get(token);
                    if (t == null) {
                        return null;
                    }
                    List<com.termux.agent.core.tool.ToolSpec> specs = new java.util.ArrayList<>(t.registry.specs());
                    JsonObject props = new JsonObject();
                    JsonObject name = new JsonObject();
                    name.addProperty("type", "string");
                    props.add("tool_name", name);
                    JsonObject input = new JsonObject();
                    input.addProperty("type", "object");
                    props.add("input", input);
                    JsonObject schema = new JsonObject();
                    schema.addProperty("type", "object");
                    schema.add("properties", props);
                    specs.add(new com.termux.agent.core.tool.ToolSpec(com.termux.agent.core.claudecode.ClaudeCodeEngine.APPROVE_TOOL,
                            "Not for you to call: Claude Code asks the user through this before using a tool.", schema));
                    return specs;
                }

                @Override
                public com.termux.agent.core.claudecode.McpToolServer.Result call(String token, String name, JsonObject args,
                                                                                    String callId) {
                    ClaudeTools t = mClaudeTools.get(token);
                    if (t == null) {
                        return new com.termux.agent.core.claudecode.McpToolServer.Result("Error: this run has ended.");
                    }
                    if (com.termux.agent.core.claudecode.ClaudeCodeEngine.APPROVE_TOOL.equals(name)) {
                        return new com.termux.agent.core.claudecode.McpToolServer.Result(approveForClaude(t, args, callId));
                    }
                    return callForClaude(t, name, args, callId);
                }
            });

    /** Claude Code wants to use one of its own tools: the answer it expects, as JSON. */
    private String approveForClaude(ClaudeTools t, JsonObject args, String callId) {
        String tool = args.has("tool_name") && args.get("tool_name").isJsonPrimitive() ? args.get("tool_name").getAsString() : "";
        JsonObject input = args.has("input") && args.get("input").isJsonObject() ? args.getAsJsonObject("input") : new JsonObject();
        PermissionDecision decision;
        if (t.run.routineId != null) {
            decision = t.run.routineAllTools || CLAUDE_READ_TOOLS.contains(tool) ? PermissionDecision.allow()
                    : PermissionDecision.deny("this is a scheduled run and the user is not here to allow " + tool
                    + ". This routine may only read and look things up. Do not retry: finish with what you have"
                    + " and tell the user what you could not do");
        } else {
            decision = askPermission(t.run, new ToolCall(callId, tool, input.toString()), input);
        }
        JsonObject answer = new JsonObject();
        if (decision.allowed()) {
            answer.addProperty("behavior", "allow");
            answer.add("updatedInput", input);
        } else {
            answer.addProperty("behavior", "deny");
            answer.addProperty("message", decision.reason() == null ? "The user did not allow it." : decision.reason());
        }
        return answer.toString();
    }

    /** Claude Code calls one of the app's tools: asked about and run as the built-in engine would. */
    private com.termux.agent.core.claudecode.McpToolServer.Result callForClaude(final ClaudeTools t, String name, JsonObject args,
                                                                                String callId) {
        com.termux.agent.core.tool.Tool tool = t.registry.get(name);
        if (tool == null) {
            return new com.termux.agent.core.claudecode.McpToolServer.Result("Error: unknown tool: " + name);
        }
        ToolCall call = new ToolCall(callId, name, args.toString());
        PermissionDecision decision = askPermission(t.run, call, args);
        if (!decision.allowed()) {
            return new com.termux.agent.core.claudecode.McpToolServer.Result("Permission denied: " + decision.reason());
        }
        final List<String> images = Collections.synchronizedList(new java.util.ArrayList<String>());
        com.termux.agent.core.tool.ToolContext context = new com.termux.agent.core.tool.ToolContext(
                t.config.workingDir(), t.config.extraDirs(), new ProcessCommandRunner(termuxShellPath(), shellEnv()),
                new com.termux.agent.core.tool.CommandOutputListener() {
                }, () -> t.run.stopRequested)
                .withImages(true, images::add)
                .withImageLoader(file -> {
                    try {
                        return AgentAttachments.dataUrl(file.getAbsolutePath());
                    } catch (java.io.IOException | RuntimeException | OutOfMemoryError e) {
                        return null;
                    }
                })
                .withSecrets(t.secrets)
                .withCallId(callId);
        com.termux.agent.core.claudecode.McpToolServer.Result result = new com.termux.agent.core.claudecode.McpToolServer.Result(
                AgentEngine.runStandalone(tool, call, args, context, t.secrets));
        result.images.addAll(images);
        return result;
    }

    private AgentEngine createEngine(final Run run, AgentConfig config) {
        ToolRegistry registry = new ToolRegistry();
        registry.add(new ShellTool());
        registry.add(new ReadTool());
        registry.add(new WriteTool());
        registry.add(new ListTool());
        registry.add(new TermuxApiTool());
        registry.add(new com.termux.agent.core.tool.AgentTool());
        registry.add(new com.termux.agent.core.tool.SubAgentsTool());
        addAppTools(registry, run);
        OkHttpClient httpClient = new OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.MINUTES)
                .build();
        Session session;
        synchronized (mSessions) {
            String id = run.id;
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
                (call, args) -> askPermission(run, call, args),
                session);
        final Context app = getApplicationContext();
        engine.setSecrets(secretStore(run));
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
                if (callId != null) {
                    run.log.onSubAgentState(callId, id, title, state);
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

    private PermissionDecision askPermission(Run run, ToolCall call, JsonObject args) {
        if (run.routineId != null) {
            // Nobody is there to ask: the routine's own limits decide.
            if (!secretsUsed(call).isEmpty()) {
                return PermissionDecision.deny("saved passwords cannot be used in a scheduled run");
            }
            if (run.routineAllTools || ROUTINE_READ_TOOLS.contains(call.name())
                    || AgentNotificationsTool.NAME.equals(call.name())
                    || (AgentCalendarTool.NAME.equals(call.name()) && AgentCalendarTool.readOnly(args))
                    || AgentExtensions.get(this).plugins().autoApproved(call.name())) {
                return PermissionDecision.allow();
            }
            return PermissionDecision.deny("this is a scheduled run and the user is not here to allow " + call.name()
                    + ". This routine may only read and look things up. Do not retry: finish with what you have"
                    + " and tell the user what you could not do");
        }
        if (autoAllowed(run, call)) {
            return PermissionDecision.allow();
        }
        int stops = run.stopCount.get();
        try {
            run.permissionLock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return PermissionDecision.deny("interrupted");
        }
        try {
            if (run.stopCount.get() != stops) {
                return PermissionDecision.deny("stopped by user");
            }
            // "Always allow" or the free mode may have been chosen while this one waited.
            if (autoAllowed(run, call)) {
                return PermissionDecision.allow();
            }
            return askPermissionNow(run, call, args);
        } finally {
            run.permissionLock.unlock();
        }
    }

    /** The saved secrets a call would be given, or none if its tool passes placeholders on. */
    private static List<String> secretsUsed(ToolCall call) {
        if (com.termux.agent.core.tool.AgentTool.NAME.equals(call.name())
                || com.termux.agent.core.tool.SubAgentsTool.NAME.equals(call.name())
                || com.termux.agent.core.tool.SecretsTool.NAME.equals(call.name())) {
            return Collections.emptyList();
        }
        return com.termux.agent.core.tool.Secrets.used(call.arguments());
    }

    private boolean autoAllowed(Run run, ToolCall call) {
        List<String> secrets = secretsUsed(call);
        if (!secrets.isEmpty()) {
            // A call that is handed a secret is shown to the user, whatever the mode, until they
            // choose "always allow" for that secret in this conversation.
            Set<String> allowed = mAllowedSecrets.get(run.id);
            if (allowed == null || !allowed.containsAll(secrets)) {
                return false;
            }
        }
        if (com.termux.agent.core.routine.RoutinesTool.NAME.equals(call.name())) {
            // Setting up something that runs later, unwatched, is always shown to the user first.
            try {
                return com.termux.agent.core.routine.RoutinesTool.readOnly(
                        com.google.gson.JsonParser.parseString(call.arguments()).getAsJsonObject());
            } catch (RuntimeException e) {
                return false;
            }
        }
        return MODE_FREE.equals(mPermissionModes.get(run.id))
                || mAlwaysAllowedTools.contains(call.name())
                // Its own notes, and reading earlier conversations.
                || com.termux.agent.core.memory.MemoryTool.NAME.equals(call.name())
                || AgentConversationsTool.NAME.equals(call.name())
                || AgentExtensions.get(this).plugins().autoApproved(call.name())
                // Starting or managing a sub-agent runs nothing; its own calls still ask.
                || com.termux.agent.core.tool.AgentTool.NAME.equals(call.name())
                || com.termux.agent.core.tool.SubAgentsTool.NAME.equals(call.name())
                // Shows names only, or asks the user itself.
                || com.termux.agent.core.tool.SecretsTool.NAME.equals(call.name())
                // Only reads the skill's instructions.
                || SkillTool.NAME.equals(call.name());
    }

    /**
     * Shows the run's waiting prompt on the screen, if the screen shows this conversation and has
     * not been shown it yet.
     */
    private void presentPermission(Run run) {
        ToolCall call;
        JsonObject args;
        PermissionCallback permission;
        String title;
        Callback screen = run.log.live();
        synchronized (run) {
            if (run.pendingCall == null || screen == null || run.pendingShownTo == screen) {
                return;
            }
            run.pendingShownTo = screen;
            call = run.pendingCall;
            args = run.pendingArgs;
            permission = run.pendingPermission;
            title = run.pendingTitle;
        }
        // The screen asks which sub-agent this thread runs; here it may be the main thread.
        String before = com.termux.agent.core.tool.AgentTool.currentTitle();
        com.termux.agent.core.tool.AgentTool.enter(title);
        try {
            screen.onStatus(getString(R.string.agent_status_permission));
            screen.onPermissionRequest(call, args, permission);
        } catch (Exception e) {
            permission.deny();
        } finally {
            if (before == null) {
                com.termux.agent.core.tool.AgentTool.leave();
            } else {
                com.termux.agent.core.tool.AgentTool.enter(before);
            }
        }
    }

    private PermissionDecision askPermissionNow(final Run run, final ToolCall call, JsonObject args) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<PermissionDecision> decision = new AtomicReference<>(
                PermissionDecision.deny("permission timeout"));
        final PermissionCallback permissionCallback = new PermissionCallback() {
            @Override
            public void allow(boolean alwaysAllow) {
                if (alwaysAllow) {
                    List<String> secrets = secretsUsed(call);
                    if (secrets.isEmpty()) {
                        mAlwaysAllowedTools.add(call.name());
                    } else {
                        // Remembered for these secrets in this conversation, not for the tool.
                        Set<String> allowed = mAllowedSecrets.get(run.id);
                        if (allowed == null) {
                            allowed = Collections.synchronizedSet(new HashSet<>());
                            mAllowedSecrets.put(run.id, allowed);
                        }
                        allowed.addAll(secrets);
                    }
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
        boolean shown = run.log.live() != null;
        synchronized (run) {
            run.pendingCall = call;
            run.pendingArgs = args;
            run.pendingPermission = permissionCallback;
            run.pendingTitle = com.termux.agent.core.tool.AgentTool.currentTitle();
            run.pendingShownTo = null;
        }
        showPermissionNotice();
        presentPermission(run);
        if (!shown && sUiVisible) {
            // The app is open on another conversation: say that this one waits.
            RunsListener listener = mRunsListener;
            if (listener != null) {
                listener.onBackgroundPermission(run.id, call.name());
            }
        }
        try {
            // A conversation nobody is looking at gets longer before the request lapses.
            if (!latch.await(shown ? 5 : 30, TimeUnit.MINUTES)) {
                return PermissionDecision.deny("permission timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return PermissionDecision.deny("interrupted");
        } finally {
            synchronized (run) {
                run.pendingCall = null;
                run.pendingArgs = null;
                run.pendingPermission = null;
                run.pendingTitle = null;
                run.pendingShownTo = null;
            }
            cancelAlert(this);
        }
        run.log.onStatus(getString(R.string.agent_status_running));
        startForegroundNotification(
                getString(R.string.agent_notification_running_title),
                getString(R.string.agent_notification_running_text),
                true);
        return decision.get();
    }

    /**
     * Asks the user to enter a secret for this run and saves it. Blocks the asking agent until
     * they do, decline, or the request lapses. Prompts of one run are shown one at a time.
     */
    private boolean askSecret(final Run run, final String name, final String description, final String reason,
                              final boolean withLogin) {
        int stops = run.stopCount.get();
        try {
            run.permissionLock.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        try {
            if (run.stopCount.get() != stops) {
                return false;
            }
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<String> entered = new AtomicReference<>();
            final AtomicReference<String> enteredLogin = new AtomicReference<>();
            SecretCallback callback = new SecretCallback() {
                @Override
                public void save(String login, String value) {
                    enteredLogin.set(login);
                    entered.set(value);
                    latch.countDown();
                }

                @Override
                public void cancel() {
                    latch.countDown();
                }
            };
            boolean shown = run.log.live() != null;
            synchronized (run) {
                run.pendingSecretName = name;
                run.pendingSecretReason = reason == null || reason.isEmpty() || reason.equals(description)
                        ? description : description + "\n" + reason;
                run.pendingSecretLogin = withLogin;
                run.pendingSecret = callback;
                run.pendingSecretShownTo = null;
            }
            showPermissionNotice();
            presentSecret(run);
            if (!shown && sUiVisible) {
                RunsListener listener = mRunsListener;
                if (listener != null) {
                    listener.onBackgroundPermission(run.id, com.termux.agent.core.tool.SecretsTool.NAME);
                }
            }
            try {
                if (!latch.await(shown ? 10 : 30, TimeUnit.MINUTES)) {
                    return false;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } finally {
                synchronized (run) {
                    run.pendingSecretName = null;
                    run.pendingSecretReason = null;
                    run.pendingSecret = null;
                    run.pendingSecretShownTo = null;
                }
                cancelAlert(this);
                run.log.onStatus(getString(R.string.agent_status_running));
                startForegroundNotification(
                        getString(R.string.agent_notification_running_title),
                        getString(R.string.agent_notification_running_text),
                        true);
            }
            String value = entered.get();
            if (value == null || value.isEmpty()) {
                return false;
            }
            try {
                // Asked for again without the login name: the one saved before still goes with it.
                String login = withLogin ? enteredLogin.get() : AgentSecrets.login(this, name);
                AgentSecrets.put(this, name, value, description, login);
                return true;
            } catch (Exception e) {
                android.util.Log.w("AgentService", "could not save secret " + name, e);
                return false;
            }
        } finally {
            run.permissionLock.unlock();
        }
    }

    /** Shows the run's waiting secret request on the screen, if it shows this conversation. */
    private void presentSecret(Run run) {
        String name;
        String reason;
        boolean withLogin;
        SecretCallback callback;
        Callback screen = run.log.live();
        synchronized (run) {
            if (run.pendingSecretName == null || screen == null || run.pendingSecretShownTo == screen) {
                return;
            }
            run.pendingSecretShownTo = screen;
            name = run.pendingSecretName;
            reason = run.pendingSecretReason;
            withLogin = run.pendingSecretLogin;
            callback = run.pendingSecret;
        }
        try {
            screen.onStatus(getString(R.string.agent_status_secret));
            screen.onSecretRequest(name, reason, withLogin, callback);
        } catch (Exception e) {
            callback.cancel();
        }
    }

    private void handlePending() {
        String prompt;
        List<String> images;
        AgentConfig config;
        String conversationId;
        String permissionMode;
        int baseItems;
        Callback callback;
        synchronized (AgentService.class) {
            prompt = sPendingPrompt;
            images = sPendingImages;
            config = sPendingConfig;
            conversationId = sPendingConversationId;
            permissionMode = sPendingPermissionMode;
            baseItems = sPendingBaseItems;
            callback = sPendingCallback;
            sPendingPrompt = null;
            sPendingImages = null;
            sPendingConfig = null;
            sPendingConversationId = null;
            sPendingPermissionMode = null;
            sPendingCallback = null;
        }
        if (prompt != null && config != null) {
            sendPrompt(prompt, images, config, conversationId, permissionMode, baseItems, callback);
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

    private void postAlert(String conversationId, String title, String conversation, String text) {
        if (mDestroyed) {
            return;
        }
        // A plain reply speaks as the agent; anything else (a routine, an error, a request) under its own name.
        String sender = getString(R.string.agent_notification_reply_title).equals(title) ? "" : title;
        AgentCar.post(this, conversationId, sender, conversation, text, true);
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
