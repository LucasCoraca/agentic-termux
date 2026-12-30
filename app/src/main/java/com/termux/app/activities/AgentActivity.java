package com.termux.app.activities;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.widget.FrameLayout;
import android.graphics.Typeface;
import android.os.Build;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.CheckBox;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.content.res.ResourcesCompat;
import androidx.core.view.GravityCompat;
import androidx.core.util.Consumer;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.window.java.layout.WindowInfoTrackerCallbackAdapter;
import androidx.window.layout.DisplayFeature;
import androidx.window.layout.FoldingFeature;
import androidx.window.layout.WindowInfoTracker;
import androidx.window.layout.WindowLayoutInfo;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.termux.R;
import com.termux.agent.core.config.AgentConfig;
import com.termux.agent.core.message.ToolCall;
import com.termux.app.AgentAttachments;
import com.termux.app.AgentContextWindows;
import com.termux.app.AgentConversationSearch;
import com.termux.app.openui.OpenUiSegments;
import com.termux.app.openui.OpenUiView;
import com.termux.app.AgentConversations;
import com.termux.app.AgentExtensions;
import com.termux.app.AgentPrefs;
import com.termux.app.AgentTts;
import com.termux.app.AgentStt;
import com.termux.app.AgentProviders;
import com.termux.app.AgentRunLog;
import com.termux.app.AgentService;
import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.shared.theme.NightMode;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import io.noties.markwon.AbstractMarkwonPlugin;
import io.noties.markwon.Markwon;
import io.noties.markwon.core.MarkwonTheme;
import io.noties.markwon.ext.tables.TablePlugin;

public final class AgentActivity extends AppCompatActivity {

    private static final String PREFS_NAME = AgentPrefs.NAME;
    private static final String PREF_BASE_URL = AgentPrefs.BASE_URL;
    private static final String PREF_API_KEY = AgentPrefs.API_KEY;
    private static final String PREF_MODEL = AgentPrefs.MODEL;
    private static final String PREF_CONTEXT_WINDOW = AgentPrefs.CONTEXT_WINDOW_OVERRIDE;
    private static final double COMPACT_THRESHOLD = AgentPrefs.COMPACT_THRESHOLD;
    private static final String DEFAULT_BASE_URL = AgentPrefs.DEFAULT_BASE_URL;
    private static final String DEFAULT_MODEL = AgentPrefs.DEFAULT_MODEL;
    private static final int MAX_PERSISTED_TOOL_CHARS = 8000;

    private EditText mPromptInput;
    private ImageButton mSendButton;
    private DrawerLayout mDrawerLayout;
    private ListView mDrawerList;
    private BaseAdapter mDrawerAdapter;
    /** Drawer rows: the conversations matching the search box (all of them when it is empty). */
    private final List<AgentConversationSearch.Result> mDrawerRows = new ArrayList<>();
    private EditText mDrawerSearch;
    private TextView mTitleView;
    private TextView mSubtitleView;
    private AgentContextRing mContextRing;
    private View mPermissionPanel;
    private TextView mPermissionTitle;
    private TextView mPermissionSummary;
    private AgentService.PermissionCallback mPendingPermission;
    private Typeface mMono;
    private TextView mCurrentThinkingLabel;
    /** When the reasoning being streamed started (elapsedRealtime), or 0 when not thinking. */
    private long mThinkingStartedAt;
    private int mDetectedWindow;

    // ---- Text to speech (on-device Kokoro) ----
    private AgentTts mTts;
    private AgentTts.SentenceFeeder mSpeechFeeder;
    private View mCurrentAssistantView;
    /** The message view whose speak button currently shows "stop". */
    private View mShownSpeakingView;
    private final AgentTts.Listener mTtsListener = this::onTtsStateChanged;
    private static final int REQUEST_MICROPHONE = 4101;
    private AgentStt mStt;
    private ImageButton mMicButton;
    private View mAttachScroll;
    private LinearLayout mAttachStrip;
    private TextView mAttachNote;
    /** Attached, not yet sent. */
    private final List<AgentAttachments.Attachment> mPendingAttachments = new ArrayList<>();
    private static final int REQUEST_ATTACH_PHOTOS = 4102;
    private static final int REQUEST_ATTACH_CAMERA = 4103;
    private static final int REQUEST_ATTACH_FILES = 4104;
    private static final int REQUEST_BROWSER_FILES = 4105;
    private static final String STATE_CAMERA_FILE = "agent_camera_file";
    private static final String FILE_AUTHORITY = "com.termux.agent.files";
    /** Thumbnails and vision checks: kept off mBackground, which can wait minutes on a model load. */
    private final ExecutorService mAttachExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "agent-attachments");
        t.setDaemon(true);
        return t;
    });
    private java.io.File mCameraFile;
    private AgentStt.State mShownSttState = AgentStt.State.IDLE;
    private final AgentStt.Listener mSttListener = new AgentStt.Listener() {
        @Override
        public void onSttStateChanged() {
            AgentActivity.this.onSttStateChanged();
        }

        @Override
        public void onSttText(String text) {
            insertDictation(text);
        }
    };
    /** Scales the mic button with the voice level while listening. */
    private final Runnable mMicLevel = new Runnable() {
        @Override
        public void run() {
            if (mStt == null || mMicButton == null || mStt.state() != AgentStt.State.LISTENING) {
                return;
            }
            float target = 1f + 0.28f * mStt.level();
            float current = mMicButton.getScaleX();
            float next = current + (target - current) * 0.5f;
            mMicButton.setScaleX(next);
            mMicButton.setScaleY(next);
            mMainHandler.postDelayed(this, 50);
        }
    };

    // ---- Adaptive layout (foldables, tablets, landscape) ----
    /** Width at which the conversations list becomes a permanent side pane. */
    private static final int WIDE_MIN_WIDTH_DP = 600;
    /** Below this height (phones in landscape) the pane stays a drawer. */
    private static final int WIDE_MIN_HEIGHT_DP = 480;
    /** Transcript and composer never get wider than this, for readable line lengths. */
    private static final int MAX_CONTENT_WIDTH_DP = 760;
    /** The side pane is about a third of the window, within these. */
    private static final int SIDE_PANE_MIN_WIDTH_DP = 232;
    private static final int SIDE_PANE_MAX_WIDTH_DP = 300;
    private View mDrawerPanel;
    private FrameLayout mSidePane;
    private View mSideDivider;
    private View mComposer;
    private boolean mWideLayout;
    private int mUserBubbleMaxWidth;
    /** A vertical, separating fold (book posture / dual screen), in window coordinates; null if none. */
    private Rect mVerticalHinge;
    private WindowInfoTrackerCallbackAdapter mWindowInfoTracker;
    private final Consumer<WindowLayoutInfo> mWindowLayoutListener = info -> {
        Rect hinge = null;
        for (DisplayFeature feature : info.getDisplayFeatures()) {
            if (feature instanceof FoldingFeature) {
                FoldingFeature fold = (FoldingFeature) feature;
                if (fold.getOrientation() == FoldingFeature.Orientation.VERTICAL && fold.isSeparating()) {
                    hinge = new Rect(fold.getBounds());
                }
            }
        }
        mVerticalHinge = hinge;
        applyAdaptiveLayout();
    };
    private final ExecutorService mBackground = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "agent-ui-background");
        t.setDaemon(true);
        return t;
    });
    private ImageButton mModeButton;
    private AgentChatScrollView mScrollView;
    private View mJumpToLatest;
    private LinearLayout mChatContainer;
    private TextView mStatusText;
    private Markwon mMarkwon;
    private TextView mCurrentAssistant;
    private TextView mCurrentThinking;
    private View mCurrentThinkingChevron;
    private View mCurrentThinkingBlock;
    private View mEmptyHint;
    private View mStatusDots;
    /** True while old messages are being rendered: they appear without the entry animation. */
    private boolean mRenderingHistory;
    /** What the send button shows: -1 not yet set, 0 nothing to send, 1 send, 2 stop. */
    private int mSendState = -1;
    private long mContextUsed = -1;
    private boolean mContextExact;
    private TextView mCompactionHeader;
    private TextView mCompactionBody;
    private AgentConversations.Item mCompactionItem;
    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final StringBuilder mCurrentAssistantText = new StringBuilder();
    private final StringBuilder mCurrentThinkingText = new StringBuilder();
    private final Map<String, View> mToolCards = new ConcurrentHashMap<>();
    /** Sub-agents at work, by the id of the agent call that started each: call id to agent id. */
    private final Map<String, String> mRunningSubAgents = new ConcurrentHashMap<>();
    private final Map<String, TextView> mToolStatusViews = new ConcurrentHashMap<>();
    private final Map<String, TextView> mToolCommandViews = new ConcurrentHashMap<>();
    private final Map<String, TextView> mToolDetailViews = new ConcurrentHashMap<>();
    private final Map<String, TextView> mToolOutputViews = new ConcurrentHashMap<>();
    private final Map<String, ScrollView> mToolOutputScrolls = new ConcurrentHashMap<>();
    private final Map<String, TextView> mToolResultViews = new ConcurrentHashMap<>();
    private final Map<String, StringBuilder> mToolOutputBuffers = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> mToolOutputDirty = new ConcurrentHashMap<>();
    private final Map<String, Runnable> mToolOutputFlushers = new ConcurrentHashMap<>();
    private final Map<String, AgentConversations.Item> mToolItems = new ConcurrentHashMap<>();
    private final List<AgentConversations.Conversation> mConversations = new ArrayList<>();
    private AgentConversations.Conversation mConversation;
    private AgentConversations.Item mCurrentAssistantItem;
    /** Whether the conversation on screen has a run going on; others may run unseen. */
    private volatile boolean mRunning;
    /** A run is being replayed to catch up with it: nothing of it is read aloud. */
    private boolean mReplaying;
    /** Another conversation is about to be shown. */
    private boolean mSwitching;

    /** Runs of conversations that are not on screen. */
    private final AgentService.RunsListener mRunsListener = new AgentService.RunsListener() {
        @Override
        public void onRunsChanged() {
            mMainHandler.post(() -> refreshDrawer());
        }

        @Override
        public void onBackgroundFinished(String conversationId, boolean error) {
            mMainHandler.post(() -> noticeOther(conversationId,
                    error ? R.string.agent_other_failed : R.string.agent_other_finished));
        }

        @Override
        public void onBackgroundPermission(String conversationId, String toolName) {
            mMainHandler.post(() -> noticeOther(conversationId, R.string.agent_other_permission));
        }
    };

    private void refreshDrawer() {
        if (mDrawerAdapter != null) {
            mDrawerAdapter.notifyDataSetChanged();
        }
    }

    /** Says what happened in a conversation that is not on screen. */
    private static final int REQUEST_PHONE_ACCESS = 0x5A11;
    private Runnable mPhoneAccessDone;
    /** A phone tool needs an Android permission: ask while the user is here to answer. */
    private final com.termux.app.AgentPhone.Asker mPhoneAsker = (permissions, done) -> mMainHandler.post(() -> {
        if (isFinishing() || isDestroyed() || mPhoneAccessDone != null) {
            done.run();
            return;
        }
        mPhoneAccessDone = done;
        androidx.core.app.ActivityCompat.requestPermissions(this, permissions, REQUEST_PHONE_ACCESS);
    });

    /** Conversations made or removed while this screen is open, by a routine's run. */
    private final AgentConversations.Owner mConversationOwner = new AgentConversations.Owner() {
        @Override
        public void add(AgentConversations.Conversation conversation) {
            mMainHandler.post(() -> {
                mConversations.add(0, conversation);
                AgentConversations.save(AgentActivity.this, mConversations);
                refreshDrawer();
            });
        }

        @Override
        public void remove(String id) {
            mMainHandler.post(() -> {
                if (mConversation != null && id.equals(mConversation.id)) {
                    return; // It is being read.
                }
                if (mConversations.removeIf(conversation -> conversation.id.equals(id))) {
                    AgentConversations.save(AgentActivity.this, mConversations);
                    refreshDrawer();
                }
            });
        }
    };

    private void noticeOther(String conversationId, int message) {
        refreshDrawer();
        for (AgentConversations.Conversation conversation : mConversations) {
            if (conversation.id.equals(conversationId)) {
                if (conversation != mConversation) {
                    Toast.makeText(this, getString(message, conversationTitle(conversation)), Toast.LENGTH_LONG).show();
                }
                return;
            }
        }
    }

    private final AgentService.Callback mServiceCallback = new AgentService.Callback() {
        @Override
        public void onRunningChanged(boolean running) {
            mMainHandler.post(() -> {
                mRunning = running;
                setRunningUi(running);
                if (!running) {
                    mRetrying = false;
                    stopRetryCountdown();
                    hidePermissionPanel();
                    dismissSecretDialog();
                    resetCurrentAssistant();
                    saveConversation();
                    // The run is in the saved conversation now: no need to replay it again.
                    AgentRunLog.delete(AgentActivity.this, mConversation.id);
                    AgentService service = AgentService.getInstance();
                    if (service != null) {
                        service.consumeRun(mConversation.id);
                    }
                    refreshDrawer();
                }
            });
        }

        @Override
        public void onStatus(String status) {
            setStatus(status);
        }

        @Override
        public void onUserMessage(String prompt) {
            mMainHandler.post(() -> {
                resetCurrentAssistant();
                AgentAttachments.Parsed parsed = AgentAttachments.parse(prompt);
                AgentConversations.Item item = new AgentConversations.Item();
                item.type = "user";
                item.content = parsed.text;
                item.attachments.addAll(parsed.paths);
                mConversation.items.add(item);
                addUserMessage(item);
                mScrollView.followBottom(); // Sending always brings the chat back to the latest.
            });
        }

        @Override
        public void onStep(int step) {
            mMainHandler.post(() -> {
                resetCurrentAssistant();
                resetLiveSpeed();
            });
        }

        @Override
        public void onGenerationStats(double tokensPerSecond, long outputTokens) {
            mMainHandler.post(() -> showExactSpeed(tokensPerSecond));
        }

        @Override
        public void onAssistantTextDelta(String delta) {
            appendAssistantDelta(delta);
        }

        @Override
        public void onReasoningDelta(String delta) {
            appendReasoningDelta(delta);
        }

        @Override
        public void onToolCallStart(String id, String name) {
            addToolCard(id, name);
        }

        @Override
        public void onToolCallArgsComplete(String id, String toolName, String args) {
            updateToolCard(id, toolName, args);
        }

        @Override
        public void onCommandOutput(String toolCallId, String toolName, String delta) {
            appendToolOutput(toolCallId, delta);
        }

        @Override
        public void onCommandErrorOutput(String toolCallId, String toolName, String delta) {
            appendToolOutput(toolCallId, delta);
        }

        @Override
        public void onToolResult(String toolCallId, String toolName, String result) {
            finishToolCard(toolCallId, toolName, result);
        }

        @Override
        public void onSubAgentState(String toolCallId, String agentId, String title, String state) {
            mMainHandler.post(() -> showSubAgentState(toolCallId, agentId, title, state));
        }

        @Override
        public void onToolImage(String toolCallId, String toolName, String path) {
            mMainHandler.post(() -> {
                AgentConversations.Item item = mToolItems.get(toolCallId);
                if (item != null) {
                    item.images.add(path);
                }
                addToolImage(mToolCards.get(toolCallId), path);
            });
        }

        @Override
        public void onRetry(int attempt, int maxAttempts, long delayMs, String reason) {
            mMainHandler.post(() -> {
                // The failed attempt's partial reply is streamed again by the retry.
                discardCurrentAssistant();
                resetLiveSpeed();
                mRetrying = true;
                startRetryCountdown(attempt, maxAttempts, delayMs);
            });
        }

        @Override
        public void onError(String message) {
            mMainHandler.post(() -> {
                mRetrying = false;
                stopRetryCountdown();
                addAssistantMessage(message, true);
                AgentConversations.Item item = new AgentConversations.Item();
                item.type = "assistant";
                item.content = message;
                mConversation.items.add(item);
            });
        }

        @Override
        public void onCleared() {
            mMainHandler.post(() -> {
                clearUi();
                mPromptInput.setText("");
                setStatus(getString(R.string.agent_status_idle));
            });
        }

        @Override
        public void onPermissionRequest(ToolCall call, JsonObject args, AgentService.PermissionCallback permissionCallback) {
            // Called on the asking agent's thread: a sub-agent's prompt says which one it is.
            showPermissionDialog(call, args, permissionCallback, com.termux.agent.core.tool.AgentTool.currentTitle());
        }

        @Override
        public void onSecretRequest(String name, String reason, boolean withLogin, AgentService.SecretCallback secretCallback) {
            mMainHandler.post(() -> showSecretRequest(name, reason, withLogin, secretCallback));
        }

        @Override
        public void onContextUsage(long usedTokens, long contextWindow, boolean exact) {
            mMainHandler.post(() -> {
                if (contextWindow > 0 && contextWindowOverride() <= 0) {
                    mDetectedWindow = (int) contextWindow;
                }
                mContextUsed = usedTokens;
                mContextExact = exact;
                updateContextIndicator();
            });
        }

        @Override
        public void onCompactionStart(boolean automatic) {
            mMainHandler.post(() -> startCompactionCard(automatic));
        }

        @Override
        public void onCompactionComplete(long tokensBefore, long tokensAfter, String summary) {
            mMainHandler.post(() -> finishCompactionCard(
                    getString(R.string.agent_compaction_done, formatTokens(tokensBefore), formatTokens(tokensAfter)),
                    summary, false));
        }

        @Override
        public void onCompactionFailed(String message) {
            mMainHandler.post(() -> finishCompactionCard(
                    getString(R.string.agent_compaction_failed, message), "", true));
        }
    };

    private com.termux.app.browser.BrowserPanel mBrowserPanel;
    /** The file browser, in place of the header and chat like the full-screen browser. */
    private com.termux.app.files.FilesPanel mFilesPanel;
    /** What a plugin shows, such as a 3D design, in place of the header and chat. */
    private com.termux.app.plugins.PluginViewPanel mViewPanel;
    private java.util.List<com.termux.app.plugins.PluginView> mPluginViews = java.util.Collections.emptyList();
    private boolean mPluginViewsKnown;
    private final java.util.List<Runnable> mViewOffers = new java.util.ArrayList<>();
    /** The one button in the chat that opens it: under the last tool call that has something to show. */
    private View mViewButton;
    private com.termux.app.browser.BrowserFloat mBrowserFloat;
    /** Which browser window is on screen now. */
    private com.termux.app.browser.AgentBrowser.Mode mBrowserShown = com.termux.app.browser.AgentBrowser.Mode.HIDDEN;
    private boolean mStarted;
    private final com.termux.app.browser.AgentBrowser.Listener mBrowserListener = this::syncBrowser;
    /** The page's file input waiting for the system picker the user opened. */
    private android.webkit.ValueCallback<android.net.Uri[]> mBrowserFileCallback;
    private final com.termux.app.browser.AgentBrowser.FileChooser mBrowserFileChooser = (callback, params) -> {
        if (mBrowserFileCallback != null) {
            mBrowserFileCallback.onReceiveValue(null);
        }
        mBrowserFileCallback = callback;
        try {
            Intent intent = params.createIntent();
            if (params.getMode() == android.webkit.WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            startActivityForResult(intent, REQUEST_BROWSER_FILES);
        } catch (RuntimeException e) {
            mBrowserFileCallback = null;
            callback.onReceiveValue(null);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        AppCompatActivityUtils.setNightMode(this, NightMode.getAppNightMode().getName(), true);
        setContentView(R.layout.activity_agent);

        mPromptInput = findViewById(R.id.agent_prompt_input);
        mSendButton = findViewById(R.id.agent_send_button);
        mModeButton = findViewById(R.id.agent_mode_button);
        mScrollView = findViewById(R.id.agent_scroll_view);
        mJumpToLatest = findViewById(R.id.agent_jump_to_latest);
        mJumpToLatest.setOnClickListener(v -> mScrollView.followBottom());
        mScrollView.setFollowListener(following -> AgentMotion.showFloating(mJumpToLatest, !following));
        mChatContainer = findViewById(R.id.agent_chat_container);
        mStatusText = findViewById(R.id.agent_status_text);
        mStatusDots = findViewById(R.id.agent_status_dots);
        mSpeedText = findViewById(R.id.agent_speed_text);
        mDrawerLayout = findViewById(R.id.agent_drawer_layout);
        mDrawerList = findViewById(R.id.agent_drawer_list);
        mTitleView = findViewById(R.id.agent_title);
        mSubtitleView = findViewById(R.id.agent_subtitle);
        mContextRing = findViewById(R.id.agent_context_ring);
        mPermissionPanel = findViewById(R.id.agent_permission_panel);
        mPermissionTitle = findViewById(R.id.agent_permission_title);
        mPermissionSummary = findViewById(R.id.agent_permission_summary);
        mDrawerPanel = findViewById(R.id.agent_drawer);
        mSidePane = findViewById(R.id.agent_side_pane);
        mSideDivider = findViewById(R.id.agent_side_divider);
        mComposer = findViewById(R.id.agent_composer);
        mTts = AgentTts.get(this);
        mStt = AgentStt.get(this);
        mMicButton = findViewById(R.id.agent_mic_button);
        mMicButton.setOnClickListener(v -> toggleDictation());
        mAttachScroll = findViewById(R.id.agent_attach_scroll);
        mAttachStrip = findViewById(R.id.agent_attach_strip);
        mAttachNote = findViewById(R.id.agent_attach_note);
        findViewById(R.id.agent_attach_button).setOnClickListener(v -> showAttachMenu());
        if (savedInstanceState != null && savedInstanceState.getString(STATE_CAMERA_FILE) != null) {
            mCameraFile = new java.io.File(savedInstanceState.getString(STATE_CAMERA_FILE));
        }
        mMono = ResourcesCompat.getFont(this, R.font.agent_openmono);
        mPermissionSummary.setTypeface(mMono);
        setWeight(mTitleView, 530);
        setWeight(mSubtitleView, 530);
        setWeight(mPermissionTitle, 530);
        setWeight(findViewById(R.id.agent_drawer_new_label), 530);

        mEmptyHint = buildEmptyHint();
        mChatContainer.addView(mEmptyHint);
        mMarkwon = buildMarkwon();

        findViewById(R.id.agent_drawer_button).setOnClickListener(v -> openDrawer());
        findViewById(R.id.agent_browser_button).setOnClickListener(v -> toggleBrowser());
        findViewById(R.id.agent_files_button).setOnClickListener(v -> {
            if (mFilesPanel != null && mFilesPanel.getVisibility() == View.VISIBLE) {
                hideFiles();
            } else {
                showFiles(null, 0);
            }
        });
        findViewById(R.id.agent_menu_button).setOnClickListener(this::showOverflowMenu);
        findViewById(R.id.agent_menu_button).setOnLongClickListener(v -> {
            showContextDialog();
            return true;
        });
        mSubtitleView.setOnClickListener(v -> showModelPicker());
        findViewById(R.id.agent_title_block).setOnClickListener(v -> showModelPicker());
        mSendButton.setOnClickListener(v -> {
            String text = mPromptInput.getText().toString().trim();
            if (!mRunning) {
                send(text);
            } else if (text.isEmpty()) {
                stop();
            } else {
                steer(text); // A message for the agent while it works.
            }
        });
        mPromptInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                updateSendButton();
            }
        });
        mModeButton.setOnClickListener(v -> toggleMode());
        mPermissionSummary.setOnClickListener(v -> mPermissionSummary.setMaxLines(
                mPermissionSummary.getMaxLines() == 2 ? Integer.MAX_VALUE : 2));
        setupDrawer();
        setRunningUi(false);
        loadConversations();
        AgentService.setRunsListener(mRunsListener);
        AgentConversations.setOwner(mConversationOwner);
        // Alarms do not survive the app being force-stopped: plan the routines again.
        mBackground.execute(() -> com.termux.app.AgentAssistant.schedule(getApplicationContext()));
        prepareRunReplay();
        renderConversation(mConversation);
        updateModeButton();
        updateHeader();
        attachToService();
        refreshContextFromService();
        openConversationFromIntent(getIntent());
        applyAdaptiveLayout();
        // Re-apply once the first layout pass knows the real window size.
        mDrawerLayout.post(this::applyAdaptiveLayout);
    }

    @Override
    protected void onStart() {
        super.onStart();
        AgentMotion.resumeShimmers();
        AgentService.setUiVisible(this, true);
        mStarted = true;
        loadPluginViews();
        if (viewShown()) {
            mViewPanel.setActive(true);
        }
        com.termux.app.browser.AgentBrowser.get(this).addListener(mBrowserListener);
        com.termux.app.browser.AgentBrowser.get(this).setFileChooser(mBrowserFileChooser);
        syncBrowser();
        mTts.addListener(mTtsListener);
        mStt.addListener(mSttListener);
        onSttStateChanged();
        try {
            mWindowInfoTracker = new WindowInfoTrackerCallbackAdapter(WindowInfoTracker.getOrCreate(this));
            mWindowInfoTracker.addWindowLayoutInfoListener(this, ContextCompat.getMainExecutor(this), mWindowLayoutListener);
        } catch (Throwable ignored) {
            // Devices without window extensions: width breakpoints alone still apply.
            mWindowInfoTracker = null;
        }
    }

    @Override
    protected void onStop() {
        AgentMotion.pauseShimmers();
        AgentService.setUiVisible(this, false);
        mStarted = false;
        if (viewShown()) {
            mViewPanel.setActive(false);
        }
        com.termux.app.browser.AgentBrowser.get(this).removeListener(mBrowserListener);
        com.termux.app.browser.AgentBrowser.get(this).clearFileChooser(mBrowserFileChooser);
        // The page keeps running off screen while the app is away.
        syncBrowser();
        mTts.removeListener(mTtsListener);
        mStt.removeListener(mSttListener);
        // Never keep the microphone open in the background; what was said is still transcribed.
        mStt.stop();
        if (mWindowInfoTracker != null) {
            mWindowInfoTracker.removeWindowLayoutInfoListener(mWindowLayoutListener);
            mWindowInfoTracker = null;
        }
        super.onStop();
    }

    /** Folding/unfolding and rotation do not recreate this activity (see configChanges). */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyAdaptiveLayout();
        mDrawerLayout.post(this::applyAdaptiveLayout);
    }

    /**
     * Phone: conversations in a modal drawer. Unfolded/tablet: a permanent side pane of about a
     * third of the window; only a device with a gap between two screens gives it a whole half. The transcript and
     * composer are centred with a maximum width so lines stay readable on wide screens.
     */
    private void applyAdaptiveLayout() {
        if (mDrawerLayout == null || mDrawerPanel == null) {
            return;
        }
        int windowWidth = mDrawerLayout.getWidth();
        if (windowWidth <= 0) {
            windowWidth = Math.round(getResources().getConfiguration().screenWidthDp
                    * getResources().getDisplayMetrics().density);
        }
        Configuration config = getResources().getConfiguration();
        Rect hinge = mVerticalHinge;
        int[] origin = new int[2];
        mDrawerLayout.getLocationInWindow(origin);
        if (hinge != null) {
            hinge = new Rect(hinge);
            hinge.offset(-origin[0], 0);
            if (hinge.left <= dp(200) || hinge.right >= windowWidth - dp(200)) {
                hinge = null; // Not a usable split for this window (e.g. multi-window).
            }
        }
        boolean wide = hinge != null
                || (config.screenWidthDp >= WIDE_MIN_WIDTH_DP && config.screenHeightDp >= WIDE_MIN_HEIGHT_DP);

        int paneWidth;
        int dividerWidth;
        if (hinge != null && hinge.width() > 0) {
            // Two screens with a gap between them: nothing can sit across it.
            paneWidth = hinge.left;
            dividerWidth = hinge.width();
        } else {
            // One screen, folding or not: the list takes about a third, never half.
            paneWidth = Math.max(dp(SIDE_PANE_MIN_WIDTH_DP),
                    Math.min(dp(SIDE_PANE_MAX_WIDTH_DP), Math.round(windowWidth * 0.3f)));
            dividerWidth = Math.max(1, dp(1) / 2);
        }

        if (wide != mWideLayout || (wide && mDrawerPanel.getParent() != mSidePane)
                || (!wide && mDrawerPanel.getParent() != mDrawerLayout)) {
            moveConversationList(wide);
        }
        mWideLayout = wide;
        if (wide) {
            ViewGroup.LayoutParams lp = mSidePane.getLayoutParams();
            if (lp.width != paneWidth) {
                lp.width = paneWidth;
                mSidePane.setLayoutParams(lp);
            }
            ViewGroup.LayoutParams dl = mSideDivider.getLayoutParams();
            if (dl.width != dividerWidth) {
                dl.width = dividerWidth;
                mSideDivider.setLayoutParams(dl);
            }
            // A real hinge gap is left empty; a flat screen gets a hairline.
            mSideDivider.setBackgroundColor(hinge != null && hinge.width() > 0
                    ? ContextCompat.getColor(this, R.color.agent_background)
                    : ContextCompat.getColor(this, R.color.agent_border));
        }

        int mainWidth = windowWidth - (wide ? paneWidth + dividerWidth : 0);
        int extra = Math.max(0, (mainWidth - dp(MAX_CONTENT_WIDTH_DP)) / 2);
        mChatContainer.setPadding(extra, 0, extra, 0);
        // The status row (status + tokens/s) gets the side padding; centered on wide screens.
        ((View) mStatusText.getParent()).setPadding(dp(20) + extra, dp(28), dp(20) + extra, dp(6));
        LinearLayout.LayoutParams composerLp = (LinearLayout.LayoutParams) mComposer.getLayoutParams();
        int side = dp(16) + extra;
        if (composerLp.leftMargin != side || composerLp.rightMargin != side) {
            composerLp.setMargins(side, composerLp.topMargin, side, composerLp.bottomMargin);
            composerLp.setMarginStart(side);
            composerLp.setMarginEnd(side);
            mComposer.setLayoutParams(composerLp);
        }

        int bubbleMax = Math.round(Math.min(mainWidth, dp(MAX_CONTENT_WIDTH_DP)) * 0.82f);
        if (bubbleMax > 0 && bubbleMax != mUserBubbleMaxWidth) {
            mUserBubbleMaxWidth = bubbleMax;
            for (int i = 0; i < mChatContainer.getChildCount(); i++) {
                View child = mChatContainer.getChildAt(i);
                if (child.getTag(R.id.agent_user_bubble_tag) != null) {
                    TextView bubble = child instanceof TextView ? (TextView) child
                            : child.findViewById(R.id.agent_message_text);
                    if (bubble != null) {
                        bubble.setMaxWidth(bubbleMax);
                    }
                }
            }
        }
    }

    private void moveConversationList(boolean wide) {
        ViewGroup parent = (ViewGroup) mDrawerPanel.getParent();
        if (parent == mDrawerLayout) {
            mDrawerLayout.closeDrawer(GravityCompat.START, false);
        }
        if (parent != null) {
            parent.removeView(mDrawerPanel);
        }
        // A closed DrawerLayout marks its drawer INVISIBLE on every layout pass; undo that here or
        // the side pane comes back empty after a narrow phase (cover screen, app switcher, ...).
        mDrawerPanel.setVisibility(View.VISIBLE);
        mDrawerPanel.setTranslationX(0f);
        if (wide) {
            mSidePane.addView(mDrawerPanel, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            mSidePane.setVisibility(View.VISIBLE);
            mSideDivider.setVisibility(View.VISIBLE);
            mDrawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED);
        } else {
            DrawerLayout.LayoutParams lp = new DrawerLayout.LayoutParams(dp(280), DrawerLayout.LayoutParams.MATCH_PARENT);
            lp.gravity = GravityCompat.START;
            mDrawerLayout.addView(mDrawerPanel, lp);
            mSidePane.setVisibility(View.GONE);
            mSideDivider.setVisibility(View.GONE);
            mDrawerLayout.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED);
        }
        findViewById(R.id.agent_drawer_button).setVisibility(wide ? View.GONE : View.VISIBLE);
        if (mDrawerAdapter != null) {
            mDrawerAdapter.notifyDataSetChanged();
        }
    }

    @Override
    protected void onPause() {
        com.termux.app.AgentPhone.clearAsker(mPhoneAsker);
        super.onPause();
        saveConversation();
    }

    @Override
    protected void onDestroy() {
        if (mViewPanel != null) {
            mViewPanel.end();
        }
        mBackground.shutdownNow();
        mAttachExecutor.shutdownNow();
        AgentService.clearRunsListener(mRunsListener);
        AgentConversations.clearOwner(mConversationOwner);
        dismissSecretDialog();
        AgentService service = AgentService.getInstance();
        if (service != null) {
            service.detach(mServiceCallback); // Runs go on; a later screen catches up with them.
        }
        super.onDestroy();
    }

    @Override
    public boolean onSupportNavigateUp() {
        onBackPressed();
        return true;
    }

    /**
     * The conversation on screen may have a run this screen has not followed to its end: one going
     * on, or one that finished while another conversation (or nothing) was shown. Such a run is
     * replayed from its start, so the conversation is first cut back to what it was then. Call
     * before rendering the conversation; {@link #attachToService} then replays the run.
     */
    private void prepareRunReplay() {
        AgentService service = AgentService.getInstance();
        if (service != null) {
            service.detach(mServiceCallback);
        }
        int base = service == null ? -1 : service.runBaseItems(mConversation.id);
        if (base < 0) {
            AgentRunLog saved = AgentRunLog.load(this, mConversation.id);
            base = saved == null ? -1 : saved.baseItems();
        }
        if (base >= 0 && mConversation.items.size() > base) {
            mConversation.items.subList(base, mConversation.items.size()).clear();
        }
    }

    /** Follows the run of the conversation on screen, first catching up with what it did unseen. */
    private void attachToService() {
        final String id = mConversation.id;
        AgentService service = AgentService.getInstance();
        mRunning = false;
        setRunningUi(false);
        mReplaying = true;
        if (service != null && service.runBaseItems(id) >= 0) {
            service.setPermissionMode(id, mConversation.permissionMode);
            service.attach(id, mServiceCallback);
        } else {
            if (service != null) {
                service.setPermissionMode(id, mConversation.permissionMode);
                service.attach(id, mServiceCallback);
            }
            // A run that ended after the app was closed: shown now, and saved when it has been.
            AgentRunLog saved = AgentRunLog.load(this, id);
            if (saved != null) {
                saved.replay(mServiceCallback);
            }
        }
        // What was replayed is applied by now (it was posted before this).
        mMainHandler.post(() -> mReplaying = false);
    }

    /**
     * Sends the running agent a message. It reads it before its next step, and the chat shows it
     * at that point.
     */
    private void steer(String text) {
        AgentService service = AgentService.getInstance();
        if (service != null && service.steer(mConversation.id, text)) {
            mPromptInput.setText("");
            setStatus(getString(R.string.agent_status_steered));
        } else {
            setStatus(getString(R.string.agent_status_running));
        }
    }

    private void showSettingsDialog() {
        startActivity(new android.content.Intent(this, AgentSettingsActivity.class));
    }

    @Override
    protected void onResume() {
        super.onResume();
        com.termux.app.AgentPhone.setAsker(mPhoneAsker);
        // Settings may have changed the server, model or context window.
        detectContextWindowAsync();
        refreshAttachStrip();
    }

    private void send(String prompt) {
        if (mRunning) return;
        if (!AgentService.COMPACT_COMMAND.equalsIgnoreCase(prompt == null ? "" : prompt.trim())) {
            mTts.stop();
        }
        if (TextUtils.isEmpty(prompt) && mPendingAttachments.isEmpty()) {
            setStatus(getString(R.string.agent_status_enter_prompt));
            return;
        }
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String baseUrl = prefs.getString(PREF_BASE_URL, DEFAULT_BASE_URL);
        String apiKey = prefs.getString(PREF_API_KEY, "");
        String model = prefs.getString(PREF_MODEL, DEFAULT_MODEL);
        if (TextUtils.isEmpty(baseUrl) || TextUtils.isEmpty(model)) {
            setStatus(getString(R.string.agent_status_config_required));
            showSettingsDialog();
            return;
        }

        String workDir = AgentPrefs.workDir(this, mConversation.workDir);
        boolean compacting = AgentService.COMPACT_COMMAND.equalsIgnoreCase(prompt == null ? "" : prompt.trim());
        if (!compacting && !new java.io.File(workDir).isDirectory()) {
            setStatus(getString(R.string.agent_workdir_missing, AgentPrefs.displayPath(this, workDir)));
            showWorkDirPicker();
            return;
        }
        List<String> extraDirs = new ArrayList<>();
        extraDirs.add(AgentAttachments.dir().getAbsolutePath());
        for (java.io.File root : AgentExtensions.get(this).skillRoots()) {
            extraDirs.add(root.getAbsolutePath());
        }

        JsonObject extraBody = AgentProviders.reasoningBody(this, AgentProviders.active(this), model);
        AgentConfig config = AgentConfig.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .model(model)
                .systemPrompt(AgentPrefs.systemPrompt(this))
                .workingDir(workDir)
                .extraDirs(extraDirs)
                .extraBody(extraBody)
                .contextWindow(contextWindow())  // 0 = unknown: the service detects it
                // A threshold above 100% never triggers; overflow errors still compact.
                .compactThreshold(prefs.getBoolean(AgentPrefs.AUTO_COMPACT, true) ? COMPACT_THRESHOLD : 2.0)
                .build();

        mRunning = true;
        setRunningUi(true);
        if (mEmptyHint != null) {
            mEmptyHint.setVisibility(View.GONE); // The first message is on its way.
        }
        resetCurrentAssistant();
        hideSpeed();
        List<String> images = new ArrayList<>();
        for (AgentAttachments.Attachment a : mPendingAttachments) {
            if (a.isImage()) {
                images.add(a.path);
            }
        }
        prompt = AgentAttachments.withBlock(prompt, mPendingAttachments);
        mPendingAttachments.clear();
        refreshAttachStrip();
        mPromptInput.setText("");
        setStatus(getString(R.string.agent_status_running));
        closeDrawer();
        if (autoReadEnabled()) {
            mTts.prepare(); // Load the voice while the model thinks, so reading starts at once.
        }
        AgentService.start(this, prompt, images, config, mConversation.id, mConversation.permissionMode,
                mConversation.items.size(), mServiceCallback);
    }

    private void toggleMode() {
        if (mRunning) {
            setStatus(getString(R.string.agent_status_running));
            return;
        }
        mConversation.permissionMode = AgentConversations.Conversation.MODE_ASK.equals(mConversation.permissionMode)
                ? AgentConversations.Conversation.MODE_FREE
                : AgentConversations.Conversation.MODE_ASK;
        updateModeButton();
        AgentService service = AgentService.getInstance();
        if (service != null) {
            service.setPermissionMode(mConversation.id, mConversation.permissionMode);
        }
        saveConversation();
        setStatus(AgentConversations.Conversation.MODE_FREE.equals(mConversation.permissionMode)
                ? getString(R.string.agent_status_mode_free)
                : getString(R.string.agent_status_mode_ask));
    }

    private void updateModeButton() {
        boolean free = AgentConversations.Conversation.MODE_FREE.equals(mConversation.permissionMode);
        mModeButton.setImageResource(free ? R.drawable.ic_oc_unlock : R.drawable.ic_oc_lock);
        mModeButton.setImageTintList(ContextCompat.getColorStateList(this,
                free ? R.color.agent_warning : R.color.agent_text_secondary));
        mModeButton.setContentDescription(free
                ? getString(R.string.agent_mode_free_desc)
                : getString(R.string.agent_mode_ask_desc));
    }

    private void stop() {
        mTts.stop();
        mSpeechFeeder = null;
        AgentService service = AgentService.getInstance();
        if (service != null) {
            service.stop(mConversation.id); // Drops prompts still queued (sub-agents running together)...
        }
        if (mPendingPermission != null) {
            answerPermission(false, false); // ...and refuses the one on screen, so nothing waits on it.
        }
    }

    private void clearConversation() {
        if (mRunning) return;
        mConversation.items.clear();
        mConversation.title = "";
        resetCurrentAssistant();
        clearUi();
        AgentService service = AgentService.getInstance();
        if (service != null) {
            service.clearConversation(mConversation.id);
        }
        saveConversation();
        mPromptInput.setText("");
        setStatus(getString(R.string.agent_status_idle));
    }

    private void openDrawer() {
        if (mWideLayout) {
            return;
        }
        if (mDrawerAdapter != null) {
            mDrawerAdapter.notifyDataSetChanged();
        }
        mDrawerLayout.openDrawer(GravityCompat.START);
    }

    private void closeDrawer() {
        if (mDrawerSearch != null && mDrawerSearch.hasFocus()) {
            hideKeyboard(mDrawerSearch);
        }
        if (mDrawerLayout != null && !mWideLayout) {
            mDrawerLayout.closeDrawer(GravityCompat.START);
        }
    }

    @Override
    public void onBackPressed() {
        if (mDrawerLayout != null && !mWideLayout && mDrawerLayout.isDrawerOpen(GravityCompat.START)) {
            closeDrawer();
            return;
        }
        if (viewShown()) {
            if (!mViewPanel.back()) {
                hideView();
            }
            return;
        }
        if (mFilesPanel != null && mFilesPanel.getVisibility() == View.VISIBLE) {
            if (!mFilesPanel.back()) {
                hideFiles();
            }
            return;
        }
        if (mBrowserShown == com.termux.app.browser.AgentBrowser.Mode.FULL) {
            if (!com.termux.app.browser.AgentBrowser.get(this).userBack()) {
                setBrowserMode(com.termux.app.browser.AgentBrowser.Mode.HIDDEN);
            }
            return;
        }
        super.onBackPressed();
    }

    private void hideKeyboard(View view) {
        android.view.inputmethod.InputMethodManager imm =
                (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
        }
        view.clearFocus();
    }

    private void setupDrawer() {
        mDrawerSearch = findViewById(R.id.agent_drawer_search);
        View drawerEmpty = findViewById(R.id.agent_drawer_empty);
        mDrawerAdapter = new BaseAdapter() {
            @Override
            public void notifyDataSetChanged() {
                // Every change to the list (new, deleted, renamed, updated) re-runs the search.
                String query = mDrawerSearch == null ? "" : mDrawerSearch.getText().toString();
                mDrawerRows.clear();
                mDrawerRows.addAll(AgentConversationSearch.search(mConversations, query));
                drawerEmpty.setVisibility(mDrawerRows.isEmpty() && !query.trim().isEmpty() ? View.VISIBLE : View.GONE);
                super.notifyDataSetChanged();
            }

            @Override
            public int getCount() {
                return mDrawerRows.size();
            }

            @Override
            public Object getItem(int position) {
                return mDrawerRows.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View row = convertView != null ? convertView
                        : getLayoutInflater().inflate(R.layout.item_agent_drawer_row, parent, false);
                AgentConversationSearch.Result result = mDrawerRows.get(position);
                AgentConversations.Conversation conversation = result.conversation;
                boolean selected = mConversation != null && conversation.id.equals(mConversation.id);
                TextView snippet = row.findViewById(R.id.agent_drawer_row_snippet);
                if (result.snippet == null) {
                    snippet.setVisibility(View.GONE);
                } else {
                    android.text.SpannableString text = new android.text.SpannableString(result.snippet);
                    if (result.matchEnd > result.matchStart) {
                        text.setSpan(new android.text.style.ForegroundColorSpan(ContextCompat.getColor(AgentActivity.this, R.color.agent_text)),
                                result.matchStart, result.matchEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                        text.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD),
                                result.matchStart, result.matchEnd, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    }
                    snippet.setText(text);
                    snippet.setVisibility(View.VISIBLE);
                }
                TextView title = row.findViewById(R.id.agent_drawer_row_title);
                title.setText(conversationTitle(conversation));
                setWeight(title, selected ? 530 : 440);
                title.setAlpha(selected ? 1f : 0.86f);
                AgentService service = AgentService.getInstance();
                boolean waiting = service != null && service.isWaitingForPermission(conversation.id);
                boolean running = service != null && service.isRunning(conversation.id);
                TextView time = row.findViewById(R.id.agent_drawer_row_time);
                time.setText(waiting ? getString(R.string.agent_drawer_waiting)
                        : running ? getString(R.string.agent_drawer_running) : relativeTime(conversation.updatedAt));
                time.setTextColor(ContextCompat.getColor(AgentActivity.this,
                        waiting ? R.color.agent_warning : R.color.agent_text_tertiary));
                row.findViewById(R.id.agent_drawer_row_mode).setVisibility(
                        AgentConversations.Conversation.MODE_FREE.equals(conversation.permissionMode)
                                ? View.VISIBLE : View.GONE);
                row.setBackgroundResource(selected ? R.drawable.agent_bg_row_selected : R.drawable.agent_bg_row);
                return row;
            }
        };
        mDrawerList.setAdapter(mDrawerAdapter);
        mDrawerAdapter.notifyDataSetChanged();
        mDrawerSearch.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
                mDrawerAdapter.notifyDataSetChanged();
                mDrawerList.setSelection(0);
            }
        });
        mDrawerSearch.setOnEditorActionListener((v, actionId, event) -> {
            hideKeyboard(v);
            return true;
        });
        mDrawerList.setOnItemClickListener((parent, view, position, id) -> {
            switchConversation(mDrawerRows.get(position).conversation.id);
            closeDrawer();
        });
        mDrawerList.setOnItemLongClickListener((parent, view, position, id) -> {
            AgentConversations.Conversation conversation = mDrawerRows.get(position).conversation;
            new AlertDialog.Builder(this)
                    .setTitle(R.string.agent_delete_conversation_title)
                    .setMessage(conversationTitle(conversation))
                    .setPositiveButton(R.string.agent_delete, (d, w) -> {
                        deleteConversation(conversation.id);
                        mDrawerAdapter.notifyDataSetChanged();
                    })
                    .setNegativeButton(R.string.agent_settings_cancel, null)
                    .show();
            return true;
        });
        findViewById(R.id.agent_drawer_new).setOnClickListener(v -> {
            newConversation();
            closeDrawer();
        });
        mDrawerLayout.addDrawerListener(new DrawerLayout.SimpleDrawerListener() {
            @Override
            public void onDrawerOpened(View drawerView) {
                mDrawerAdapter.notifyDataSetChanged();
            }
        });
    }

    private void showOverflowMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        long used = Math.max(0, mContextUsed);
        int window = contextWindow();
        String usage = window > 0
                ? Math.round(used * 100.0 / window) + "% · " + formatTokens(used) + " / " + formatTokens(window)
                : formatTokens(used) + " tokens";
        menu.getMenu().add(0, 1, 0, getString(R.string.agent_menu_context, usage));
        menu.getMenu().add(0, 2, 1, R.string.agent_new_conversation);
        menu.getMenu().add(0, 3, 2, R.string.agent_menu_compact).setEnabled(!mRunning && used > 0);
        menu.getMenu().add(0, 4, 3, R.string.agent_menu_clear).setEnabled(!mRunning);
        menu.getMenu().add(0, 9, 4, getString(R.string.agent_menu_effort,
                AgentEffortDialog.label(this, AgentProviders.effort(this, AgentProviders.active(this))).split(" · ")[0]));
        menu.getMenu().add(0, 10, 4, getString(R.string.agent_menu_workdir,
                AgentPrefs.displayPath(this, AgentPrefs.workDir(this, mConversation.workDir))));
        menu.getMenu().add(0, 11, 4, R.string.agent_browser);
        for (int i = 0; i < mPluginViews.size(); i++) {
            menu.getMenu().add(0, 100 + i, 4, mPluginViews.get(i).title);
        }
        menu.getMenu().add(0, 7, 4, R.string.agent_menu_read_aloud).setCheckable(true).setChecked(autoReadEnabled());
        if (mTts.isSpeaking()) {
            menu.getMenu().add(0, 8, 4, R.string.agent_menu_stop_speaking);
        }
        menu.getMenu().add(0, 12, 4, R.string.agent_plugins_title);
        menu.getMenu().add(0, 5, 4, R.string.agent_settings);
        menu.getMenu().add(0, 6, 5, R.string.agent_menu_terminal);
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    showContextDialog();
                    return true;
                case 2:
                    newConversation();
                    return true;
                case 3:
                    send(AgentService.COMPACT_COMMAND);
                    return true;
                case 4:
                    clearConversation();
                    return true;
                case 12:
                    startActivity(new android.content.Intent(this, AgentPluginsActivity.class));
                    return true;
                case 5:
                    showSettingsDialog();
                    return true;
                case 6:
                    finish();
                    return true;
                case 7: {
                    boolean enable = !autoReadEnabled();
                    getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putBoolean(AgentPrefs.TTS_AUTO_READ, enable).apply();
                    if (enable && !mTts.isReady()) {
                        setStatus(getString(R.string.agent_tts_not_ready));
                    } else if (!enable) {
                        mTts.stop();
                        mSpeechFeeder = null;
                    }
                    return true;
                }
                case 8:
                    mTts.stop();
                    mSpeechFeeder = null;
                    return true;
                case 9:
                    AgentEffortDialog.show(this, this::updateHeader);
                    return true;
                case 10:
                    showWorkDirPicker();
                    return true;
                case 11:
                    setBrowserMode(com.termux.app.browser.AgentBrowser.Mode.FULL);
                    return true;
                default:
                    if (item.getItemId() >= 100 && item.getItemId() - 100 < mPluginViews.size()) {
                        showView(mPluginViews.get(item.getItemId() - 100), "");
                        return true;
                    }
                    return false;
            }
        });
        menu.show();
    }

    /** Lets the user pick this conversation's working directory; also the default for new ones. */
    private void showWorkDirPicker() {
        AgentDirPicker.show(this, AgentPrefs.workDir(this, mConversation.workDir), path -> {
            mConversation.workDir = path;
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit().putString(AgentPrefs.LAST_WORK_DIR, path).apply();
            saveConversation();
            setStatus(getString(R.string.agent_workdir_set, AgentPrefs.displayPath(this, path)));
        });
    }

    private void showModelPicker() {
        AgentModelPicker.show(this, () -> {
            mDetectedWindow = 0;
            updateHeader();
            updateContextIndicator();
            detectContextWindowAsync();
            refreshAttachStrip();
            if (!mPendingAttachments.isEmpty()) {
                checkVisionAsync();
            }
        })
        ;
    }

    private void promptModelName(String current) {
        EditText input = new EditText(this);
        input.setText(current);
        input.setSingleLine(true);
        input.setSelectAllOnFocus(true);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_model_hint)
                .setView(box)
                .setPositiveButton(R.string.agent_settings_save, (d, w) -> selectModel(input.getText().toString().trim()))
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .show();
    }

    private void selectModel(String model) {
        if (TextUtils.isEmpty(model)) {
            return;
        }
        AgentProviders.setModel(this, model);
        mDetectedWindow = 0;
        updateHeader();
        updateContextIndicator();
        detectContextWindowAsync();
    }

    /** Looks up the current model's context window on the server in the background. */
    private void detectContextWindowAsync() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String baseUrl = prefs.getString(PREF_BASE_URL, DEFAULT_BASE_URL);
        String apiKey = prefs.getString(PREF_API_KEY, "");
        String model = prefs.getString(PREF_MODEL, DEFAULT_MODEL);
        mDetectedWindow = AgentContextWindows.cached(this, baseUrl, model);
        updateHeader();
        updateContextIndicator();
        if (TextUtils.isEmpty(baseUrl) || TextUtils.isEmpty(model)) {
            return;
        }
        mBackground.execute(() -> {
            int detected = AgentContextWindows.detect(this, baseUrl, apiKey, model);
            if (AgentContextWindows.cachedVision(this, baseUrl, model) == null) {
                AgentContextWindows.detectVision(this, baseUrl, apiKey, model);
            }
            if (detected > 0) {
                mMainHandler.post(() -> {
                    String nowModel = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(PREF_MODEL, DEFAULT_MODEL);
                    if (model.equals(nowModel)) {
                        mDetectedWindow = detected;
                        updateHeader();
                        updateContextIndicator();
                    }
                });
            }
        });
    }

    private void updateHeader() {
        if (mTitleView == null || mConversation == null) {
            return;
        }
        mTitleView.setText(conversationTitle(mConversation));
        if (mWideLayout && mDrawerAdapter != null) {
            mDrawerAdapter.notifyDataSetChanged();
        }
        String model = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(PREF_MODEL, DEFAULT_MODEL);
        int window = contextWindow();
        String subtitle = TextUtils.isEmpty(model) ? getString(R.string.agent_model_title) : model;
        if (AgentProviders.list(this).size() > 1) {
            subtitle = AgentProviders.active(this).name + " · " + subtitle;
        }
        if (window > 0) {
            subtitle += " · " + formatTokens(window);
        }
        String effort = AgentEffortDialog.shortLabel(this, AgentProviders.effort(this, AgentProviders.active(this)));
        if (effort != null) {
            subtitle += " · " + effort;
        }
        mSubtitleView.setText(subtitle + "  ▾");
        mSubtitleView.setVisibility(View.VISIBLE);
    }

    /** Starts a new conversation; one that is running goes on in the background. */
    private void newConversation() {
        if (mSwitching) return;
        mSwitching = true;
        leaveConversation();
        // What the run on screen already sent is applied first, then the screen changes.
        mMainHandler.post(() -> {
            mSwitching = false;
            newConversationNow();
        });
    }

    /** Stops following the conversation on screen, before another one replaces it. */
    private void leaveConversation() {
        AgentService service = AgentService.getInstance();
        if (service != null) {
            service.detach(mServiceCallback);
        }
    }

    /** The conversation on screen is going away: put down what belongs to it. */
    private void closeConversationUi() {
        saveConversation();
        mTts.stop();
        mSpeechFeeder = null;
        mRetrying = false;
        stopRetryCountdown();
        hidePermissionPanel(); // Not answered: it is asked again when the conversation is back.
        dismissSecretDialog();
        resetCurrentAssistant();
        mRunning = false;
        setRunningUi(false);
        // The status line belongs to the conversation that is leaving.
        setStatus(getString(R.string.agent_status_idle));
    }

    /** A new, empty conversation with the user's defaults: working folder and permission mode. */
    private AgentConversations.Conversation createConversation() {
        AgentConversations.Conversation conversation = AgentConversations.create();
        conversation.workDir = AgentPrefs.newConversationWorkDir(this);
        if (getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getBoolean(AgentPrefs.DEFAULT_FREE_MODE, false)) {
            conversation.permissionMode = AgentConversations.Conversation.MODE_FREE;
        }
        return conversation;
    }

    private void newConversationNow() {
        closeConversationUi();
        mConversation = createConversation();
        mConversations.add(0, mConversation);
        resetCurrentAssistant();
        clearUi();
        updateModeButton();
        attachToService();
        saveConversation();
        updateHeader();
        refreshDrawer();
        setStatus(getString(R.string.agent_status_idle));
        // Each conversation works in its own folder: ask which one (Cancel keeps the last used).
        showWorkDirPicker();
    }

    // ---- Files -----------------------------------------------------------------------------

    /**
     * Opens the file browser on the conversation's working directory, or on {@code target}
     * (a file is previewed, at {@code line} when above 0).
     */
    private void showFiles(java.io.File target, int line) {
        if (mFilesPanel == null) {
            mFilesPanel = new com.termux.app.files.FilesPanel(this, new com.termux.app.files.FilesPanel.Host() {
                @Override
                public void onClose() {
                    hideFiles();
                }

                @Override
                public void onOpenInBrowser(java.io.File file) {
                    hideFiles();
                    com.termux.app.browser.AgentBrowser.get(AgentActivity.this).userOpen(android.net.Uri.fromFile(file).toString());
                    setBrowserMode(com.termux.app.browser.AgentBrowser.Mode.FULL);
                }

                @Override
                public void renderMarkdown(TextView view, String markdown, java.io.File baseDir) {
                    view.setTag(R.id.agent_link_base, baseDir);
                    mMarkwon.setMarkdown(view, markdown);
                }

                @Override
                public void onMention(String path) {
                    insertIntoPrompt("`" + path + "`");
                    Toast.makeText(AgentActivity.this, getString(R.string.agent_files_mentioned, path), Toast.LENGTH_SHORT).show();
                }
            }, mMono);
            mFilesPanel.setVisibility(View.GONE);
            LinearLayout column = findViewById(R.id.agent_main_column);
            column.addView(mFilesPanel, 0, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        }
        if (mBrowserShown == com.termux.app.browser.AgentBrowser.Mode.FULL) {
            setBrowserMode(com.termux.app.browser.AgentBrowser.Mode.HIDDEN);
        }
        mFilesPanel.setRoot(AgentPrefs.workDir(this, mConversation == null ? null : mConversation.workDir));
        if (target != null) {
            mFilesPanel.openFileFromOutside(target, line);
        } else {
            mFilesPanel.refresh();
        }
        hideKeyboard(mPromptInput);
        findViewById(R.id.agent_header).setVisibility(View.GONE);
        findViewById(R.id.agent_chat_frame).setVisibility(View.GONE);
        boolean wasShown = mFilesPanel.getVisibility() == View.VISIBLE;
        mFilesPanel.setVisibility(View.VISIBLE);
        if (!wasShown) {
            AgentMotion.reveal(mFilesPanel);
        }
    }

    private void hideFiles() {
        if (mFilesPanel == null || mFilesPanel.getVisibility() != View.VISIBLE) {
            return;
        }
        mFilesPanel.setVisibility(View.GONE);
        findViewById(R.id.agent_header).setVisibility(View.VISIBLE);
        findViewById(R.id.agent_chat_frame).setVisibility(View.VISIBLE);
        AgentMotion.reveal(findViewById(R.id.agent_chat_frame));
    }

    /** Adds text at the cursor of the message box, with spaces around it. */
    private void insertIntoPrompt(String text) {
        android.text.Editable e = mPromptInput.getText();
        int at = Math.max(0, mPromptInput.getSelectionEnd());
        String before = at > 0 && !Character.isWhitespace(e.charAt(at - 1)) ? " " : "";
        e.insert(at, before + text + " ");
    }

    /** The working directory of the conversation shown. */
    private String currentWorkDir() {
        return AgentPrefs.workDir(this, mConversation == null ? null : mConversation.workDir);
    }

    /**
     * Opens a link from a reply: paths of files open in the file browser; web links in the
     * browser app. Returns false for links that are not files.
     */
    private boolean openFileLink(View view, String link) {
        com.termux.app.files.FileLinks.Target t = resolveFileLink(view, link);
        if (t == null) {
            return false;
        }
        if (!t.file.exists()) {
            Toast.makeText(this, getString(R.string.agent_files_not_found, AgentPrefs.displayPath(this, t.file.getAbsolutePath())),
                    Toast.LENGTH_SHORT).show();
            return true;
        }
        showFiles(t.file, t.line);
        return true;
    }

    /**
     * A path from a reply or a Markdown file: relative to the Markdown file's folder when it
     * exists there, else to the working directory. Null for web links.
     */
    private com.termux.app.files.FileLinks.Target resolveFileLink(View view, String link) {
        String home = com.termux.shared.termux.TermuxConstants.TERMUX_HOME_DIR_PATH;
        Object base = view == null ? null : view.getTag(R.id.agent_link_base);
        if (base instanceof java.io.File) {
            com.termux.app.files.FileLinks.Target t = com.termux.app.files.FileLinks.parse(link, ((java.io.File) base).getAbsolutePath(), home);
            if (t == null || t.file.exists()) {
                return t;
            }
        }
        return com.termux.app.files.FileLinks.parse(link, currentWorkDir(), home);
    }

    /** Makes inline code that names an existing file or folder tappable. */
    private void linkFilePaths(TextView view, android.text.Spannable text) {
        FileCodeSpan[] spans = text.getSpans(0, text.length(), FileCodeSpan.class);
        if (spans.length == 0) {
            return;
        }
        final int linkColor = ContextCompat.getColor(this, R.color.agent_link);
        for (FileCodeSpan span : spans) {
            int start = text.getSpanStart(span), end = text.getSpanEnd(span);
            if (start < 0 || end <= start) {
                continue;
            }
            // Markwon pads inline code with no-break spaces.
            String code = text.subSequence(start, end).toString().replace('\u00a0', ' ').trim();
            if (!com.termux.app.files.FileLinks.looksLikePath(code)) {
                continue;
            }
            com.termux.app.files.FileLinks.Target t = resolveFileLink(view, code);
            if (t == null || !t.file.exists()) {
                continue;
            }
            span.linkColor = linkColor;
            text.setSpan(new android.text.style.ClickableSpan() {
                @Override
                public void onClick(@NonNull View widget) {
                    showFiles(t.file, t.line);
                }

                @Override
                public void updateDrawState(@NonNull android.text.TextPaint ds) {
                    // The code span draws it (in the link color).
                }
            }, start, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    /** Inline code that turns the link color when it names a file (span order is not reliable). */
    private static final class FileCodeSpan extends io.noties.markwon.core.spans.CodeSpan {
        int linkColor;

        FileCodeSpan(@NonNull MarkwonTheme theme) {
            super(theme);
        }

        @Override
        public void updateDrawState(android.text.TextPaint ds) {
            super.updateDrawState(ds);
            if (linkColor != 0) {
                ds.setColor(linkColor);
            }
        }
    }

    // ---- What plugins show ------------------------------------------------------------------

    private boolean viewShown() {
        return mViewPanel != null && mViewPanel.getVisibility() == View.VISIBLE;
    }

    /** Which plugins have a view; they may have been installed or turned off since. */
    private void loadPluginViews() {
        mAttachExecutor.execute(() -> {
            java.util.List<com.termux.app.plugins.PluginView> found = com.termux.app.plugins.PluginView.all(this);
            mMainHandler.post(() -> {
                mPluginViews = found;
                mPluginViewsKnown = true;
                for (Runnable offer : mViewOffers) {
                    offer.run();
                }
                mViewOffers.clear();
            });
        });
    }

    /** Puts the button that opens it under a finished tool call, and takes it from the one before. */
    private void offerView(View card, AgentConversations.Item item) {
        if (!mPluginViewsKnown && item != null && item.name != null && item.name.startsWith("mcp__")) {
            mViewOffers.add(() -> offerView(card, item)); // The chat is drawn before the plugins are read.
        }
        if (!(card instanceof LinearLayout) || item == null || !"done".equals(item.status)) {
            return;
        }
        for (com.termux.app.plugins.PluginView view : mPluginViews) {
            String path = view.pathFor(item.name, item.args);
            if (path == null) {
                continue;
            }
            if (mViewButton != null && mViewButton.getParent() instanceof ViewGroup) {
                ((ViewGroup) mViewButton.getParent()).removeView(mViewButton);
            }
            TextView b = new TextView(this);
            b.setText(getString(R.string.agent_view_open, view.title));
            b.setTextSize(14);
            b.setTextColor(ContextCompat.getColor(this, R.color.agent_text));
            b.setBackgroundResource(R.drawable.agent_bg_button_neutral);
            b.setGravity(android.view.Gravity.CENTER_VERTICAL);
            b.setMinHeight(dp(44));
            b.setPadding(dp(14), 0, dp(14), 0);
            b.setCompoundDrawablePadding(dp(8));
            android.graphics.drawable.Drawable icon = ContextCompat.getDrawable(this, R.drawable.ic_oc_cube);
            if (icon != null) {
                icon.setBounds(0, 0, dp(18), dp(18));
                b.setCompoundDrawablesRelative(icon, null, null, null);
            }
            b.setOnClickListener(v -> showView(view, path));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(dp(28), dp(4), 0, dp(8));
            ((LinearLayout) card).addView(b, lp);
            mViewButton = b;
            return;
        }
    }

    private void showView(com.termux.app.plugins.PluginView view, String path) {
        if (mViewPanel == null) {
            mViewPanel = new com.termux.app.plugins.PluginViewPanel(this, new com.termux.app.plugins.PluginViewPanel.Host() {
                @Override
                public void onClose() {
                    hideView();
                }

                @Override
                public void onSay(String text) {
                    if (mRunning) {
                        AgentService service = AgentService.getInstance();
                        if (service == null || !service.steer(mConversation.id, text)) {
                            insertIntoPrompt(text);
                        }
                    } else {
                        send(text);
                    }
                }
            });
            mViewPanel.setVisibility(View.GONE);
            LinearLayout column = findViewById(R.id.agent_main_column);
            column.addView(mViewPanel, 0, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
        }
        if (mBrowserShown == com.termux.app.browser.AgentBrowser.Mode.FULL) {
            setBrowserMode(com.termux.app.browser.AgentBrowser.Mode.HIDDEN);
        }
        hideFiles();
        hideKeyboard(mPromptInput);
        findViewById(R.id.agent_header).setVisibility(View.GONE);
        findViewById(R.id.agent_chat_frame).setVisibility(View.GONE);
        mViewPanel.setVisibility(View.VISIBLE);
        AgentMotion.reveal(mViewPanel);
        mViewPanel.show(view, path);
        if (!mViewPanel.isOpen()) {
            hideView();
        }
    }

    private void hideView() {
        if (!viewShown()) {
            return;
        }
        mViewPanel.setVisibility(View.GONE);
        mViewPanel.end();
        findViewById(R.id.agent_header).setVisibility(View.VISIBLE);
        findViewById(R.id.agent_chat_frame).setVisibility(View.VISIBLE);
        AgentMotion.reveal(findViewById(R.id.agent_chat_frame));
    }

    // ---- Browser ---------------------------------------------------------------------------

    /** The globe button: closes the browser window, or reopens the last one used. */
    private void toggleBrowser() {
        com.termux.app.browser.AgentBrowser browser = com.termux.app.browser.AgentBrowser.get(this);
        setBrowserMode(browser.mode() == com.termux.app.browser.AgentBrowser.Mode.HIDDEN
                ? browser.lastShownMode() : com.termux.app.browser.AgentBrowser.Mode.HIDDEN);
    }

    private void setBrowserMode(com.termux.app.browser.AgentBrowser.Mode mode) {
        com.termux.app.browser.AgentBrowser.get(this).setMode(mode);
        syncBrowser();
        if (mode == com.termux.app.browser.AgentBrowser.Mode.FULL && mBrowserPanel != null) {
            mBrowserPanel.focusAddressIfEmpty();
        }
    }

    /**
     * Shows the browser window the browser's mode asks for: the full-screen panel (in place of
     * the header and chat; the message box stays), the floating card over the chat, or none.
     * While the app is in the background neither is shown and the page runs off screen.
     */
    private void syncBrowser() {
        com.termux.app.browser.AgentBrowser browser = com.termux.app.browser.AgentBrowser.get(this);
        com.termux.app.browser.AgentBrowser.Mode want = mStarted ? browser.mode() : com.termux.app.browser.AgentBrowser.Mode.HIDDEN;
        if (want != mBrowserShown) {
            // Hide the old window first, then show the new one (which takes the page).
            if (mBrowserShown == com.termux.app.browser.AgentBrowser.Mode.FULL) {
                mBrowserPanel.hidePage();
                mBrowserPanel.setVisibility(View.GONE);
                findViewById(R.id.agent_header).setVisibility(View.VISIBLE);
                findViewById(R.id.agent_chat_frame).setVisibility(View.VISIBLE);
            } else if (mBrowserShown == com.termux.app.browser.AgentBrowser.Mode.FLOAT) {
                mBrowserFloat.hidePage();
            }
            if (want == com.termux.app.browser.AgentBrowser.Mode.FULL) {
                if (mBrowserPanel == null) {
                    mBrowserPanel = new com.termux.app.browser.BrowserPanel(this, new com.termux.app.browser.BrowserPanel.Host() {
                        @Override
                        public void onClose() {
                            setBrowserMode(com.termux.app.browser.AgentBrowser.Mode.HIDDEN);
                        }

                        @Override
                        public void onFloat() {
                            setBrowserMode(com.termux.app.browser.AgentBrowser.Mode.FLOAT);
                        }
                    });
                    LinearLayout column = findViewById(R.id.agent_main_column);
                    column.addView(mBrowserPanel, 0, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));
                }
                hideKeyboard(mPromptInput);
                findViewById(R.id.agent_header).setVisibility(View.GONE);
                findViewById(R.id.agent_chat_frame).setVisibility(View.GONE);
                mBrowserPanel.setVisibility(View.VISIBLE);
                mBrowserPanel.showPage();
            } else if (want == com.termux.app.browser.AgentBrowser.Mode.FLOAT) {
                if (mBrowserFloat == null) {
                    mBrowserFloat = new com.termux.app.browser.BrowserFloat(this, new com.termux.app.browser.BrowserFloat.Host() {
                        @Override
                        public void onFullScreen() {
                            setBrowserMode(com.termux.app.browser.AgentBrowser.Mode.FULL);
                        }

                        @Override
                        public void onClose() {
                            setBrowserMode(com.termux.app.browser.AgentBrowser.Mode.HIDDEN);
                        }
                    });
                    android.widget.FrameLayout chat = findViewById(R.id.agent_chat_frame);
                    chat.addView(mBrowserFloat, new android.widget.FrameLayout.LayoutParams(1, 1));
                }
                mBrowserFloat.showPage();
            }
            mBrowserShown = want;
        }
        android.widget.ImageButton button = findViewById(R.id.agent_browser_button);
        // Blue while the floating window is open (the header is hidden in full screen).
        button.setImageTintList(android.content.res.ColorStateList.valueOf(ContextCompat.getColor(this,
                mBrowserShown == com.termux.app.browser.AgentBrowser.Mode.FLOAT ? R.color.agent_series_1 : R.color.agent_text)));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        openConversationFromIntent(intent);
    }

    /** A "reply finished" / "approval needed" notification names the conversation to show. */
    private void openConversationFromIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String id = intent.getStringExtra(AgentService.EXTRA_CONVERSATION_ID);
        intent.removeExtra(AgentService.EXTRA_CONVERSATION_ID);
        if (TextUtils.isEmpty(id) || mConversation == null || id.equals(mConversation.id)) {
            return;
        }
        switchConversation(id);
        if (mDrawerAdapter != null) {
            mDrawerAdapter.notifyDataSetChanged();
        }
    }

    /** Shows another conversation; the one on screen, if it is running, goes on in the background. */
    private void switchConversation(String id) {
        if (mSwitching || id.equals(mConversation.id)) return;
        AgentConversations.Conversation found = null;
        for (AgentConversations.Conversation conversation : mConversations) {
            if (conversation.id.equals(id)) {
                found = conversation;
                break;
            }
        }
        if (found == null) {
            return;
        }
        final AgentConversations.Conversation target = found;
        mSwitching = true;
        leaveConversation();
        // What the run on screen already sent is applied first, then the screen changes.
        mMainHandler.post(() -> {
            mSwitching = false;
            closeConversationUi();
            showConversation(target);
        });
    }

    private void showConversation(AgentConversations.Conversation target) {
        mConversation = target;
        prepareRunReplay();
        clearUi();
        renderConversation(mConversation);
        updateModeButton();
        updateHeader();
        attachToService();
        refreshContextFromService();
        refreshDrawer();
    }

    private void deleteConversation(String id) {
        AgentService service = AgentService.getInstance();
        if (service != null && service.isRunning(id)) {
            // Stop it first: deleting it would leave its agent working for nobody.
            Toast.makeText(this, R.string.agent_delete_running, Toast.LENGTH_SHORT).show();
            return;
        }
        boolean shown = id.equals(mConversation.id);
        if (shown) {
            leaveConversation();
            closeConversationUi();
        }
        mConversations.removeIf(conversation -> conversation.id.equals(id));
        AgentRunLog.delete(this, id);
        if (service != null) {
            service.consumeRun(id);
            service.removeConversation(id);
        }
        if (shown) {
            AgentConversations.Conversation next;
            if (mConversations.isEmpty()) {
                next = createConversation();
                mConversations.add(next);
            } else {
                next = mConversations.get(0);
            }
            showConversation(next);
        }
        saveConversation();
    }

    private void loadConversations() {
        mConversations.clear();
        mConversations.addAll(AgentConversations.load(this));
        final java.util.Set<String> seen = AgentConversations.seenImages(mConversations);
        mAttachExecutor.execute(() -> AgentConversations.pruneSeenImages(this, seen));
        if (mConversations.isEmpty()) {
            mConversation = createConversation();
            mConversations.add(mConversation);
        } else {
            mConversation = mConversations.get(0);
        }
    }

    private void saveConversation() {
        if (mConversation == null) {
            return;
        }
        if (TextUtils.isEmpty(mConversation.title)) {
            for (AgentConversations.Item item : mConversation.items) {
                if ("user".equals(item.type) && !TextUtils.isEmpty(item.content)) {
                    String text = item.content.replace('\n', ' ').trim();
                    mConversation.title = text.length() > 40 ? text.substring(0, 40) + "…" : text;
                    break;
                }
            }
        }
        mConversation.updatedAt = System.currentTimeMillis();
        AgentConversations.save(this, mConversations);
        updateHeader();
    }

    private String conversationTitle(AgentConversations.Conversation conversation) {
        if (!TextUtils.isEmpty(conversation.title)) {
            return conversation.title;
        }
        for (AgentConversations.Item item : conversation.items) {
            if ("user".equals(item.type) && !TextUtils.isEmpty(item.content)) {
                String text = item.content.replace('\n', ' ').trim();
                return text.length() > 40 ? text.substring(0, 40) + "…" : text;
            }
        }
        return getString(R.string.agent_new_conversation);
    }

    private String relativeTime(long timestamp) {
        long diff = System.currentTimeMillis() - timestamp;
        if (diff < 60_000L) {
            return getString(R.string.agent_just_now);
        }
        if (diff < 3_600_000L) {
            return (diff / 60_000L) + "m " + getString(R.string.agent_ago);
        }
        if (diff < 86_400_000L) {
            return (diff / 3_600_000L) + "h " + getString(R.string.agent_ago);
        }
        if (diff < 604_800_000L) {
            return (diff / 86_400_000L) + "d " + getString(R.string.agent_ago);
        }
        return new SimpleDateFormat("MMM d, yyyy", Locale.US).format(new Date(timestamp));
    }

    private void showPermissionDialog(final ToolCall call, final JsonObject args,
                                      final AgentService.PermissionCallback permissionCallback, final String subAgent) {
        mMainHandler.post(() -> {
            if (isFinishing() || isDestroyed()) {
                permissionCallback.deny();
                return;
            }
            AgentService.PermissionCallback previous = mPendingPermission;
            if (previous != null && previous != permissionCallback) {
                previous.deny();
            }
            mPendingPermission = permissionCallback;
            java.util.List<String> secrets = com.termux.agent.core.tool.Secrets.used(call.arguments());
            mPendingSecrets = secrets;
            // For a secret, "always" lasts as long as the app keeps running, and only in this conversation.
            ((TextView) findViewById(R.id.agent_permission_always)).setText(secrets.isEmpty()
                    ? R.string.agent_permission_always_allow : R.string.agent_permission_session_allow);
            // A routine runs later with nobody watching: each one is approved on its own.
            findViewById(R.id.agent_permission_always).setVisibility(
                    com.termux.agent.core.routine.RoutinesTool.NAME.equals(call.name()) ? View.GONE : View.VISIBLE);
            String title = secrets.isEmpty()
                    ? getString(R.string.agent_permission_request, toolLabel(call.name()))
                    : getString(R.string.agent_permission_request_secret, toolLabel(call.name()),
                            TextUtils.join(", ", secrets));
            mPermissionTitle.setText(TextUtils.isEmpty(subAgent) ? title
                    : getString(R.string.agent_permission_request_sub, title, subAgent));
            String command = args != null && args.has("command") && args.get("command").isJsonPrimitive()
                    ? args.get("command").getAsString() : null;
            mPermissionSummary.setText(command != null ? command : permissionMessage(call, args));
            mPermissionSummary.setMaxLines(2);
            findViewById(R.id.agent_permission_deny).setOnClickListener(v -> answerPermission(false, false));
            findViewById(R.id.agent_permission_allow).setOnClickListener(v -> answerPermission(true, false));
            findViewById(R.id.agent_permission_always).setOnClickListener(v -> answerPermission(true, true));
            mPermissionPanel.setVisibility(View.VISIBLE);
            scrollDown();
        });
    }

    /** The secrets the call waiting for an answer would be given; empty for most calls. */
    private java.util.List<String> mPendingSecrets = java.util.Collections.emptyList();

    private void answerPermission(boolean allow, boolean always) {
        final AgentService.PermissionCallback callback = mPendingPermission;
        if (callback != null && allow && !mPendingSecrets.isEmpty()) {
            // Handing over a secret takes the owner of the phone: their fingerprint or screen lock.
            confirmIdentity(getString(R.string.agent_secret_confirm_title, TextUtils.join(", ", mPendingSecrets)), () -> {
                if (mPendingPermission == callback) {
                    hidePermissionPanel();
                    callback.allow(always);
                }
            });
            return;
        }
        hidePermissionPanel();
        if (callback == null) {
            return;
        }
        if (allow) {
            callback.allow(always);
        } else {
            callback.deny();
        }
    }

    /** The dialog asking for a secret, while it is open. */
    private AlertDialog mSecretDialog;

    /**
     * Asks the user for a password or other private value the agent needs. What they type goes to
     * the service, which saves it; the model only learns that it was entered.
     */
    private void showSecretRequest(String name, String reason, boolean withLogin, AgentService.SecretCallback callback) {
        if (isFinishing() || isDestroyed()) {
            return; // Asked again when the conversation is opened.
        }
        dismissSecretDialog();
        final boolean[] answered = {false};
        mSecretDialog = AgentSecretsActivity.form(this,
                getString(R.string.agent_secret_request_title, name),
                TextUtils.isEmpty(reason) ? getString(R.string.agent_secret_request_hint)
                        : getString(R.string.agent_secret_request_reason, reason) + "\n\n" + getString(R.string.agent_secret_request_hint),
                false, false, withLogin, com.termux.app.AgentSecrets.login(this, name), null, false,
                getString(R.string.agent_secret_decline),
                () -> {
                    answered[0] = true;
                    callback.cancel();
                },
                null,
                (unused, login, value, note) -> {
                    answered[0] = true;
                    callback.save(login, value);
                });
        mSecretDialog.setCanceledOnTouchOutside(false);
        mSecretDialog.setOnCancelListener(d -> {
            // Back: the agent is told the user did not enter it.
            if (!answered[0]) {
                callback.cancel();
            }
        });
    }

    /** Closes the request without answering it: it is asked again when its conversation is back. */
    private void dismissSecretDialog() {
        if (mSecretDialog != null) {
            mSecretDialog.setOnCancelListener(null);
            mSecretDialog.dismiss();
            mSecretDialog = null;
        }
    }

    /**
     * Asks for a fingerprint (or face, or the screen lock) and runs {@code onConfirmed} when it is
     * given. Nothing happens if the user backs out, so what asked stays on screen. A phone with no
     * screen lock has nothing to ask with: it goes straight on.
     */
    private void confirmIdentity(String title, Runnable onConfirmed) {
        android.app.KeyguardManager keyguard = (android.app.KeyguardManager) getSystemService(KEYGUARD_SERVICE);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || keyguard == null || !keyguard.isDeviceSecure()) {
            onConfirmed.run();
            return;
        }
        android.hardware.biometrics.BiometricPrompt.Builder builder =
                new android.hardware.biometrics.BiometricPrompt.Builder(this)
                        .setTitle(title)
                        .setDescription(getString(R.string.agent_secret_confirm_text));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
                    | android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL);
        } else if (Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            builder.setDeviceCredentialAllowed(true);
        } else {
            builder.setNegativeButton(getString(R.string.agent_settings_cancel), getMainExecutor(), (d, w) -> {
            });
        }
        builder.build().authenticate(new android.os.CancellationSignal(), getMainExecutor(),
                new android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(android.hardware.biometrics.BiometricPrompt.AuthenticationResult result) {
                        onConfirmed.run();
                    }

                    @Override
                    public void onAuthenticationError(int code, CharSequence message) {
                        boolean noSensor = code == android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS
                                || code == android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT
                                || code == android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE;
                        if (noSensor && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                            // Android 9 cannot fall back to the screen lock here, and there is no fingerprint.
                            onConfirmed.run();
                            return;
                        }
                        boolean backedOut = code == android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED
                                || code == android.hardware.biometrics.BiometricPrompt.BIOMETRIC_ERROR_CANCELED;
                        if (!backedOut && !TextUtils.isEmpty(message)) {
                            Toast.makeText(AgentActivity.this, message, Toast.LENGTH_LONG).show();
                        }
                    }
                });
    }

    private void hidePermissionPanel() {
        mPendingPermission = null;
        mPendingSecrets = java.util.Collections.emptyList();
        if (mPermissionPanel != null) {
            mPermissionPanel.setVisibility(View.GONE);
        }
    }

    private String permissionMessage(ToolCall call, JsonObject args) {
        String raw = args == null ? "" : args.toString();
        if (raw.length() > 2000) {
            raw = raw.substring(0, 2000) + "...";
        }
        return raw;
    }

    private static final int RENDER_PAGE = 40;
    /** Index of the first conversation item currently rendered (older ones load on demand). */
    private int mRenderedFrom;
    /** When >= 0, rendered views are inserted at this index instead of appended. */
    private int mPrependIndex = -1;
    private TextView mLoadEarlierButton;

    private void addChatView(View view) {
        if (mPrependIndex >= 0) {
            mChatContainer.addView(view, mPrependIndex++);
        } else {
            mChatContainer.addView(view);
            if (!mRenderingHistory) {
                AgentMotion.enter(view); // New messages and cards slide in; history doesn't.
            }
        }
    }

    private void renderConversation(AgentConversations.Conversation conversation) {
        // Long conversations: only inflate the newest page; older items render on demand.
        int size = conversation.items.size();
        mRenderedFrom = Math.max(0, size - RENDER_PAGE);
        renderItems(conversation, mRenderedFrom, size);
        updateLoadEarlierButton();
        mMainHandler.post(() -> mScrollView.followBottom());
    }

    private void loadEarlierItems() {
        if (mRenderedFrom <= 0) {
            return;
        }
        int oldFrom = mRenderedFrom;
        mRenderedFrom = Math.max(0, oldFrom - RENDER_PAGE);
        final int heightBefore = mChatContainer.getHeight();
        final int scrollBefore = mScrollView.getScrollY();
        mPrependIndex = mChatContainer.indexOfChild(mLoadEarlierButton) + 1;
        try {
            renderItems(mConversation, mRenderedFrom, oldFrom);
        } finally {
            mPrependIndex = -1;
        }
        updateLoadEarlierButton();
        // Keep the message the user was looking at in place.
        mChatContainer.post(() -> mScrollView.scrollTo(0,
                scrollBefore + mChatContainer.getHeight() - heightBefore));
    }

    private void updateLoadEarlierButton() {
        if (mRenderedFrom <= 0) {
            if (mLoadEarlierButton != null) {
                mChatContainer.removeView(mLoadEarlierButton);
            }
            return;
        }
        if (mLoadEarlierButton == null) {
            mLoadEarlierButton = new TextView(this);
            mLoadEarlierButton.setGravity(Gravity.CENTER);
            mLoadEarlierButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            mLoadEarlierButton.setTextColor(ContextCompat.getColor(this, R.color.agent_accent));
            mLoadEarlierButton.setPadding(0, dp(10), 0, dp(10));
            mLoadEarlierButton.setBackgroundResource(R.drawable.agent_bg_row);
            mLoadEarlierButton.setOnClickListener(v -> loadEarlierItems());
        }
        mLoadEarlierButton.setText(getString(R.string.agent_load_earlier, mRenderedFrom));
        if (mLoadEarlierButton.getParent() == null) {
            int index = mEmptyHint != null && mEmptyHint.getParent() == mChatContainer
                    ? mChatContainer.indexOfChild(mEmptyHint) + 1 : 0;
            mChatContainer.addView(mLoadEarlierButton, index);
        }
    }

    private void renderItems(AgentConversations.Conversation conversation, int from, int to) {
        mRenderingHistory = true;
        try {
            renderItemsNow(conversation, from, to);
        } finally {
            mRenderingHistory = false;
        }
    }

    private void renderItemsNow(AgentConversations.Conversation conversation, int from, int to) {
        for (int i = from; i < to; i++) {
            AgentConversations.Item item = conversation.items.get(i);
            switch (item.type) {
                case "user":
                    if (!TextUtils.isEmpty(item.content) || !item.attachments.isEmpty()) {
                        addUserMessage(item);
                    }
                    break;
                case "assistant":
                    addRenderedAssistant(item);
                    break;
                case "tool":
                    addRenderedTool(item);
                    break;
                case "compaction":
                    addCompactionCard(item, false);
                    break;
                default:
                    break;
            }
        }
    }

    private void addRenderedAssistant(AgentConversations.Item item) {
        View view = getLayoutInflater().inflate(R.layout.item_agent_assistant, mChatContainer, false);
        setupThinkingToggle(view);
        TextView textView = view.findViewById(R.id.agent_message_text);
        if (!TextUtils.isEmpty(item.content)) {
            renderMessage(textView, item.content, false);
            setupMessageActions(view, item);
        }
        if (!TextUtils.isEmpty(item.reasoning)) {
            view.findViewById(R.id.agent_thinking_block).setVisibility(View.VISIBLE);
            TextView body = view.findViewById(R.id.agent_thinking_text);
            body.setText(item.reasoning);
            ((TextView) view.findViewById(R.id.agent_thinking_label)).setText(thoughtLabel(item.thoughtMs));
            if (TextUtils.isEmpty(item.content)) {
                expandThinking(body, view.findViewById(R.id.agent_thinking_chevron));
            }
        }
        addChatView(view);
        updateEmptyHint();
    }

    /**
     * Shows an assistant message: markdown, with {@code ```openui-lang} blocks rendered as native
     * UI. Extra text and UI parts are kept after the message's text view and reused while it
     * streams, so a block keeps its state (typed text, selected tab) between updates.
     */
    private void renderMessage(TextView textView, String content, boolean streaming) {
        @SuppressWarnings("unchecked")
        List<View> parts = (List<View>) textView.getTag(R.id.agent_openui_parts);
        ViewGroup parent = (ViewGroup) textView.getParent();
        if (!OpenUiSegments.hasUi(content) || parent == null) {
            if (parts != null) {
                for (View part : parts) {
                    if (parent != null) {
                        parent.removeView(part);
                    }
                }
                textView.setTag(R.id.agent_openui_parts, null);
            }
            textView.setVisibility(View.VISIBLE);
            mMarkwon.setMarkdown(textView, content);
            return;
        }
        if (parts == null) {
            parts = new ArrayList<>();
            textView.setTag(R.id.agent_openui_parts, parts);
        }
        List<OpenUiSegments.Segment> segments = OpenUiSegments.split(content);
        int first = 0;
        if (!segments.isEmpty() && !segments.get(0).ui) {
            textView.setVisibility(View.VISIBLE);
            mMarkwon.setMarkdown(textView, segments.get(0).text.trim());
            first = 1;
        } else {
            textView.setText("");
            textView.setVisibility(View.GONE);
        }
        int base = parent.indexOfChild(textView) + 1;
        int count = segments.size() - first;
        for (int i = 0; i < count; i++) {
            OpenUiSegments.Segment seg = segments.get(first + i);
            View part = i < parts.size() ? parts.get(i) : null;
            if (part != null && (seg.ui != (part instanceof OpenUiView))) {
                // The shape changed (rare): drop this part and everything after it.
                for (int j = parts.size() - 1; j >= i; j--) {
                    parent.removeView(parts.remove(j));
                }
                part = null;
            }
            if (part == null) {
                part = seg.ui ? new OpenUiView(this, mOpenUiHost) : newMessagePart(textView);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = dp(i == 0 && first == 0 ? 2 : 12);
                parent.addView(part, base + i, lp);
                parts.add(part);
            }
            if (seg.ui) {
                ((OpenUiView) part).setProgram(seg.text, streaming && !seg.closed);
            } else {
                mMarkwon.setMarkdown((TextView) part, seg.text.trim());
            }
        }
        for (int j = parts.size() - 1; j >= count; j--) {
            parent.removeView(parts.remove(j));
        }
    }

    /** A text view styled like the message text, for text after a UI block. */
    private TextView newMessagePart(TextView like) {
        TextView t = new TextView(this);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, like.getTextSize());
        t.setTextColor(like.getTextColors());
        t.setLinkTextColor(like.getLinkTextColors());
        t.setLineSpacing(like.getLineSpacingExtra(), like.getLineSpacingMultiplier());
        t.setTextIsSelectable(true);
        return t;
    }

    /** Actions from OpenUI blocks: buttons send messages or open links. */
    private final OpenUiView.Host mOpenUiHost = new OpenUiView.Host() {
        @Override
        public void sendPrompt(String text) {
            if (mRunning) {
                setStatus(getString(R.string.agent_status_running));
                return;
            }
            send(text);
        }

        @Override
        public void openUrl(String url) {
            android.net.Uri uri = android.net.Uri.parse(url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                return; // Only web links; never intents or files from model output.
            }
            try {
                startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, uri));
            } catch (android.content.ActivityNotFoundException ignored) {
            }
        }

        @Override
        public void markdown(TextView view, String text) {
            mMarkwon.setMarkdown(view, text);
        }
    };

    private void addRenderedTool(AgentConversations.Item item) {
        String id = "hist-" + UUID.randomUUID().toString();
        View view = getLayoutInflater().inflate(R.layout.item_agent_tool, mChatContainer, false);
        setupToolToggle(view);
        TextView nameView = view.findViewById(R.id.agent_tool_name);
        TextView statusView = view.findViewById(R.id.agent_tool_status);
        TextView commandView = view.findViewById(R.id.agent_tool_command);
        TextView detailView = view.findViewById(R.id.agent_tool_details);
        TextView outputView = view.findViewById(R.id.agent_tool_output);
        ScrollView outputScroll = view.findViewById(R.id.agent_tool_output_scroll);
        nameView.setText(toolLabel(item.name));
        ((ImageView) view.findViewById(R.id.agent_tool_icon)).setImageResource(toolIcon(item.name));
        String summary = item.detail.startsWith("$ ") ? item.detail.substring(2) : item.detail;
        setToolSummary(view, item.name, summary.replace('\n', ' '));
        statusView.setText(item.status);
        applyToolStatusColor(statusView, item.status);
        addChatView(view);
        updateEmptyHint();
        mToolCards.put(id, view);
        mToolStatusViews.put(id, statusView);
        mToolCommandViews.put(id, commandView);
        mToolDetailViews.put(id, detailView);
        mToolOutputViews.put(id, outputView);
        mToolOutputScrolls.put(id, outputScroll);
        mToolResultViews.put(id, view.findViewById(R.id.agent_tool_result));
        if (!TextUtils.isEmpty(item.detail)) {
            commandView.setText(item.detail);
            commandView.setVisibility(View.VISIBLE);
        }
        if (!TextUtils.isEmpty(item.content)) {
            detailView.setText(item.content);
            detailView.setVisibility(View.VISIBLE);
        }
        if (!TextUtils.isEmpty(item.output)) {
            outputView.setText(item.output);
            outputView.setVisibility(View.VISIBLE);
            outputScroll.setVisibility(View.VISIBLE);
        }
        if (!TextUtils.isEmpty(item.result)) {
            finishToolCardNow(id, item.name, item.result);
        }
        for (String path : item.images) {
            addToolImage(view, path);
        }
        addDocumentThumb(view, item);
        offerView(view, item);
    }

    /**
     * Shows a miniature of an image a tool showed the model (a screenshot, an image file it
     * read) under the tool's row; tapping it opens the image full screen.
     */
    private void addToolImage(View card, String path) {
        addToolThumb(card, () -> AgentAttachments.decode(path, dp(88) * 3), () -> showImageViewer(path),
                getString(R.string.agent_tool_image));
    }

    /**
     * A miniature of a PDF, Word, Excel or PowerPoint file the agent read, unless the model
     * already saw its pages as images; tapping it opens the file in the file browser.
     */
    private void addDocumentThumb(View card, AgentConversations.Item item) {
        if (card == null || item == null || !"read".equals(item.name) || !item.images.isEmpty()
                || "error".equals(item.status) || TextUtils.isEmpty(item.args)) {
            return;
        }
        String path;
        try {
            path = new org.json.JSONObject(item.args).optString("path", "");
        } catch (org.json.JSONException e) {
            return;
        }
        if (path.isEmpty() || !com.termux.app.AgentDocThumbs.supports(path)) {
            return;
        }
        java.io.File file;
        if (path.startsWith("~/")) {
            file = new java.io.File(com.termux.shared.termux.TermuxConstants.TERMUX_HOME_DIR_PATH, path.substring(2));
        } else if (path.startsWith("/")) {
            file = new java.io.File(path);
        } else {
            file = new java.io.File(currentWorkDir(), path);
        }
        addToolThumb(card, () -> file.isFile() ? com.termux.app.AgentDocThumbs.thumbnail(file, dp(88) * 3) : null,
                () -> showFiles(file, 0), file.getName());
    }

    private interface BitmapSource {
        android.graphics.Bitmap load();
    }

    private void addToolThumb(View card, BitmapSource source, Runnable onTap, String description) {
        if (!(card instanceof LinearLayout)) {
            return;
        }
        LinearLayout root = (LinearLayout) card;
        LinearLayout row = root.findViewWithTag("tool-images");
        if (row == null) {
            android.widget.HorizontalScrollView scroll = new android.widget.HorizontalScrollView(this);
            scroll.setHorizontalScrollBarEnabled(false);
            row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setTag("tool-images");
            scroll.addView(row);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            // Under the tool name (past the 16dp icon), above the collapsible details.
            lp.setMargins(dp(28), dp(2), 0, dp(6));
            root.addView(scroll, 1, lp);
        }
        ImageView image = new ImageView(this);
        image.setBackgroundResource(R.drawable.agent_bg_attachment);
        image.setClipToOutline(true);
        image.setPadding(dp(1), dp(1), dp(1), dp(1));
        image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        image.setContentDescription(description);
        setPressForeground(image);
        final int height = dp(88);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(88), height);
        lp.setMarginEnd(dp(8));
        row.addView(image, lp);
        image.setOnClickListener(v -> onTap.run());
        final LinearLayout parentRow = row;
        mAttachExecutor.execute(() -> {
            android.graphics.Bitmap bitmap = source.load();
            mMainHandler.post(() -> {
                if (bitmap == null) {
                    parentRow.removeView(image);
                    if (parentRow.getChildCount() == 0) {
                        root.removeView((View) parentRow.getParent());
                    }
                    return;
                }
                // Keep the picture's shape: wide screenshots get a wide tile (up to 2:1), tall ones a narrow one.
                float ratio = Math.max(0.5f, Math.min(2f, bitmap.getWidth() / (float) bitmap.getHeight()));
                ViewGroup.LayoutParams p = image.getLayoutParams();
                p.width = Math.round(height * ratio);
                image.setLayoutParams(p);
                image.setImageBitmap(bitmap);
                AgentMotion.fadeIn(image);
            });
        });
    }

    /** The image full screen on black; tap or Back closes it. */
    private void showImageViewer(String path) {
        android.app.Dialog dialog = new android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        ImageView image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setBackgroundColor(android.graphics.Color.BLACK);
        image.setContentDescription(getString(R.string.agent_tool_image));
        image.setOnClickListener(v -> dialog.dismiss());
        dialog.setContentView(image);
        dialog.show();
        int edge = Math.max(getResources().getDisplayMetrics().widthPixels, getResources().getDisplayMetrics().heightPixels);
        mAttachExecutor.execute(() -> {
            android.graphics.Bitmap bitmap = AgentAttachments.decode(path, edge);
            mMainHandler.post(() -> {
                if (bitmap != null) {
                    image.setImageBitmap(bitmap);
                } else {
                    dialog.dismiss();
                }
            });
        });
    }

    private void appendAssistantDelta(final String delta) {
        if (TextUtils.isEmpty(delta)) return;
        mMainHandler.post(() -> {
            retryGotThrough();
            ensureCurrentAssistant();
            noteStreamedChunk();
            if (mThinkingStartedAt != 0) {
                finishThinkingUi(true); // The answer starts: fold the reasoning away.
            }
            mCurrentAssistantText.append(delta);
            renderMessage(mCurrentAssistant, mCurrentAssistantText.toString(), true);
            if (mSpeechFeeder == null && mCurrentAssistantView != null && autoReadEnabled() && !mReplaying) {
                mSpeechFeeder = new AgentTts.SentenceFeeder(mTts, mCurrentAssistantView);
            }
            if (mSpeechFeeder != null) {
                mSpeechFeeder.feed(delta);
            }
            mCurrentAssistantItem.content = mCurrentAssistantText.toString();
            scrollDown();
        });
    }

    private void appendReasoningDelta(final String delta) {
        if (TextUtils.isEmpty(delta)) return;
        mMainHandler.post(() -> {
            retryGotThrough();
            noteStreamedChunk();
            ensureCurrentAssistant();
            mCurrentThinkingText.append(delta);
            if (mCurrentThinkingText.length() > 8000) {
                mCurrentThinkingText.delete(0, mCurrentThinkingText.length() - 4000);
            }
            mCurrentThinking.setText(mCurrentThinkingText.toString());
            mCurrentAssistantItem.reasoning = mCurrentThinkingText.toString();
            if (mCurrentThinkingBlock.getVisibility() != View.VISIBLE) {
                mCurrentThinkingBlock.setVisibility(View.VISIBLE);
            }
            if (mThinkingStartedAt == 0 && mCurrentThinkingLabel != null) {
                startThinkingUi();
            }
            if (mCurrentThinking.getVisibility() == View.VISIBLE) {
                scrollDown();
            }
        });
    }

    private void ensureCurrentAssistant() {
        if (mCurrentAssistant != null) {
            return;
        }
        View view = getLayoutInflater().inflate(R.layout.item_agent_assistant, mChatContainer, false);
        setupThinkingToggle(view);
        mCurrentAssistant = view.findViewById(R.id.agent_message_text);
        mCurrentThinking = view.findViewById(R.id.agent_thinking_text);
        mCurrentThinkingChevron = view.findViewById(R.id.agent_thinking_chevron);
        mCurrentThinkingBlock = view.findViewById(R.id.agent_thinking_block);
        mCurrentThinkingLabel = view.findViewById(R.id.agent_thinking_label);
        mCurrentAssistantView = view;
        addChatView(view);
        updateEmptyHint();
        AgentConversations.Item item = new AgentConversations.Item();
        item.type = "assistant";
        mConversation.items.add(item);
        mCurrentAssistantItem = item;
        setupMessageActions(view, item);
    }

    private Runnable mRetryCountdown;

    // ---- generation speed (tokens/s) next to the status line
    private TextView mSpeedText;
    private long mLiveFirstNanos;
    private long mLiveLastNanos;
    private int mLiveChunks;
    private long mLiveShownAt;

    /** Counts a streamed chunk (≈ one token) and refreshes the live estimate twice a second. */
    private void noteStreamedChunk() {
        long now = System.nanoTime();
        if (mLiveChunks == 0) {
            mLiveFirstNanos = now;
        }
        mLiveLastNanos = now;
        mLiveChunks++;
        double seconds = (mLiveLastNanos - mLiveFirstNanos) / 1e9;
        if (mSpeedText == null || mLiveChunks < 6 || seconds < 0.5 || now - mLiveShownAt < 500_000_000L) {
            return;
        }
        mLiveShownAt = now;
        mSpeedText.setText(getString(R.string.agent_speed_live, (mLiveChunks - 1) / seconds));
        mSpeedText.setVisibility(View.VISIBLE);
    }

    private void resetLiveSpeed() {
        mLiveChunks = 0;
        mLiveShownAt = 0;
    }

    /** The server's (or the measured) speed of the response that just finished. */
    private void showExactSpeed(double tokensPerSecond) {
        resetLiveSpeed();
        if (mSpeedText == null || tokensPerSecond <= 0) {
            return;
        }
        mSpeedText.setText(getString(R.string.agent_speed_exact, tokensPerSecond));
        mSpeedText.setVisibility(View.VISIBLE);
    }

    private void hideSpeed() {
        resetLiveSpeed();
        if (mSpeedText != null) {
            mSpeedText.setVisibility(View.GONE);
        }
    }
    private boolean mRetrying;

    /** Removes the reply being streamed (view, saved item, queued speech). */
    private void discardCurrentAssistant() {
        if (mSpeechFeeder != null) {
            mSpeechFeeder = null;
            mTts.stop();
        }
        if (mCurrentAssistantView != null) {
            mChatContainer.removeView(mCurrentAssistantView);
        }
        if (mCurrentAssistantItem != null) {
            mConversation.items.remove(mCurrentAssistantItem);
        }
        mCurrentAssistantView = null;
        mCurrentAssistantItem = null;
        resetCurrentAssistant();
    }

    /** "Can't reach the server — retrying in 8s (2/5)", counting down each second. */
    private void startRetryCountdown(int attempt, int maxAttempts, long delayMs) {
        stopRetryCountdown();
        final long until = System.currentTimeMillis() + delayMs;
        mRetryCountdown = new Runnable() {
            @Override
            public void run() {
                long left = (until - System.currentTimeMillis() + 999) / 1000;
                if (left <= 0 || !mRunning) {
                    setStatus(getString(R.string.agent_status_retrying_now, attempt, maxAttempts));
                    mRetryCountdown = null;
                    return;
                }
                setStatus(getString(R.string.agent_status_retrying, left, attempt, maxAttempts));
                mMainHandler.postDelayed(this, 1000);
            }
        };
        mRetryCountdown.run();
    }

    private void retryGotThrough() {
        if (mRetrying) {
            mRetrying = false;
            stopRetryCountdown();
            setStatus(getString(R.string.agent_status_running));
        }
    }

    private void stopRetryCountdown() {
        if (mRetryCountdown != null) {
            mMainHandler.removeCallbacks(mRetryCountdown);
            mRetryCountdown = null;
        }
    }

    private void resetCurrentAssistant() {
        if (mCurrentAssistantItem != null
                && TextUtils.isEmpty(mCurrentAssistantItem.content)
                && TextUtils.isEmpty(mCurrentAssistantItem.reasoning)) {
            mConversation.items.remove(mCurrentAssistantItem);
        }
        if (mCurrentAssistantItem != null
                && TextUtils.isEmpty(mCurrentAssistantItem.content)
                && !TextUtils.isEmpty(mCurrentAssistantItem.reasoning)
                && mCurrentThinking != null
                && mCurrentThinking.getVisibility() != View.VISIBLE) {
            expandThinking(mCurrentThinking, mCurrentThinkingChevron);
        }
        if (mSpeechFeeder != null) {
            mSpeechFeeder.finish();
            mSpeechFeeder = null;
        }
        if (mCurrentAssistantView != null && mCurrentAssistantItem != null
                && !TextUtils.isEmpty(mCurrentAssistantItem.content)) {
            mCurrentAssistantView.findViewById(R.id.agent_message_actions).setVisibility(View.VISIBLE);
        }
        if (mCurrentAssistant != null && mCurrentAssistantText.length() > 0
                && OpenUiSegments.hasUi(mCurrentAssistantText.toString())) {
            renderMessage(mCurrentAssistant, mCurrentAssistantText.toString(), false);
        }
        mCurrentAssistantView = null;
        if (mThinkingStartedAt != 0) {
            finishThinkingUi(false);
        }
        mCurrentThinkingLabel = null;
        mCurrentAssistantItem = null;
        mCurrentAssistant = null;
        mCurrentThinking = null;
        mCurrentThinkingChevron = null;
        mCurrentThinkingBlock = null;
        mCurrentAssistantText.setLength(0);
        mCurrentThinkingText.setLength(0);
    }

    /**
     * Reasoning started streaming: the block opens so the user watches the agent think, with a
     * shimmering label. {@link #finishThinkingUi} folds it once the answer begins.
     */
    private void startThinkingUi() {
        mThinkingStartedAt = android.os.SystemClock.elapsedRealtime();
        mCurrentThinkingLabel.setText(R.string.agent_thinking_running);
        startPulse(mCurrentThinkingLabel);
        if (mCurrentThinking != null && !AgentMotion.isExpanded(mCurrentThinking)) {
            AgentMotion.setExpanded(mCurrentThinking, true);
            AgentMotion.rotateChevron(mCurrentThinkingChevron, true);
        }
    }

    /** Thinking is over: "Thought for 12s", and (when the answer starts) the block folds. */
    private void finishThinkingUi(boolean collapse) {
        long ms = Math.max(0, android.os.SystemClock.elapsedRealtime() - mThinkingStartedAt);
        mThinkingStartedAt = 0;
        if (mCurrentAssistantItem != null) {
            mCurrentAssistantItem.thoughtMs = ms;
        }
        if (mCurrentThinkingLabel != null) {
            stopPulse(mCurrentThinkingLabel);
            mCurrentThinkingLabel.setText(thoughtLabel(ms));
        }
        if (collapse && mCurrentThinking != null && AgentMotion.isExpanded(mCurrentThinking)) {
            AgentMotion.setExpanded(mCurrentThinking, false);
            AgentMotion.rotateChevron(mCurrentThinkingChevron, false);
        }
    }

    private String thoughtLabel(long ms) {
        if (ms <= 0) {
            return getString(R.string.agent_thought);
        }
        long s = Math.max(1, Math.round(ms / 1000.0));
        String time = s < 60 ? s + "s" : (s / 60) + "m " + (s % 60) + "s";
        return getString(R.string.agent_thought_for, time);
    }

    private void expandThinking(TextView body, View chevron) {
        body.setVisibility(View.VISIBLE);
        if (chevron != null) {
            chevron.setRotation(90f);
        }
    }

    private void updateEmptyHint() {
        if (mEmptyHint == null) {
            return;
        }
        boolean show = mChatContainer.getChildCount() <= 1;
        boolean wasShown = mEmptyHint.getVisibility() == View.VISIBLE;
        mEmptyHint.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show && !wasShown) {
            AgentMotion.reveal(mEmptyHint);
        }
    }

    /** The empty conversation: the agent mark, a title and what the agent can do. */
    private View buildEmptyHint() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(40), 0, dp(40), dp(56));
        box.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT));
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_oc_agent);
        mark.setBackgroundResource(R.drawable.agent_bg_empty_badge);
        mark.setScaleType(ImageView.ScaleType.FIT_CENTER);
        mark.setPadding(dp(11), dp(11), dp(11), dp(11));
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        box.addView(mark, new LinearLayout.LayoutParams(dp(64), dp(64)));
        TextView title = new TextView(this);
        title.setText(R.string.agent_empty_title);
        title.setTextColor(ContextCompat.getColor(this, R.color.agent_text));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        title.setGravity(Gravity.CENTER);
        setWeight(title, 530);
        final LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = dp(18);
        box.addView(title, titleLp);
        TextView hint = new TextView(this);
        hint.setText(R.string.agent_empty_hint);
        hint.setTextColor(ContextCompat.getColor(this, R.color.agent_text_secondary));
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        hint.setLineSpacing(0, 1.3f);
        hint.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = dp(6);
        box.addView(hint, hintLp);
        // With the keyboard open there is little room: drop the mark and the lift, keep the text.
        box.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int height = b - t;
            if (height <= 0 || height == ob - ot) {
                return;
            }
            final boolean roomy = height >= dp(280);
            v.post(() -> {
                mark.setVisibility(roomy ? View.VISIBLE : View.GONE);
                titleLp.topMargin = roomy ? dp(18) : 0;
                title.setLayoutParams(titleLp);
                v.setPadding(dp(40), 0, dp(40), roomy ? dp(56) : 0);
            });
        });
        return box;
    }

    private void setupThinkingToggle(View item) {
        View header = item.findViewById(R.id.agent_thinking_header);
        TextView body = item.findViewById(R.id.agent_thinking_text);
        View chevron = item.findViewById(R.id.agent_thinking_chevron);
        header.setOnClickListener(v -> {
            boolean show = !AgentMotion.isExpanded(body);
            AgentMotion.setExpanded(body, show);
            AgentMotion.rotateChevron(chevron, show);
        });
    }

    private void setupToolToggle(View item) {
        View header = item.findViewById(R.id.agent_tool_header);
        View body = item.findViewById(R.id.agent_tool_body);
        View chevron = item.findViewById(R.id.agent_tool_chevron);
        TextView[] monoViews = {
                item.findViewById(R.id.agent_tool_command),
                item.findViewById(R.id.agent_tool_details),
                item.findViewById(R.id.agent_tool_output),
                item.findViewById(R.id.agent_tool_result)};
        for (TextView mono : monoViews) {
            mono.setTypeface(mMono);
        }
        setWeight(item.findViewById(R.id.agent_tool_name), 530);
        body.setClipToOutline(true); // The result band follows the card's rounded corners.
        header.setOnClickListener(v -> {
            boolean show = !AgentMotion.isExpanded(body);
            AgentMotion.setExpanded(body, show);
            AgentMotion.rotateChevron(chevron, show);
        });
    }

    private Markwon buildMarkwon() {
        final int codeBand = ContextCompat.getColor(this, R.color.agent_code_band);
        final int inlineFill = ContextCompat.getColor(this, R.color.agent_surface_strong);
        final int text = ContextCompat.getColor(this, R.color.agent_text);
        final int link = ContextCompat.getColor(this, R.color.agent_link);
        final int border = ContextCompat.getColor(this, R.color.agent_border);
        return Markwon.builder(this)
                // Models put lists and steps on separate lines without blank lines between them.
                .usePlugin(io.noties.markwon.SoftBreakAddsNewLinePlugin.create())
                .usePlugin(TablePlugin.create(this))
                .usePlugin(new AbstractMarkwonPlugin() {
                    @NonNull
                    @Override
                    public String processMarkdown(@NonNull String markdown) {
                        return com.termux.app.AgentMarkdown.separateTables(markdown);
                    }

                    @Override
                    public void configureConfiguration(@NonNull io.noties.markwon.MarkwonConfiguration.Builder builder) {
                        // Paths open in the file browser; other links as before.
                        io.noties.markwon.LinkResolverDef web = new io.noties.markwon.LinkResolverDef();
                        builder.linkResolver((view, link) -> {
                            if (!openFileLink(view, link)) {
                                web.resolve(view, link);
                            }
                        });
                    }

                    @Override
                    public void afterSetText(@NonNull TextView textView) {
                        // Selectable text ignores links; this keeps selection and opens them.
                        if (textView.isTextSelectable() && !(textView.getMovementMethod() instanceof SelectableLinkMovement)) {
                            textView.setMovementMethod(SelectableLinkMovement.INSTANCE);
                        }
                    }

                    @Override
                    public void configureSpansFactory(@NonNull io.noties.markwon.MarkwonSpansFactory.Builder builder) {
                        builder.setFactory(org.commonmark.node.Code.class,
                                (configuration, props) -> new FileCodeSpan(configuration.theme()));
                    }

                    @Override
                    public void beforeSetText(@NonNull TextView textView, @NonNull android.text.Spanned markdown) {
                        if (markdown instanceof android.text.Spannable) {
                            linkFilePaths(textView, (android.text.Spannable) markdown);
                        }
                    }

                    @Override
                    public void configureTheme(MarkwonTheme.Builder builder) {
                        builder.codeTypeface(mMono != null ? mMono : Typeface.MONOSPACE)
                                .codeBlockTypeface(mMono != null ? mMono : Typeface.MONOSPACE)
                                .codeTextColor(text)
                                .codeBlockTextColor(text)
                                .codeBackgroundColor(inlineFill)
                                .codeBlockBackgroundColor(codeBand)
                                .codeTextSize(sp(14))
                                .codeBlockTextSize(sp(13))
                                .codeBlockMargin(dp(12))
                                .linkColor(link)
                                .isLinkUnderlined(false)
                                .blockMargin(dp(20))
                                .blockQuoteColor(border)
                                .bulletWidth(dp(5))
                                .headingBreakHeight(0)
                                .thematicBreakColor(border)
                                .headingTextSizeMultipliers(new float[]{19f / 15f, 17f / 15f, 1f, 1f, 0.93f, 0.87f});
                    }
                })
                .build();
    }

    /**
     * A user message: attachments (if any) above the bubble, and a rewind button to its left
     * that rolls the conversation back to this message.
     */
    private void addUserMessage(AgentConversations.Item item) {
        String text = item.content;
        List<String> attachments = item.attachments;
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.END);
        column.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        column.setPadding(0, dp(12), dp(16), dp(12));

        View attachmentsView = null;
        if (attachments != null && !attachments.isEmpty()) {
            android.widget.HorizontalScrollView scroll = new android.widget.HorizontalScrollView(this);
            scroll.setHorizontalScrollBarEnabled(false);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            scroll.addView(row);
            for (String path : attachments) {
                row.addView(attachmentView(AgentAttachments.fromPath(path), false));
            }
            attachmentsView = scroll;
        }
        View bubble = null;
        if (!TextUtils.isEmpty(text)) {
            TextView textView = (TextView) getLayoutInflater().inflate(R.layout.item_agent_user, column, false);
            textView.setText(text);
            textView.setMaxWidth(mUserBubbleMaxWidth > 0 ? mUserBubbleMaxWidth
                    : (int) (getResources().getDisplayMetrics().widthPixels * 0.82f));
            bubble = textView;
        }
        // The last block (bubble, or the attachments when there is no text) gets the button.
        View last = bubble != null ? bubble : attachmentsView;
        if (bubble != null && attachmentsView != null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.gravity = Gravity.END;
            lp.setMargins(dp(48), 0, 0, dp(6));
            column.addView(attachmentsView, lp);
        }
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        ImageButton rewind = new ImageButton(this);
        rewind.setImageResource(R.drawable.ic_oc_rewind);
        rewind.setBackgroundResource(R.drawable.agent_bg_icon_button);
        rewind.setImageTintList(ContextCompat.getColorStateList(this, R.color.agent_text_tertiary));
        rewind.setScaleType(ImageView.ScaleType.FIT_CENTER);
        rewind.setPadding(dp(7), dp(7), dp(7), dp(7));
        rewind.setContentDescription(getString(R.string.agent_rollback));
        rewind.setOnClickListener(v -> confirmRollback(item));
        LinearLayout.LayoutParams rewindLp = new LinearLayout.LayoutParams(dp(32), dp(32));
        rewindLp.setMarginEnd(dp(4));
        row.addView(rewind, rewindLp);
        if (last != null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            row.addView(last, lp);
            if (last instanceof TextView) {
                // The inflated bubble carries its own margins for the old layout; the column pads.
                ((LinearLayout.LayoutParams) last.getLayoutParams()).setMargins(0, 0, 0, 0);
            }
        }
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.gravity = Gravity.END;
        rowLp.setMarginStart(dp(12));
        column.addView(row, rowLp);

        column.setTag(R.id.agent_user_bubble_tag, Boolean.TRUE);
        addChatView(column);
        updateEmptyHint();
        scrollDown();
    }

    // ------------------------------------------------------------------ rollback

    private void confirmRollback(AgentConversations.Item item) {
        if (mRunning) {
            setStatus(getString(R.string.agent_rollback_running));
            return;
        }
        int index = mConversation.items.indexOf(item);
        if (index < 0) {
            return;
        }
        int after = mConversation.items.size() - index - 1;
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_rollback_title)
                .setMessage(after == 0 ? getString(R.string.agent_rollback_message_last)
                        : getResources().getQuantityString(R.plurals.agent_rollback_message, after, after))
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .setPositiveButton(R.string.agent_rollback, (d, w) -> rollbackTo(item))
                .show();
    }

    /**
     * Removes {@code item} and everything after it from the chat and the model's context, and
     * puts the message back into the composer for editing.
     */
    private void rollbackTo(AgentConversations.Item item) {
        if (mRunning) {
            return;
        }
        int index = mConversation.items.indexOf(item);
        if (index < 0) {
            return;
        }
        mTts.stop();
        mSpeechFeeder = null;
        mConversation.items.subList(index, mConversation.items.size()).clear();
        saveConversation();
        // Drop the model's in-memory history; the next message rebuilds it from the saved
        // (now shorter) conversation.
        AgentService service = AgentService.getInstance();
        if (service != null) {
            service.removeConversation(mConversation.id);
        }
        clearUi();
        renderConversation(mConversation);
        mPromptInput.setText(item.content);
        mPromptInput.setSelection(mPromptInput.getText().length());
        mPendingAttachments.clear();
        for (String path : item.attachments) {
            if (new java.io.File(path).isFile()) {
                mPendingAttachments.add(AgentAttachments.fromPath(path));
            }
        }
        refreshAttachStrip();
        updateContextIndicator();
        setStatus(getString(R.string.agent_rollback_done));
    }

    // ------------------------------------------------------------------ attachments

    /**
     * Thumbnail (images) or name chip (other files). {@code removable}: composer preview with
     * a remove badge; otherwise tapping opens the file in a viewer.
     */
    private View attachmentView(AgentAttachments.Attachment a, boolean removable) {
        FrameLayout frame = new FrameLayout(this);
        LinearLayout.LayoutParams frameLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        frameLp.setMarginEnd(dp(8));
        frame.setLayoutParams(frameLp);
        int size = removable ? dp(64) : dp(120);
        View content;
        if (a.isImage()) {
            ImageView image = new ImageView(this);
            image.setBackgroundResource(R.drawable.agent_bg_attachment);
            image.setClipToOutline(true);
            image.setPadding(dp(1), dp(1), dp(1), dp(1)); // Keeps the border visible on white images.
            image.setContentDescription(a.name);
            setPressForeground(image);
            FrameLayout.LayoutParams lp;
            if (removable) {
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                lp = new FrameLayout.LayoutParams(size, size);
            } else {
                // In the chat: whole picture, aspect kept, at most 220dp.
                image.setAdjustViewBounds(true);
                image.setMaxWidth(dp(220));
                image.setMaxHeight(dp(220));
                image.setMinimumWidth(dp(48));
                image.setMinimumHeight(dp(48));
                lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            }
            lp.topMargin = removable ? dp(6) : 0;
            lp.setMarginEnd(removable ? dp(6) : 0);
            frame.addView(image, lp);
            final String path = a.path;
            mAttachExecutor.execute(() -> {
                android.graphics.Bitmap bitmap = AgentAttachments.decode(path, removable ? size * 2 : dp(220) * 2);
                mMainHandler.post(() -> {
                    if (bitmap != null) {
                        image.setImageBitmap(bitmap);
                        AgentMotion.fadeIn(image);
                    } else {
                        image.setImageResource(R.drawable.ic_oc_file);
                        image.setScaleType(ImageView.ScaleType.CENTER);
                    }
                });
            });
            content = image;
        } else {
            TextView chip = new TextView(this);
            chip.setBackgroundResource(R.drawable.agent_bg_attachment);
            setPressForeground(chip);
            chip.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_oc_file, 0, 0, 0);
            chip.setCompoundDrawablePadding(dp(8));
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setPadding(dp(10), 0, dp(12), 0);
            chip.setMaxWidth(dp(220));
            chip.setMaxLines(2);
            chip.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            chip.setTextColor(ContextCompat.getColor(this, R.color.agent_text));
            String name = a.name.replaceFirst("^\\d{8}-\\d{6}-(\\d+-)?", "");
            android.text.SpannableStringBuilder label = new android.text.SpannableStringBuilder(name);
            int start = label.length();
            label.append("\n").append(AgentAttachments.formatSize(a.size));
            label.setSpan(new android.text.style.ForegroundColorSpan(ContextCompat.getColor(this, R.color.agent_text_tertiary)),
                    start, label.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            label.setSpan(new android.text.style.RelativeSizeSpan(0.85f), start, label.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            chip.setText(label);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, removable ? dp(64) : dp(52));
            lp.topMargin = removable ? dp(6) : 0;
            lp.setMarginEnd(removable ? dp(6) : 0);
            frame.addView(chip, lp);
            content = chip;
        }
        if (removable) {
            ImageView remove = new ImageView(this);
            remove.setImageResource(R.drawable.ic_oc_close);
            remove.setImageTintList(ContextCompat.getColorStateList(this, R.color.agent_background));
            remove.setScaleType(ImageView.ScaleType.FIT_CENTER);
            remove.setPadding(dp(4), dp(4), dp(4), dp(4));
            remove.setBackgroundResource(R.drawable.agent_bg_attachment_remove);
            remove.setContentDescription(getString(R.string.agent_attach_remove));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(22), dp(22));
            lp.gravity = Gravity.TOP | Gravity.END;
            frame.addView(remove, lp);
            remove.setOnClickListener(v -> {
                mPendingAttachments.remove(a);
                refreshAttachStrip();
            });
        }
        content.setOnClickListener(v -> openAttachment(a));
        return frame;
    }

    private void openAttachment(AgentAttachments.Attachment a) {
        try {
            android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(this, FILE_AUTHORITY, new java.io.File(a.path));
            android.content.Intent view = new android.content.Intent(android.content.Intent.ACTION_VIEW)
                    .setDataAndType(uri, a.mime)
                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(android.content.Intent.createChooser(view, a.name));
        } catch (RuntimeException e) {
            setStatus(getString(R.string.agent_attach_failed, e.getMessage()));
        }
    }

    private void showAttachMenu() {
        if (mRunning) {
            setStatus(getString(R.string.agent_status_running));
            return;
        }
        String[] items = {
                getString(R.string.agent_attach_photos),
                getString(R.string.agent_attach_camera),
                getString(R.string.agent_attach_files),
        };
        new AlertDialog.Builder(this)
                .setTitle(R.string.agent_attach)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        pickPhotos();
                    } else if (which == 1) {
                        takePhoto();
                    } else {
                        pickFiles("*/*", REQUEST_ATTACH_FILES);
                    }
                })
                .show();
    }

    private void pickPhotos() {
        if (Build.VERSION.SDK_INT >= 33) {
            android.content.Intent intent = new android.content.Intent(android.provider.MediaStore.ACTION_PICK_IMAGES)
                    .setType("image/*")
                    .putExtra(android.provider.MediaStore.EXTRA_PICK_IMAGES_MAX, 10);
            try {
                startActivityForResult(intent, REQUEST_ATTACH_PHOTOS);
                return;
            } catch (android.content.ActivityNotFoundException ignored) {
            }
        }
        pickFiles("image/*", REQUEST_ATTACH_PHOTOS);
    }

    private void pickFiles(String type, int requestCode) {
        android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_GET_CONTENT)
                .setType(type)
                .addCategory(android.content.Intent.CATEGORY_OPENABLE)
                .putExtra(android.content.Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(android.content.Intent.createChooser(intent, getString(R.string.agent_attach)), requestCode);
        } catch (android.content.ActivityNotFoundException e) {
            setStatus(getString(R.string.agent_attach_failed, e.getMessage()));
        }
    }

    private void takePhoto() {
        java.io.File dir = new java.io.File(getCacheDir(), "agent-camera");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        mCameraFile = new java.io.File(dir, "photo-" + System.currentTimeMillis() + ".jpg");
        android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(this, FILE_AUTHORITY, mCameraFile);
        android.content.Intent intent = new android.content.Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
                .putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri)
                .addFlags(android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION | android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
        // Older camera apps only get the grant through ClipData.
        intent.setClipData(android.content.ClipData.newRawUri("photo", uri));
        try {
            startActivityForResult(intent, REQUEST_ATTACH_CAMERA);
        } catch (android.content.ActivityNotFoundException e) {
            setStatus(getString(R.string.agent_attach_no_camera));
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (mCameraFile != null) {
            outState.putString(STATE_CAMERA_FILE, mCameraFile.getAbsolutePath());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_BROWSER_FILES) {
            android.webkit.ValueCallback<android.net.Uri[]> callback = mBrowserFileCallback;
            mBrowserFileCallback = null;
            if (callback == null) {
                return;
            }
            android.net.Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                    result = new android.net.Uri[data.getClipData().getItemCount()];
                    for (int i = 0; i < result.length; i++) {
                        result[i] = data.getClipData().getItemAt(i).getUri();
                    }
                } else {
                    result = android.webkit.WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                }
            }
            callback.onReceiveValue(result);
            return;
        }
        if (requestCode == REQUEST_ATTACH_CAMERA) {
            java.io.File file = mCameraFile;
            mCameraFile = null;
            if (resultCode != RESULT_OK || file == null || !file.isFile() || file.length() == 0) {
                if (file != null) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
                return;
            }
            mAttachExecutor.execute(() -> {
                try {
                    AgentAttachments.Attachment a = AgentAttachments.importFile(file, "photo.jpg", "image/jpeg");
                    mMainHandler.post(() -> addPendingAttachment(a));
                } catch (java.io.IOException e) {
                    mMainHandler.post(() -> setStatus(getString(R.string.agent_attach_failed, e.getMessage())));
                }
            });
            return;
        }
        if ((requestCode != REQUEST_ATTACH_PHOTOS && requestCode != REQUEST_ATTACH_FILES)
                || resultCode != RESULT_OK || data == null) {
            return;
        }
        List<android.net.Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                android.net.Uri uri = data.getClipData().getItemAt(i).getUri();
                if (uri != null) {
                    uris.add(uri);
                }
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        importUris(uris);
    }

    /** Copies picked/shared files into ~/attachments off the main thread. */
    private void importUris(List<android.net.Uri> uris) {
        if (uris.isEmpty()) {
            return;
        }
        mAttachExecutor.execute(() -> {
            for (android.net.Uri uri : uris) {
                try {
                    AgentAttachments.Attachment a = AgentAttachments.importUri(this, uri);
                    mMainHandler.post(() -> addPendingAttachment(a));
                } catch (java.io.IOException | RuntimeException e) {
                    mMainHandler.post(() -> setStatus(getString(R.string.agent_attach_failed, String.valueOf(e.getMessage()))));
                }
            }
        });
    }

    private void addPendingAttachment(AgentAttachments.Attachment a) {
        mPendingAttachments.add(a);
        refreshAttachStrip();
        if (a.isImage()) {
            checkVisionAsync();
        }
    }

    private void refreshAttachStrip() {
        if (mAttachStrip == null) {
            return;
        }
        mAttachStrip.removeAllViews();
        boolean hasImage = false;
        for (AgentAttachments.Attachment a : mPendingAttachments) {
            mAttachStrip.addView(attachmentView(a, true));
            hasImage |= a.isImage();
        }
        mAttachScroll.setVisibility(mPendingAttachments.isEmpty() ? View.GONE : View.VISIBLE);
        updateVisionNote(hasImage);
        updateSendButton();
    }

    private void updateVisionNote(boolean hasImage) {
        if (mAttachNote == null) {
            return;
        }
        if (!hasImage) {
            mAttachNote.setVisibility(View.GONE);
            return;
        }
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String baseUrl = prefs.getString(PREF_BASE_URL, DEFAULT_BASE_URL);
        String model = prefs.getString(PREF_MODEL, DEFAULT_MODEL);
        String override = AgentContextWindows.visionOverride(this, baseUrl, model);
        Boolean detected = AgentContextWindows.cachedVision(this, baseUrl, model);
        boolean on = AgentContextWindows.VISION_ON.equals(override)
                || (!AgentContextWindows.VISION_OFF.equals(override) && Boolean.TRUE.equals(detected));
        boolean off = AgentContextWindows.VISION_OFF.equals(override)
                || (AgentContextWindows.VISION_AUTO.equals(override) && Boolean.FALSE.equals(detected));
        int res = on ? R.string.agent_attach_vision_ok
                : off ? R.string.agent_attach_no_vision : R.string.agent_attach_vision_unknown;
        mAttachNote.setText(getString(res, model));
        mAttachNote.setTextColor(ContextCompat.getColor(this, off ? R.color.agent_warning : R.color.agent_text_tertiary));
        mAttachNote.setVisibility(View.VISIBLE);
    }

    /** Detects image support of the current model once, then refreshes the composer note. */
    private void checkVisionAsync() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String baseUrl = prefs.getString(PREF_BASE_URL, DEFAULT_BASE_URL);
        String apiKey = prefs.getString(PREF_API_KEY, "");
        String model = prefs.getString(PREF_MODEL, DEFAULT_MODEL);
        if (TextUtils.isEmpty(baseUrl) || TextUtils.isEmpty(model)) {
            return;
        }
        mAttachExecutor.execute(() -> {
            AgentContextWindows.detectVision(this, baseUrl, apiKey, model);
            mMainHandler.post(this::refreshAttachStrip);
        });
    }

    private TextView addAssistantMessage(String text, boolean error) {
        View view = getLayoutInflater().inflate(R.layout.item_agent_assistant, mChatContainer, false);
        setupThinkingToggle(view);
        TextView textView = view.findViewById(R.id.agent_message_text);
        if (error) {
            textView.setTextColor(ContextCompat.getColor(this, R.color.agent_error));
        }
        if (!TextUtils.isEmpty(text)) {
            mMarkwon.setMarkdown(textView, text);
        }
        addChatView(view);
        updateEmptyHint();
        scrollDown();
        return textView;
    }

    private void clearUi() {
        hideSpeed(); // The last speed belongs to the conversation being replaced.
        for (Runnable flusher : mToolOutputFlushers.values()) {
            mMainHandler.removeCallbacks(flusher);
        }
        mChatContainer.removeAllViews();
        if (mEmptyHint != null) {
            mChatContainer.addView(mEmptyHint); // The empty-conversation hint stays first.
        }
        mToolCards.clear();
        mRunningSubAgents.clear();
        mToolStatusViews.clear();
        mToolCommandViews.clear();
        mToolDetailViews.clear();
        mToolOutputViews.clear();
        mToolOutputScrolls.clear();
        mToolResultViews.clear();
        mToolOutputBuffers.clear();
        mToolOutputDirty.clear();
        mToolOutputFlushers.clear();
        mToolItems.clear();
        mCompactionHeader = null;
        mCompactionBody = null;
        mCompactionItem = null;
        resetCurrentAssistant();
        updateEmptyHint();
        refreshContextFromService();
    }

    private void addToolCard(final String id, final String name) {
        mMainHandler.post(() -> addToolCardNow(id, name));
    }

    private void addToolCardNow(final String id, final String name) {
        if (mToolCards.containsKey(id)) {
            return;
        }
        View view = getLayoutInflater().inflate(R.layout.item_agent_tool, mChatContainer, false);
        setupToolToggle(view);
        TextView nameView = view.findViewById(R.id.agent_tool_name);
        TextView statusView = view.findViewById(R.id.agent_tool_status);
        nameView.setText(toolLabel(name));
        ((ImageView) view.findViewById(R.id.agent_tool_icon)).setImageResource(toolIcon(name));
        statusView.setText("running");
        applyToolStatusColor(statusView, "running");
        addChatView(view);
        updateEmptyHint();
        mToolCards.put(id, view);
        mToolStatusViews.put(id, statusView);
        mToolCommandViews.put(id, view.findViewById(R.id.agent_tool_command));
        mToolDetailViews.put(id, view.findViewById(R.id.agent_tool_details));
        mToolOutputViews.put(id, view.findViewById(R.id.agent_tool_output));
        mToolOutputScrolls.put(id, view.findViewById(R.id.agent_tool_output_scroll));
        mToolResultViews.put(id, view.findViewById(R.id.agent_tool_result));
        mToolOutputBuffers.computeIfAbsent(id, key -> new StringBuilder());
        mToolOutputDirty.computeIfAbsent(id, key -> new AtomicBoolean());
        AgentConversations.Item item = new AgentConversations.Item();
        item.type = "tool";
        item.name = name;
        item.status = "running";
        item.callId = id == null ? "" : id;
        mConversation.items.add(item);
        mToolItems.put(id, item);
        scrollDown();
        flushToolOutput(id);
    }

    private void updateToolCard(final String id, final String name, final String args) {
        mMainHandler.post(() -> updateToolCardNow(id, name, args));
    }

    private void updateToolCardNow(final String id, final String name, final String args) {
        TextView statusView = mToolStatusViews.get(id);
        if (statusView == null) {
            addToolCardNow(id, name);
            statusView = mToolStatusViews.get(id);
            if (statusView == null) {
                return;
            }
        }
        statusView.setText("running");
        applyToolStatusColor(statusView, "running");
        TextView commandView = mToolCommandViews.get(id);
        TextView detailView = mToolDetailViews.get(id);
        TextView outputView = mToolOutputViews.get(id);
        ScrollView outputScroll = mToolOutputScrolls.get(id);
        TextView resultView = mToolResultViews.get(id);
        StringBuilder buffer = mToolOutputBuffers.get(id);
        if (commandView != null) {
            commandView.setVisibility(View.GONE);
            commandView.setText("");
        }
        if (detailView != null) {
            detailView.setVisibility(View.GONE);
            detailView.setText("");
        }
        if (resultView != null) {
            resultView.setVisibility(View.GONE);
            resultView.setText("");
        }
        if (buffer != null) {
            synchronized (buffer) {
                if (buffer.length() == 0) {
                    if (outputView != null) {
                        outputView.setText("");
                    }
                }
            }
        } else if (outputView != null) {
            outputView.setText("");
        }
        AtomicBoolean dirty = mToolOutputDirty.get(id);
        if (dirty != null && !dirty.get()) {
            dirty.set(false);
        }
        if ("shell".equals(name) || "termux_api".equals(name)) {
            String command = extractArg(args, "command");
            if (commandView != null && !TextUtils.isEmpty(command)) {
                commandView.setText("$ " + command);
                commandView.setVisibility(View.VISIBLE);
            }
            if (outputView != null) {
                outputView.setVisibility(View.VISIBLE);
            }
            if (outputScroll != null) {
                outputScroll.setVisibility(View.VISIBLE);
            }
        } else if ("write".equals(name)) {
            String path = extractArg(args, "path");
            String content = extractArg(args, "content");
            if (commandView != null && !TextUtils.isEmpty(path)) {
                commandView.setText(path);
                commandView.setVisibility(View.VISIBLE);
            }
            if (detailView != null && !TextUtils.isEmpty(content)) {
                detailView.setText(truncate(content, 2000));
                detailView.setVisibility(View.VISIBLE);
            }
        } else if ("read".equals(name) || "list".equals(name)) {
            String path = extractArg(args, "path");
            if (commandView != null && !TextUtils.isEmpty(path)) {
                commandView.setText(path);
                commandView.setVisibility(View.VISIBLE);
            }
        } else if (com.termux.agent.core.tool.AgentTool.NAME.equals(name)) {
            // A sub-agent: its task title, the instructions it got, and its steps as they happen.
            String title = extractArg(args, "description");
            String prompt = extractArg(args, "prompt");
            if (commandView != null && !TextUtils.isEmpty(title)) {
                commandView.setText(title);
                commandView.setVisibility(View.VISIBLE);
            }
            if (detailView != null && !TextUtils.isEmpty(prompt)) {
                detailView.setText(truncate(prompt, 2000));
                detailView.setVisibility(View.VISIBLE);
            }
            if (outputView != null) {
                outputView.setVisibility(View.VISIBLE);
            }
            if (outputScroll != null) {
                outputScroll.setVisibility(View.VISIBLE);
            }
        } else if (com.termux.agent.core.tool.SubAgentsTool.NAME.equals(name)) {
            // "send sub-3: look in src/ instead", "status sub-3", "wait"…
            String summary = (extractArg(args, "action") + " " + extractArg(args, "id")).trim();
            String message = extractArg(args, "message");
            if (commandView != null && !TextUtils.isEmpty(summary)) {
                commandView.setText(TextUtils.isEmpty(message) ? summary : summary + ": " + message);
                commandView.setVisibility(View.VISIBLE);
            }
        } else if (com.termux.agent.core.tool.SecretsTool.NAME.equals(name)) {
            // "asks for SITE_PASSWORD", or "saved names".
            String secret = extractArg(args, "name");
            String summary = "request".equals(extractArg(args, "action")) && !TextUtils.isEmpty(secret)
                    ? getString(R.string.agent_secret_card_request, secret)
                    : getString(R.string.agent_secret_card_list);
            if (commandView != null) {
                commandView.setText(summary);
                commandView.setVisibility(View.VISIBLE);
            }
        } else if (com.termux.agent.core.memory.MemoryTool.NAME.equals(name)
                || com.termux.agent.core.routine.RoutinesTool.NAME.equals(name)
                || com.termux.agent.core.skill.SkillManageTool.NAME.equals(name)
                || com.termux.app.AgentConversationsTool.NAME.equals(name)
                || com.termux.app.AgentCalendarTool.NAME.equals(name)
                || com.termux.app.AgentNotificationsTool.NAME.equals(name)
                || com.termux.app.AgentAlarmTool.NAME.equals(name)) {
            // "add: Prefers short answers", "create Morning briefing · daily at 7am", "search insurance"…
            String action = extractArg(args, "action");
            String what = firstNonEmpty(extractArg(args, "name"), extractArg(args, "title"), extractArg(args, "label"),
                    extractArg(args, "content"), extractArg(args, "query"), extractArg(args, "app"), extractArg(args, "start"), extractArg(args, "from"),
                    extractArg(args, "old_text"), extractArg(args, "id"));
            String schedule = extractArg(args, "schedule");
            String summary = action + (TextUtils.isEmpty(what) ? "" : ": " + what.replace('\n', ' '))
                    + (TextUtils.isEmpty(schedule) ? "" : " · " + schedule);
            if (commandView != null && !TextUtils.isEmpty(summary)) {
                commandView.setText(summary);
                commandView.setVisibility(View.VISIBLE);
            }
        } else if ("browser".equals(name)) {
            String summary = browserSummary(args);
            if (commandView != null && !TextUtils.isEmpty(summary)) {
                commandView.setText(summary);
                commandView.setVisibility(View.VISIBLE);
            }
        } else {
            String summary = args == null ? "" : args;
            if (commandView != null && !TextUtils.isEmpty(summary)) {
                commandView.setText(truncate(summary, 200));
                commandView.setVisibility(View.VISIBLE);
            }
        }
        View card = mToolCards.get(id);
        if (card != null && commandView != null) {
            String summary = commandView.getText().toString();
            setToolSummary(card, name, (summary.startsWith("$ ") ? summary.substring(2) : summary).replace('\n', ' '));
        }
        AgentConversations.Item item = mToolItems.get(id);
        if (item != null) {
            item.args = args == null ? "" : args;
            item.detail = commandView != null && commandView.getVisibility() == View.VISIBLE
                    ? commandView.getText().toString() : "";
            item.content = detailView != null && detailView.getVisibility() == View.VISIBLE
                    ? detailView.getText().toString() : "";
        }
    }

    /** "open https://…", "click [3]", "type [2] "hello"", "eval document.title"… */
    private String browserSummary(String args) {
        String action = extractArg(args, "action");
        if (TextUtils.isEmpty(action)) {
            return args == null ? "" : truncate(args, 200);
        }
        StringBuilder sb = new StringBuilder(action);
        String ref = extractArg(args, "ref");
        String url = extractArg(args, "url");
        String text = extractArg(args, "text");
        String script = extractArg(args, "script");
        String key = extractArg(args, "key");
        String direction = extractArg(args, "direction");
        if (!TextUtils.isEmpty(url)) sb.append(' ').append(url);
        if (!TextUtils.isEmpty(ref)) sb.append(" [").append(ref).append(']');
        else if (!TextUtils.isEmpty(extractArg(args, "x"))) sb.append(' ').append(extractArg(args, "x")).append(',').append(extractArg(args, "y"));
        if (!TextUtils.isEmpty(text)) sb.append(" \"").append(truncate(text, 60)).append('"');
        if (!TextUtils.isEmpty(key)) sb.append(' ').append(key);
        if (!TextUtils.isEmpty(direction)) sb.append(' ').append(direction);
        if (!TextUtils.isEmpty(script)) sb.append(' ').append(truncate(script.replace('\n', ' '), 120));
        return sb.toString();
    }

    private String extractArg(String args, String key) {
        if (TextUtils.isEmpty(args)) {
            return "";
        }
        try {
            JsonObject object = JsonParser.parseString(args).getAsJsonObject();
            if (object.has(key) && !object.get(key).isJsonNull()) {
                return object.get(key).getAsString();
            }
        } catch (Exception ignored) {
        }
        return "";
    }

    private void appendToolOutput(final String id, final String delta) {
        if (TextUtils.isEmpty(delta)) {
            return;
        }
        final StringBuilder buffer = mToolOutputBuffers.computeIfAbsent(id, key -> new StringBuilder());
        final AtomicBoolean dirty = mToolOutputDirty.computeIfAbsent(id, key -> new AtomicBoolean());
        synchronized (buffer) {
            buffer.append(delta);
            if (buffer.length() > 8000) {
                buffer.delete(0, buffer.length() - 4000);
            }
            AgentConversations.Item item = mToolItems.get(id);
            if (item != null) {
                item.output = buffer.toString();
            }
        }
        dirty.set(true);
        Runnable flusher = mToolOutputFlushers.computeIfAbsent(id, key -> () -> flushToolOutput(key));
        mMainHandler.removeCallbacks(flusher);
        mMainHandler.postDelayed(flusher, 80);
    }

    private void flushToolOutput(final String id) {
        final StringBuilder buffer = mToolOutputBuffers.get(id);
        final AtomicBoolean dirty = mToolOutputDirty.get(id);
        final TextView outputView = mToolOutputViews.get(id);
        if (buffer == null || dirty == null || outputView == null) {
            return;
        }
        if (!dirty.compareAndSet(true, false)) {
            return;
        }
        String text;
        synchronized (buffer) {
            text = buffer.toString();
        }
        outputView.setText(text);
        ScrollView outputScroll = mToolOutputScrolls.get(id);
        if (outputScroll != null) {
            // scrollTo, not fullScroll: fullScroll moves focus, which made the chat jump.
            outputScroll.post(() -> {
                View content = outputScroll.getChildAt(0);
                if (content != null) {
                    outputScroll.scrollTo(0, Math.max(0, content.getHeight() - outputScroll.getHeight()));
                }
            });
        }
    }

    private static String firstNonEmpty(String... values) {
        for (String value : values) {
            if (!TextUtils.isEmpty(value)) {
                return value;
            }
        }
        return "";
    }

    private void finishToolCard(final String id, final String name, final String result) {
        mMainHandler.post(() -> finishToolCardNow(id, name, result));
    }

    private void finishToolCardNow(final String id, final String name, final String result) {
        Runnable flusher = mToolOutputFlushers.get(id);
        if (flusher != null) {
            mMainHandler.removeCallbacks(flusher);
        }
        AtomicBoolean dirty = mToolOutputDirty.get(id);
        if (dirty != null) {
            dirty.set(true);
        }
        flushToolOutput(id);
        TextView statusView = mToolStatusViews.get(id);
        TextView resultView = mToolResultViews.get(id);
        boolean error = isToolError(result);
        if (statusView != null) {
            statusView.setText(error ? "error" : "done");
            applyToolStatusColor(statusView, error ? "error" : "done");
            if (result != null && result.startsWith("Permission denied")) {
                statusView.setText(R.string.agent_tool_denied);
                statusView.setTextColor(ContextCompat.getColor(this, R.color.agent_text_secondary));
            }
        }
        if (resultView != null) {
            resultView.setText(displayToolResult(name, result));
            resultView.setTextColor(ContextCompat.getColor(
                    this,
                    error ? R.color.agent_error : R.color.agent_text_secondary));
            resultView.setVisibility(View.VISIBLE);
        }
        AgentConversations.Item item = mToolItems.get(id);
        if (item != null) {
            item.result = result == null ? "" : truncate(result, MAX_PERSISTED_TOOL_CHARS);
            item.status = error ? "error" : "done";
            addDocumentThumb(mToolCards.get(id), item);
            offerView(mToolCards.get(id), item);
        }
        if (mRunningSubAgents.containsKey(id) && statusView != null) {
            // Started in the background: the call returned, the sub-agent is still at work.
            statusView.setText("running");
            applyToolStatusColor(statusView, "running");
        }
    }

    /**
     * A sub-agent started or ended: while it works its card stays "running" and offers to send it
     * a message or to stop it alone.
     */
    private void showSubAgentState(final String callId, final String agentId, final String title, String state) {
        boolean running = com.termux.agent.core.SubAgents.RUNNING.equals(state);
        if (running) {
            mRunningSubAgents.put(callId, agentId);
        } else {
            mRunningSubAgents.remove(callId);
        }
        View card = mToolCards.get(callId);
        if (card == null) {
            return;
        }
        View actions = card.findViewById(R.id.agent_tool_actions);
        if (actions != null) {
            actions.setVisibility(running ? View.VISIBLE : View.GONE);
            card.findViewById(R.id.agent_tool_message).setOnClickListener(v -> promptSubAgentMessage(agentId, title));
            card.findViewById(R.id.agent_tool_stop).setOnClickListener(v -> {
                AgentService service = AgentService.getInstance();
                if (service == null || !service.stopSubAgent(agentId)) {
                    Toast.makeText(this, R.string.agent_subagent_gone, Toast.LENGTH_SHORT).show();
                }
            });
        }
        TextView statusView = mToolStatusViews.get(callId);
        if (statusView != null) {
            String status = running ? "running"
                    : com.termux.agent.core.SubAgents.FAILED.equals(state) ? "error" : "done";
            statusView.setText(status);
            applyToolStatusColor(statusView, status);
            AgentConversations.Item item = mToolItems.get(callId);
            if (item != null && !running) {
                item.status = status;
            }
        }
    }

    private void promptSubAgentMessage(final String agentId, String title) {
        final EditText input = new EditText(this);
        input.setHint(R.string.agent_subagent_message_hint);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setMaxLines(6);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(getString(R.string.agent_subagent_message_title, title))
                .setView(box)
                .setPositiveButton(R.string.agent_subagent_send, (d, w) -> {
                    String text = input.getText().toString().trim();
                    if (text.isEmpty()) {
                        return;
                    }
                    AgentService service = AgentService.getInstance();
                    if (service == null || !service.steerSubAgent(agentId, text)) {
                        Toast.makeText(this, R.string.agent_subagent_gone, Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton(R.string.agent_settings_cancel, null)
                .create();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        dialog.show();
        input.requestFocus();
    }

    /** Running rows pulse, finished rows are quiet, failed rows turn the icon and a "failed" label red. */
    private void applyToolStatusColor(TextView statusView, String status) {
        View header = (View) statusView.getParent();
        ImageView icon = header.findViewById(R.id.agent_tool_icon);
        boolean error = "error".equals(status);
        TextView name = header.findViewById(R.id.agent_tool_name);
        TextView summary = header.findViewById(R.id.agent_tool_summary);
        if ("running".equals(status)) {
            // One highlight sweeps across the tool name and its detail.
            AgentMotion.startShimmer(name, header, summary);
            AgentMotion.startShimmer(summary, header, summary);
        } else {
            AgentMotion.stopShimmer(name);
            AgentMotion.stopShimmer(summary);
        }
        statusView.setVisibility(error ? View.VISIBLE : View.GONE);
        if (error) {
            statusView.setText(R.string.agent_tool_failed);
            statusView.setTextColor(ContextCompat.getColor(this, R.color.agent_error));
        }
        if (icon != null) {
            icon.setImageTintList(ContextCompat.getColorStateList(this,
                    error ? R.color.agent_error : R.color.agent_text_tertiary));
        }
    }

    private void setToolSummary(View card, String name, String summary) {
        TextView view = card.findViewById(R.id.agent_tool_summary);
        if (view == null) {
            return;
        }
        boolean command = "shell".equals(name) || "termux_api".equals(name);
        view.setTypeface(command ? mMono : null);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, command ? 13 : 14);
        view.setText(summary == null ? "" : summary);
    }

    private static int toolIcon(String name) {
        if (name == null) {
            return R.drawable.ic_oc_tool_generic;
        }
        switch (name) {
            case "shell":
                return R.drawable.ic_oc_tool_shell;
            case "read":
                return R.drawable.ic_oc_tool_read;
            case "write":
                return R.drawable.ic_oc_tool_write;
            case "edit":
            case "patch":
                return R.drawable.ic_oc_tool_edit;
            case "list":
            case "grep":
            case "glob":
            case "search":
                return R.drawable.ic_oc_tool_search;
            case "fetch":
            case "web":
            case "webfetch":
            case "browser":
                return R.drawable.ic_oc_tool_web;
            case "todo":
            case "todowrite":
                return R.drawable.ic_oc_tool_todo;
            case "termux_api":
                return R.drawable.ic_oc_tool_api;
            case "skill":
                return R.drawable.ic_oc_tool_todo;
            case "agent":
            case "subagents":
                return R.drawable.ic_oc_tool_agent;
            default:
                return name != null && name.startsWith("mcp__") ? R.drawable.ic_oc_tool_api : R.drawable.ic_oc_tool_generic;
        }
    }

    private static String toolLabel(String name) {
        if (name == null || name.isEmpty()) {
            return "Tool";
        }
        switch (name) {
            case "shell":
                return "Shell";
            case "termux_api":
                return "Termux API";
            case "skill":
                return "Skill";
            case "agent":
                return "Sub-agent";
            case "subagents":
                return "Sub-agents";
            default:
                if (name.startsWith("mcp__")) {
                    // mcp__server__tool -> "server · tool"
                    String rest = name.substring(5);
                    int sep = rest.indexOf("__");
                    return sep > 0 ? rest.substring(0, sep).replace('_', ' ') + " · " + rest.substring(sep + 2).replace('_', ' ') : rest;
                }
                return Character.toUpperCase(name.charAt(0)) + name.substring(1).replace('_', ' ');
        }
    }

    private void setWeight(TextView view, int weight) {
        if (view == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            view.setFontVariationSettings("'wght' " + weight);
        } else if (weight >= 600) {
            view.setTypeface(view.getTypeface(), Typeface.BOLD);
        }
    }

    private void startPulse(View view) {
        if (view instanceof TextView) {
            AgentMotion.startShimmer((TextView) view, null, null); // Text gets a sweeping highlight.
            return;
        }
        if (view == null || view.getTag(R.id.agent_pulse_tag) != null || !AgentMotion.enabled(this)) {
            return;
        }
        ObjectAnimator pulse = ObjectAnimator.ofFloat(view, View.ALPHA, 1f, 0.45f);
        pulse.setDuration(900);
        pulse.setRepeatMode(ValueAnimator.REVERSE);
        pulse.setRepeatCount(ValueAnimator.INFINITE);
        pulse.start();
        view.setTag(R.id.agent_pulse_tag, pulse);
    }

    private void stopPulse(View view) {
        if (view == null) {
            return;
        }
        if (view instanceof TextView) {
            AgentMotion.stopShimmer((TextView) view);
        }
        Object tag = view.getTag(R.id.agent_pulse_tag);
        if (tag instanceof ObjectAnimator) {
            ((ObjectAnimator) tag).cancel();
        }
        view.setTag(R.id.agent_pulse_tag, null);
        view.setAlpha(1f);
    }

    private int sp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, value, getResources().getDisplayMetrics()));
    }

    private boolean isToolError(String result) {
        return result != null &&
                (result.startsWith("Error:") ||
                        result.startsWith("Permission denied") ||
                        result.startsWith("Blocked"));
    }

    private String displayToolResult(String name, String result) {
        if (result == null) {
            return "";
        }
        if ("shell".equals(name) || "termux_api".equals(name)) {
            int newline = result.indexOf('\n');
            return newline >= 0 ? result.substring(0, newline) : result;
        }
        return truncate(result, 2000);
    }

    private String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value == null ? "" : value;
        }
        return value.substring(0, maxLength) + "...";
    }

    private int contextWindowOverride() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getInt(PREF_CONTEXT_WINDOW, 0);
    }

    /** The manual override if set, otherwise the size detected from the server (0 = unknown). */
    private int contextWindow() {
        int override = contextWindowOverride();
        return override > 0 ? override : mDetectedWindow;
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Math.max(0, Integer.parseInt(value.trim()));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String formatTokens(long tokens) {
        if (tokens < 1000) {
            return String.valueOf(Math.max(0, tokens));
        }
        if (tokens < 100_000) {
            return String.format(Locale.US, "%.1fk", tokens / 1000.0);
        }
        return (tokens / 1000) + "k";
    }

    /** Re-reads the active conversation's context size from the service (e.g. after switching). */
    private void refreshContextFromService() {
        AgentService service = AgentService.getInstance();
        mContextUsed = service == null || mConversation == null
                ? -1
                : service.estimateContextTokens(mConversation.id);
        mContextExact = false;
        updateContextIndicator();
    }

    private void updateContextIndicator() {
        if (mContextRing == null) {
            return;
        }
        int window = contextWindow();
        long used = Math.max(0, mContextUsed);
        mContextRing.setFraction(window > 0 ? (float) (used / (double) window) : -1f);
    }

    private void showContextDialog() {
        long used = Math.max(0, mContextUsed);
        int window = contextWindow();
        StringBuilder message = new StringBuilder();
        message.append(mContextExact ? "" : "~").append(formatTokens(used)).append(" tokens used");
        if (window > 0) {
            message.append(" of ").append(formatTokens(window))
                    .append(" (").append(Math.round(used * 100.0 / window)).append("%)")
                    .append("\n\nThe conversation is compacted automatically at ")
                    .append(Math.round(COMPACT_THRESHOLD * 100)).append("% — older messages are "
                            + "replaced by a summary and recent turns are kept.");
        } else {
            message.append("\n\nThe server did not report the model's context size. Set it in settings to "
                    + "enable automatic compaction.");
        }
        message.append(mContextExact ? "\n\nUsage reported by the server." : "\n\nUsage estimated (≈4 characters per token).");
        if (window > 0) {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            message.append(contextWindowOverride() > 0
                    ? "\nContext window: set manually in settings."
                    : "\nContext window: detected via " + AgentContextWindows.cachedSource(this,
                    prefs.getString(PREF_BASE_URL, DEFAULT_BASE_URL), prefs.getString(PREF_MODEL, DEFAULT_MODEL)) + ".");
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle(R.string.agent_context_title)
                .setMessage(message.toString())
                .setNegativeButton(R.string.agent_context_close, null);
        if (!mRunning && used > 0) {
            builder.setPositiveButton(R.string.agent_context_compact_now,
                    (d, w) -> send(AgentService.COMPACT_COMMAND));
        }
        builder.show();
    }

    private void startCompactionCard(boolean automatic) {
        resetCurrentAssistant();
        AgentConversations.Item item = new AgentConversations.Item();
        item.type = "compaction";
        item.status = "running";
        item.detail = getString(automatic
                ? R.string.agent_compaction_running_auto
                : R.string.agent_compaction_running);
        mConversation.items.add(item);
        addCompactionCard(item, true);
        scrollDown();
    }

    private void finishCompactionCard(String header, String summary, boolean error) {
        if (mCompactionItem == null || mCompactionHeader == null) {
            startCompactionCard(false);
        }
        mCompactionItem.status = error ? "failed" : "done";
        mCompactionItem.detail = header;
        mCompactionItem.content = summary == null ? "" : summary;
        applyCompactionState(mCompactionHeader, mCompactionBody, mCompactionItem, false);
        mCompactionHeader = null;
        mCompactionBody = null;
        mCompactionItem = null;
        scrollDown();
    }

    private void addCompactionCard(AgentConversations.Item item, boolean live) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.agent_bg_preview);
        int pad = dp(10);
        card.setPadding(dp(14), pad, dp(14), pad);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, dp(6), 0, dp(6));
        card.setLayoutParams(params);

        TextView header = new TextView(this);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        header.setGravity(Gravity.CENTER_HORIZONTAL);
        card.addView(header);

        TextView body = new TextView(this);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        body.setTextColor(ContextCompat.getColor(this, R.color.agent_text_secondary));
        body.setPadding(0, dp(8), 0, 0);
        body.setVisibility(View.GONE);
        card.addView(body);

        card.setOnClickListener(v -> {
            if (!TextUtils.isEmpty(item.content)) {
                AgentMotion.setExpanded(body, !AgentMotion.isExpanded(body));
            }
        });
        applyCompactionState(header, body, item, live);
        addChatView(card);
        updateEmptyHint();
        if (live) {
            mCompactionHeader = header;
            mCompactionBody = body;
            mCompactionItem = item;
        }
    }

    private void applyCompactionState(TextView header, TextView body, AgentConversations.Item item, boolean live) {
        String icon;
        int colorRes;
        String text = item.detail;
        switch (item.status) {
            case "done":
                icon = "✓ ";
                colorRes = R.color.agent_text_secondary;
                break;
            case "failed":
                icon = "✕ ";
                colorRes = R.color.agent_error;
                break;
            default:
                // Not live: restored from disk but never finished (app was killed mid-compaction).
                icon = live ? "⟳ " : "✕ ";
                colorRes = live ? R.color.agent_warning : R.color.agent_text_secondary;
                if (!live) {
                    text = getString(R.string.agent_compaction_interrupted);
                }
                break;
        }
        boolean hasSummary = !TextUtils.isEmpty(item.content);
        header.setText(icon + text + (hasSummary ? "\n" + getString(R.string.agent_compaction_tap_hint) : ""));
        header.setTextColor(ContextCompat.getColor(this, colorRes));
        if (hasSummary) {
            mMarkwon.setMarkdown(body, item.content);
        }
    }

    /** Pressed-state ripple over a picture or file chip (foregrounds on plain views need API 23). */
    private void setPressForeground(View view) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            view.setForeground(ContextCompat.getDrawable(this, R.drawable.agent_fg_press));
        }
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    // ---- Text to speech ----

    private boolean autoReadEnabled() {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getBoolean(AgentPrefs.TTS_AUTO_READ, false)
                && mTts.isReady();
    }

    private void setupMessageActions(View view, AgentConversations.Item item) {
        View actions = view.findViewById(R.id.agent_message_actions);
        if (actions == null) {
            return;
        }
        actions.setVisibility(TextUtils.isEmpty(item.content) ? View.GONE : View.VISIBLE);
        view.findViewById(R.id.agent_message_speak).setOnClickListener(v -> {
            if (mTts.speakingKey() == view) {
                mTts.stop();
                mSpeechFeeder = null;
                return;
            }
            if (!mTts.isReady()) {
                setStatus(getString(R.string.agent_tts_not_ready));
                return;
            }
            mSpeechFeeder = null;
            mTts.speak(item.content, view);
        });
        view.findViewById(R.id.agent_message_copy).setOnClickListener(v -> {
            android.content.ClipboardManager clipboard =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (clipboard != null) {
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("message", item.content));
                setStatus(getString(R.string.agent_copied));
            }
        });
    }

    private void onTtsStateChanged() {
        String error = mTts.takeError();
        if (error != null) {
            setStatus(error);
        } else if (mTts.isLoadingEngine()) {
            setStatus(getString(R.string.agent_tts_loading));
        }
        Object key = mTts.speakingKey();
        View speaking = key instanceof View ? (View) key : null;
        if (speaking != mShownSpeakingView) {
            setSpeakIcon(mShownSpeakingView, false);
            setSpeakIcon(speaking, true);
            mShownSpeakingView = speaking;
        }
    }

    // ---- dictation ----

    private void toggleDictation() {
        AgentStt.State state = mStt.state();
        if (state == AgentStt.State.LISTENING) {
            mStt.stop();
            return;
        }
        if (state == AgentStt.State.FINISHING) {
            mStt.cancel();
            return;
        }
        if (!mStt.isReady()) {
            if (mStt.downloadingId() != null) {
                onSttStateChanged();
                return;
            }
            final AgentStt.Model model = AgentStt.model(mStt.selectedModelId());
            new AlertDialog.Builder(this)
                    .setTitle(R.string.agent_dictate_setup_title)
                    .setMessage(getString(R.string.agent_dictate_setup_message, model.title, model.sizeMb))
                    .setPositiveButton(R.string.agent_settings_voice_download, (d, w) -> mStt.download(model.id))
                    .setNeutralButton(R.string.agent_settings, (d, w) ->
                            startActivity(new android.content.Intent(this, AgentSettingsActivity.class)))
                    .setNegativeButton(R.string.agent_settings_cancel, null)
                    .show();
            return;
        }
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQUEST_MICROPHONE);
            return;
        }
        mTts.stop(); // Don't transcribe our own voice.
        if (mStt.start()) {
            setStatus(getString(R.string.agent_dictate_listening));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_PHONE_ACCESS) {
            Runnable done = mPhoneAccessDone;
            mPhoneAccessDone = null;
            if (done != null) {
                done.run();
            }
        }
        if (requestCode == REQUEST_MICROPHONE) {
            if (grantResults.length > 0 && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                toggleDictation();
            } else {
                setStatus(getString(R.string.agent_dictate_permission_denied));
            }
        }
    }

    /** Inserts a dictated phrase at the cursor, with a space before it when needed. */
    private void insertDictation(String text) {
        if (mPromptInput == null || TextUtils.isEmpty(text)) {
            return;
        }
        android.text.Editable editable = mPromptInput.getText();
        int start = Math.max(0, mPromptInput.getSelectionStart());
        int end = Math.max(start, mPromptInput.getSelectionEnd());
        String insert = text;
        if (start > 0 && !Character.isWhitespace(editable.charAt(start - 1))) {
            insert = " " + insert;
        }
        if (end < editable.length() && !Character.isWhitespace(editable.charAt(end))) {
            insert = insert + " ";
        }
        editable.replace(start, end, insert);
        mPromptInput.setSelection(Math.min(editable.length(), start + insert.length()));
    }

    private void onSttStateChanged() {
        if (mMicButton == null) {
            return;
        }
        String error = mStt.takeError();
        AgentStt.State state = mStt.state();
        if (error != null) {
            setStatus(error);
        } else if (mStt.downloadingId() != null) {
            float p = mStt.downloadProgress();
            setStatus(getString(R.string.agent_dictate_downloading, Math.round(Math.max(0, p) * 100)));
        } else if (state != AgentStt.State.IDLE && mStt.isLoading()) {
            setStatus(getString(R.string.agent_dictate_loading));
        } else if (state == AgentStt.State.FINISHING) {
            setStatus(getString(R.string.agent_dictate_transcribing));
        }
        if (state == mShownSttState) {
            return;
        }
        mShownSttState = state;
        boolean listening = state == AgentStt.State.LISTENING;
        boolean active = state != AgentStt.State.IDLE;
        mMicButton.setImageResource(listening ? R.drawable.ic_oc_stop : R.drawable.ic_oc_mic);
        mMicButton.setBackgroundResource(listening ? R.drawable.agent_bg_stop_button : R.drawable.agent_bg_icon_button);
        mMicButton.setImageTintList(ContextCompat.getColorStateList(this,
                listening ? R.color.agent_send_fg : active ? R.color.agent_text : R.color.agent_text_secondary));
        mMicButton.setContentDescription(getString(active ? R.string.agent_dictate_stop : R.string.agent_dictate));
        mPromptInput.setHint(listening ? R.string.agent_dictate_listening_hint
                : active ? R.string.agent_dictate_transcribing : R.string.agent_prompt_hint);
        mMainHandler.removeCallbacks(mMicLevel);
        if (listening) {
            mMainHandler.post(mMicLevel);
        } else {
            mMicButton.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
        }
        if (state == AgentStt.State.FINISHING) {
            startPulse(mMicButton);
        } else {
            stopPulse(mMicButton);
        }
    }

    private void setSpeakIcon(View message, boolean speaking) {
        if (message == null) {
            return;
        }
        ImageButton button = message.findViewById(R.id.agent_message_speak);
        if (button == null) {
            return;
        }
        button.setImageResource(speaking ? R.drawable.ic_oc_stop : R.drawable.ic_oc_speak);
        button.setImageTintList(ContextCompat.getColorStateList(this,
                speaking ? R.color.agent_text : R.color.agent_text_tertiary));
        button.setContentDescription(getString(speaking ? R.string.agent_menu_stop_speaking : R.string.agent_speak));
        if (speaking) {
            startPulse(button);
        } else {
            stopPulse(button);
        }
    }


    /**
     * Keeps the newest content in view, unless the user scrolled up to read. The scroll view also
     * re-pins after each layout pass, so text that is still being laid out ends up visible.
     */
    private void scrollDown() {
        if (mPrependIndex >= 0) {
            return;
        }
        mScrollView.scrollToEndIfFollowing();
    }

    private final Runnable mHideStatus = () -> {
        if (!mRunning && mStatusText != null) {
            mStatusText.setVisibility(View.GONE);
        }
    };

    /** The animated dots before the status line, while the agent runs. */
    private void showStatusDots(boolean show) {
        if (mStatusDots != null) {
            mStatusDots.setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    /** While running: a pulsing "Working" line. Otherwise short messages that fade after 3s. */
    private void setStatus(final String text) {
        mMainHandler.post(() -> {
            mMainHandler.removeCallbacks(mHideStatus);
            boolean quiet = TextUtils.isEmpty(text)
                    || text.equals(getString(R.string.agent_status_idle))
                    || text.equals(getString(R.string.agent_status_done));
            if (mRunning) {
                mStatusText.setText(quiet ? getString(R.string.agent_status_running) : text);
                mStatusText.setVisibility(View.VISIBLE);
                showStatusDots(true);
                return;
            }
            showStatusDots(false);
            if (quiet) {
                mStatusText.setVisibility(View.GONE);
            } else {
                mStatusText.setText(text);
                mStatusText.setVisibility(View.VISIBLE);
                mMainHandler.postDelayed(mHideStatus, 3000);
            }
        });
    }

    private void updateSendButton() {
        if (mSendButton == null) {
            return;
        }
        boolean ready = (mPromptInput != null && mPromptInput.getText().toString().trim().length() > 0)
                || !mPendingAttachments.isEmpty();
        boolean typed = mPromptInput != null && mPromptInput.getText().toString().trim().length() > 0;
        int state = mRunning ? (typed ? 3 : 2) : ready ? 1 : 0;
        if (state == mSendState) {
            return;
        }
        boolean animate = mSendState >= 0 && AgentMotion.enabled(this);
        mSendState = state;
        applySendButtonState();
        if (animate) {
            // A short "pop" as the button changes between empty, send and stop.
            mSendButton.animate().cancel();
            mSendButton.setScaleX(0.78f);
            mSendButton.setScaleY(0.78f);
            mSendButton.animate().scaleX(1f).scaleY(1f).setDuration(220)
                    .setInterpolator(new android.view.animation.OvershootInterpolator(1.2f)).start();
        }
    }

    private void applySendButtonState() {
        boolean steering = mRunning && mPromptInput != null && mPromptInput.getText().toString().trim().length() > 0;
        if (steering) {
            // Text typed while the agent works is sent to it; with the box empty the button stops it.
            mSendButton.setEnabled(true);
            mSendButton.setImageResource(R.drawable.ic_oc_send);
            mSendButton.setContentDescription(getString(R.string.agent_steer));
            mSendButton.setBackgroundResource(R.drawable.agent_bg_send_button);
            mSendButton.setImageTintList(ContextCompat.getColorStateList(this, R.color.agent_send_fg));
            return;
        }
        if (mRunning) {
            mSendButton.setEnabled(true);
            mSendButton.setBackgroundResource(R.drawable.agent_bg_stop_button);
            mSendButton.setImageResource(R.drawable.ic_oc_stop);
            mSendButton.setImageTintList(ContextCompat.getColorStateList(this, R.color.agent_background));
            mSendButton.setContentDescription(getString(R.string.agent_stop));
            return;
        }
        boolean hasText = (mPromptInput != null && mPromptInput.getText().toString().trim().length() > 0)
                || !mPendingAttachments.isEmpty();
        mSendButton.setEnabled(hasText);
        mSendButton.setImageResource(R.drawable.ic_oc_send);
        mSendButton.setContentDescription(getString(R.string.agent_send));
        if (hasText) {
            mSendButton.setBackgroundResource(R.drawable.agent_bg_send_button);
            mSendButton.setImageTintList(ContextCompat.getColorStateList(this, R.color.agent_send_fg));
        } else {
            mSendButton.setBackground(null);
            mSendButton.setImageTintList(ContextCompat.getColorStateList(this, R.color.agent_text_tertiary));
        }
    }

    private void setRunningUi(final boolean running) {
        mMainHandler.post(() -> {
            updateSendButton();
            mModeButton.setEnabled(!running);
            mModeButton.setAlpha(running ? 0.5f : 1f);
            if (running) {
                setStatus(getString(R.string.agent_status_running));
            } else {
                showStatusDots(false);
            }
        });
    }
}
