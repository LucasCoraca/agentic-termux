package com.termux.app.browser;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * The browser the agent drives: one WebView for the whole process, so it keeps working while the
 * app is closed. It has a fixed viewport (the page always lays out at the same size) and is shown
 * scaled in whichever host is visible: the full-screen panel, the floating window, or none.
 *
 * <p>Page operations are called from the agent's thread and run on the main thread.
 */
public final class AgentBrowser {

    public enum Mode { HIDDEN, FULL, FLOAT }

    public interface Listener {
        /** URL, title, loading state, mode or last agent action changed. Main thread. */
        void onBrowserChanged();
    }

    /** Draws where the agent tapped, in viewport pixels. */
    interface TapListener {
        void onAgentTap(float x, float y);
    }

    private static final int CONSOLE_MAX = 200;
    /** The main agent's browser. */
    private static AgentBrowser sMain;
    /** Sub-agents' browsers, by agent id, oldest first. */
    private static final java.util.Map<String, AgentBrowser> sAgents = new java.util.LinkedHashMap<>();
    /** The browser the screen shows (main thread changes it). */
    private static volatile AgentBrowser sShown;
    /** Null for the main agent's browser. */
    private final String mAgentId;
    private final String mLabel;
    /** Its sub-agent finished; it goes away once the user stops looking at it. */
    private volatile boolean mEnded;

    private final Context mContext;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    /** UI listeners, shared: they hear about whichever browser changed and read the shown one. */
    private static final List<Listener> mListeners = new CopyOnWriteArrayList<>();
    /** Console, network, download and upload lines, newest last, with the page they belong to. */
    private final ArrayDeque<LogEntry> mConsole = new ArrayDeque<>();
    private long mLogSeq;
    /** The newest line already reported with a snapshot. */
    private long mLogReported;
    /** Counts main-frame navigations; lines of older pages are left out by default. */
    private int mPageNumber;
    /** Hosts whose self-signed certificate was accepted (localhost only). */
    private final java.util.Set<String> mTrustedHosts = new java.util.HashSet<>();
    /** Files the agent chose for the next file chooser the page opens. */
    private volatile Uri[] mPendingUploads;
    private volatile boolean mUploadConsumed;
    /** Shows the system file picker for the user; set while the agent screen is visible. */
    private static volatile FileChooser mFileChooser;
    private final java.util.concurrent.ExecutorService mDownloads = java.util.concurrent.Executors.newSingleThreadExecutor();
    /** One-time keys for blob: downloads handed back by the page's JavaScript. */
    private final java.util.Set<String> mBlobTokens = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private volatile boolean mDesktop;

    private static final class LogEntry {
        final long seq;
        final int page;
        final String line;
        final boolean notable;

        LogEntry(long seq, int page, String line, boolean notable) {
            this.seq = seq;
            this.page = page;
            this.line = line;
            this.notable = notable;
        }
    }

    /** Shows the system file picker; the activity sets one. */
    public interface FileChooser {
        void show(android.webkit.ValueCallback<Uri[]> callback, WebChromeClient.FileChooserParams params);
    }
    /** Page size in pixels; the agent can change it ({@link #setViewportCss}). */
    private volatile int mViewportWidth;
    private volatile int mViewportHeight;
    /** The page size that fits the full-screen panel, used unless the agent set one. */
    private int mDefaultWidth;
    private int mDefaultHeight;
    private boolean mCustomViewport;

    private WebView mWebView;
    private ViewGroup mHost;
    private TapListener mTapListener;
    private Mode mMode = Mode.HIDDEN;
    /** The window the globe button reopens. */
    private Mode mLastShown = Mode.FULL;

    private volatile boolean mLoading;
    private volatile int mProgress = 100;
    private volatile String mUrl = "";
    private volatile String mTitle = "";
    private volatile String mLoadError;
    private volatile String mLastAction = "";
    private volatile long mLastActionAt;

    /** The browser the screen shows: the main agent's, or a sub-agent's the user switched to. */
    public static synchronized AgentBrowser get(Context context) {
        main(context);
        return sShown;
    }

    /** The main agent's browser. */
    public static synchronized AgentBrowser main(Context context) {
        if (sMain == null) {
            sMain = new AgentBrowser(context.getApplicationContext(), null, null);
            sShown = sMain;
        }
        return sMain;
    }

    /** A sub-agent's own browser (its own page and history), made on first use. */
    public static synchronized AgentBrowser forAgent(Context context, String agentId, String label) {
        main(context);
        AgentBrowser b = sAgents.get(agentId);
        if (b == null) {
            b = new AgentBrowser(context.getApplicationContext(), agentId, label);
            sAgents.put(agentId, b);
        }
        return b;
    }

    /** The browsers the user can switch between: the main one, then sub-agents' with a page. */
    public static synchronized List<AgentBrowser> switchable() {
        List<AgentBrowser> list = new java.util.ArrayList<>();
        if (sMain != null) {
            list.add(sMain);
        }
        for (AgentBrowser b : sAgents.values()) {
            if (b.hasPage() || b == sShown) {
                list.add(b);
            }
        }
        return list;
    }

    /** A sub-agent finished: its browser is freed, now or when the user stops looking at it. */
    public static void agentFinished(String agentId) {
        AgentBrowser b;
        synchronized (AgentBrowser.class) {
            b = sAgents.get(agentId);
        }
        if (b == null) {
            return;
        }
        b.mEnded = true;
        b.mMain.post(() -> {
            if (sShown != b) {
                b.dispose();
            }
            b.changed();
        });
    }

    /** "Main agent" or the sub-agent's task. */
    public String label() {
        return mAgentId == null ? mContext.getString(com.termux.R.string.agent_browser_main) : mLabel;
    }

    public boolean isMain() {
        return mAgentId == null;
    }

    public boolean ended() {
        return mEnded;
    }

    /** Shows this browser in the screen's browser window instead of the current one. Main thread. */
    public void show() {
        AgentBrowser old;
        synchronized (AgentBrowser.class) {
            old = sShown;
            if (old == this || (mAgentId != null && !sAgents.containsKey(mAgentId))) {
                return;
            }
            sShown = this;
        }
        ViewGroup host = old.mHost;
        TapListener tap = old.mTapListener;
        if (host != null) {
            old.release(host);
        }
        mMode = old.mMode;
        mLastShown = old.mLastShown;
        old.mMode = Mode.HIDDEN;
        if (host != null) {
            attach(host, tap);
        }
        if (old.mEnded) {
            old.dispose();
        }
        changed();
    }

    /** Frees a finished sub-agent's browser. Main thread. */
    private void dispose() {
        synchronized (AgentBrowser.class) {
            if (mAgentId == null || sShown == this) {
                return;
            }
            sAgents.remove(mAgentId);
        }
        if (mWebView != null) {
            if (mHost != null) {
                mHost.removeView(mWebView);
                mHost = null;
            }
            mWebView.destroy();
            mWebView = null;
        }
        mDownloads.shutdown();
    }

    private AgentBrowser(Context context, String agentId, String label) {
        mContext = context;
        mAgentId = agentId;
        mLabel = label;
        android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
        int w = Math.min(dm.widthPixels, dm.heightPixels);
        int h = Math.max(dm.widthPixels, dm.heightPixels);
        // A phone-shaped page: the screen width, and its height minus the bars around the panel,
        // until the panel measures itself (fitDefaultViewport).
        android.content.SharedPreferences prefs = prefs();
        mDefaultWidth = prefs.getInt("browser_viewport_w", w);
        mDefaultHeight = prefs.getInt("browser_viewport_h", Math.max(w, h - Math.round(200 * dm.density)));
        mViewportWidth = mDefaultWidth;
        mViewportHeight = mDefaultHeight;
    }

    private android.content.SharedPreferences prefs() {
        return mContext.getSharedPreferences("agent_browser", Context.MODE_PRIVATE);
    }

    private float density() {
        return mContext.getResources().getDisplayMetrics().density;
    }

    /** Viewport in CSS pixels, "390×844". */
    public String viewportCss() {
        return Math.round(mViewportWidth / density()) + "×" + Math.round(mViewportHeight / density());
    }

    /**
     * Sets the page size in CSS pixels (what media queries see), like resizing a browser
     * window; {@code width <= 0} goes back to the size that fits the screen.
     */
    void setViewportCss(int width, int height) throws Exception {
        onMain(() -> {
            if (width <= 0 || height <= 0) {
                mCustomViewport = false;
                applyViewport(mDefaultWidth, mDefaultHeight);
            } else {
                mCustomViewport = true;
                applyViewport(Math.round(width * density()), Math.round(height * density()));
            }
            return null;
        }, 5000);
    }

    /** The full-screen panel's page area: the default page size, so the page fills it. Main thread. */
    void fitDefaultViewport(int width, int height) {
        android.util.DisplayMetrics dm = mContext.getResources().getDisplayMetrics();
        // Ignore the panel squeezed by the keyboard, and tiny differences.
        if (width <= 0 || height < Math.max(dm.widthPixels, dm.heightPixels) * 0.55f
                || (Math.abs(width - mDefaultWidth) < 4 && Math.abs(height - mDefaultHeight) < 4)) {
            return;
        }
        mDefaultWidth = width;
        mDefaultHeight = height;
        prefs().edit().putInt("browser_viewport_w", width).putInt("browser_viewport_h", height).apply();
        if (!mCustomViewport) {
            applyViewport(width, height);
        }
    }

    private void applyViewport(int width, int height) {
        if (width == mViewportWidth && height == mViewportHeight) {
            return;
        }
        mViewportWidth = width;
        mViewportHeight = height;
        if (mWebView != null) {
            if (mHost != null) {
                // Re-attach rather than only relayout: a WebView resized in place can keep
                // showing a stale, dimmed frame. BrowserViewport measures it at the new size.
                ViewGroup host = mHost;
                host.removeView(mWebView);
                host.addView(mWebView, 0, new ViewGroup.LayoutParams(width, height));
            } else {
                layoutOffscreen(mWebView);
            }
        }
        changed();
    }

    // ---- State for the UI -------------------------------------------------------------------

    public void addListener(Listener l) {
        mListeners.add(l);
    }

    public void removeListener(Listener l) {
        mListeners.remove(l);
    }

    private void changed() {
        mMain.post(() -> {
            for (Listener l : mListeners) {
                l.onBrowserChanged();
            }
        });
    }

    public Mode mode() {
        return mMode;
    }

    /** Whether a page was opened, so the UI offers to show the browser. */
    public boolean hasPage() {
        String url = mUrl;
        return url != null && !url.isEmpty() && !"about:blank".equals(url);
    }

    public String url() {
        return mUrl;
    }

    public String title() {
        return mTitle;
    }

    public boolean loading() {
        return mLoading;
    }

    public int progress() {
        return mProgress;
    }

    /** What the agent did last ("click [3]"), or "" when it has been idle for a while. */
    public String lastAction() {
        return SystemClock.uptimeMillis() - mLastActionAt < 4000 ? mLastAction : "";
    }

    int viewportWidth() {
        return mViewportWidth;
    }

    int viewportHeight() {
        return mViewportHeight;
    }

    void action(String what) {
        mLastAction = what;
        mLastActionAt = SystemClock.uptimeMillis();
        changed();
        // Clear the label once it is stale.
        mMain.postDelayed(this::changed, 4100);
    }

    // ---- Hosts and modes (main thread) ------------------------------------------------------

    /** Which browser window the agent screen shows. Main thread. */
    public void setMode(Mode mode) {
        if (mMode == mode) {
            return;
        }
        mMode = mode;
        if (mode != Mode.HIDDEN) {
            mLastShown = mode;
        } else if (mEnded && sMain != null) {
            // The user closed a finished sub-agent's browser: back to the main one, freeing it.
            mMain.post(sMain::show);
        }
        changed();
    }

    /** The window to reopen: the last one shown, full screen at first. */
    public Mode lastShownMode() {
        return mLastShown;
    }

    /** Puts the WebView in {@code host} (a {@link BrowserViewport}); it leaves any other host. */
    void attach(ViewGroup host, TapListener tapListener) {
        WebView w = webView();
        if (mHost == host) {
            return;
        }
        ViewGroup parent = (ViewGroup) w.getParent();
        if (parent != null) {
            parent.removeView(w);
        }
        mHost = host;
        mTapListener = tapListener;
        host.addView(w, 0, new ViewGroup.LayoutParams(mViewportWidth, mViewportHeight));
    }

    /** {@code host} is going away: the WebView keeps running off screen. */
    void release(ViewGroup host) {
        if (mHost != host || mWebView == null) {
            return;
        }
        host.removeView(mWebView);
        mHost = null;
        mTapListener = null;
        layoutOffscreen(mWebView);
    }

    private void layoutOffscreen(WebView w) {
        w.measure(View.MeasureSpec.makeMeasureSpec(mViewportWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(mViewportHeight, View.MeasureSpec.EXACTLY));
        w.layout(0, 0, mViewportWidth, mViewportHeight);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private WebView webView() {
        if (mWebView != null) {
            return mWebView;
        }
        WebView w = new WebView(mContext);
        WebSettings s = w.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setBuiltInZoomControls(true);
        s.setDisplayZoomControls(false);
        s.setSupportMultipleWindows(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        w.setBackgroundColor(Color.WHITE);
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            try {
                androidx.webkit.WebViewCompat.addDocumentStartJavaScript(w, BrowserScripts.CONSOLE_HOOK,
                        java.util.Collections.singleton("*"));
            } catch (RuntimeException ignored) {
                // Console objects then arrive as the page formats them.
            }
        }
        w.addJavascriptInterface(new Bridge(), "AgentBrowserBridge");
        w.setDownloadListener((url, userAgent, contentDisposition, mimeType, length) ->
                download(url, userAgent, contentDisposition, mimeType));
        w.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String scheme = request.getUrl().getScheme();
                // Only web pages; intent:, market:, tel: and the like would leave the browser.
                return scheme == null || !(scheme.equals("http") || scheme.equals("https")
                        || scheme.equals("file") || scheme.equals("about") || scheme.equals("data"));
            }

            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                synchronized (mConsole) {
                    mPageNumber++;
                }
                log("── page: " + url + " ──", false);
                mLoading = true;
                mLoadError = null;
                mUrl = url;
                changed();
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                mLoading = false;
                mUrl = url;
                String title = view.getTitle();
                mTitle = title == null ? "" : title;
                changed();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame()) {
                    mLoadError = error.getDescription() + " (" + error.getErrorCode() + ")";
                } else {
                    log("[network] failed " + request.getMethod() + " " + request.getUrl() + ": " + error.getDescription(), true);
                }
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, android.webkit.WebResourceResponse response) {
                String url = request.getUrl().toString();
                if (url.endsWith("/favicon.ico")) {
                    return; // browsers ask for it on every site; its absence is noise
                }
                String reason = response.getReasonPhrase();
                log("[network] " + response.getStatusCode() + (reason == null || reason.isEmpty() ? "" : " " + reason)
                        + " " + request.getMethod() + " " + url + (request.isForMainFrame() ? " (the page)" : ""), true);
            }

            @Override
            public void onReceivedSslError(WebView view, android.webkit.SslErrorHandler handler, android.net.http.SslError error) {
                String host = Uri.parse(error.getUrl()).getHost();
                if (isLocalHost(host)) {
                    // Dev servers on this device often use self-signed certificates.
                    synchronized (mTrustedHosts) {
                        if (mTrustedHosts.add(host)) {
                            log("[network] accepted the self-signed certificate of " + host + " (allowed for localhost only)", false);
                        }
                    }
                    handler.proceed();
                    return;
                }
                handler.cancel();
                log("[network] certificate error for " + error.getUrl() + " (" + sslReason(error) + "); not loaded", true);
                if (error.getUrl() != null && error.getUrl().equals(mUrl)) {
                    mLoadError = "certificate error: " + sslReason(error);
                }
            }
        });
        w.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                String level = m.messageLevel() == ConsoleMessage.MessageLevel.TIP ? "info"
                        : m.messageLevel() == ConsoleMessage.MessageLevel.WARNING ? "warn"
                        : m.messageLevel().name().toLowerCase(java.util.Locale.ROOT);
                String message = m.message() == null ? "" : m.message();
                if (message.startsWith("\u2063")) {
                    // Formatted by CONSOLE_HOOK, which added the caller's location.
                    log("[" + level + "] " + message.substring(1), "error".equals(level));
                    return true;
                }
                String source = m.sourceId() == null ? "" : Uri.parse(m.sourceId()).getLastPathSegment();
                log("[" + level + "] " + message
                        + (source == null || source.isEmpty() ? "" : " (" + source + ":" + m.lineNumber() + ")"), "error".equals(level));
                return true;
            }

            @Override
            public boolean onShowFileChooser(WebView view, android.webkit.ValueCallback<Uri[]> callback, FileChooserParams params) {
                Uri[] pending = mPendingUploads;
                if (pending != null) {
                    // The agent's upload action: answer with its files.
                    mPendingUploads = null;
                    mUploadConsumed = true;
                    callback.onReceiveValue(pending);
                    return true;
                }
                FileChooser chooser = mFileChooser;
                if (chooser != null && mHost != null) {
                    chooser.show(callback, params);
                    return true;
                }
                log("[upload] the page asked for a file; the agent can give one with the upload action", true);
                callback.onReceiveValue(null);
                return true;
            }

            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                mProgress = newProgress;
                changed();
            }

            @Override
            public void onReceivedTitle(WebView view, String title) {
                mTitle = title == null ? "" : title;
                changed();
            }

            // No dialogs from a background WebView: record them and answer for the page.
            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                log("[alert] " + message, true);
                result.confirm();
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                log("[confirm] " + message + " (answered OK)", true);
                result.confirm();
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, JsPromptResult result) {
                log("[prompt] " + message + " (answered with the default)", true);
                result.confirm(defaultValue == null ? "" : defaultValue);
                return true;
            }
        });
        layoutOffscreen(w);
        mWebView = w;
        return w;
    }

    private void log(String line, boolean notable) {
        synchronized (mConsole) {
            mConsole.addLast(new LogEntry(++mLogSeq, mPageNumber, line, notable));
            while (mConsole.size() > CONSOLE_MAX) {
                mConsole.removeFirst();
            }
        }
    }

    /**
     * The log of the current page, or of every page kept ({@code all}). Lines are console
     * messages, failed requests, downloads and dialogs.
     */
    String consoleLog(boolean all) {
        StringBuilder sb = new StringBuilder();
        synchronized (mConsole) {
            for (LogEntry e : mConsole) {
                if (all || e.page == mPageNumber) {
                    sb.append(e.line).append('\n');
                }
            }
            mLogReported = mLogSeq;
        }
        return sb.toString();
    }

    /** Errors, failed requests, downloads and dialogs not reported yet; marks them reported. */
    String takeNotable() {
        StringBuilder sb = new StringBuilder();
        synchronized (mConsole) {
            for (LogEntry e : mConsole) {
                if (e.seq > mLogReported && e.notable) {
                    sb.append(e.line).append('\n');
                }
            }
            mLogReported = mLogSeq;
        }
        return sb.toString();
    }

    static boolean isLocalHost(String host) {
        return host != null && (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1")
                || host.equals("[::1]") || host.equals("0.0.0.0") || host.endsWith(".localhost"));
    }

    private static String sslReason(android.net.http.SslError error) {
        switch (error.getPrimaryError()) {
            case android.net.http.SslError.SSL_UNTRUSTED: return "untrusted certificate";
            case android.net.http.SslError.SSL_EXPIRED: return "expired certificate";
            case android.net.http.SslError.SSL_IDMISMATCH: return "certificate for another host";
            case android.net.http.SslError.SSL_NOTYETVALID: return "certificate not valid yet";
            case android.net.http.SslError.SSL_DATE_INVALID: return "invalid certificate date";
            default: return "invalid certificate";
        }
    }

    // ---- Files: uploads and downloads ------------------------------------------------------

    /** The activity's picker, used when the user (not the agent) clicks a file input. */
    public void setFileChooser(FileChooser chooser) {
        mFileChooser = chooser;
    }

    public void clearFileChooser(FileChooser chooser) {
        if (mFileChooser == chooser) {
            mFileChooser = null;
        }
    }

    /** The next file chooser the page opens gets {@code files} (null cancels). */
    void setPendingUploads(Uri[] files) {
        mUploadConsumed = false;
        mPendingUploads = files;
    }

    boolean uploadConsumed() {
        return mUploadConsumed;
    }

    /** Whether the page took the pending files; clears them if not. */
    boolean takeUploadConsumed() {
        boolean consumed = mUploadConsumed;
        mPendingUploads = null;
        mUploadConsumed = false;
        return consumed;
    }

    /** Where downloads go: ~/Downloads. */
    public static java.io.File downloadDir() {
        return new java.io.File(com.termux.shared.termux.TermuxConstants.TERMUX_HOME_DIR_PATH, "Downloads");
    }

    private void download(String url, String userAgent, String contentDisposition, String mimeType) {
        String name = android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType);
        if (url.startsWith("blob:")) {
            // Only the page can read its blobs: it sends the bytes back through the bridge.
            String token = java.util.UUID.randomUUID().toString();
            mBlobTokens.add(token);
            log("[download] started " + name, false);
            mMain.post(() -> webView().evaluateJavascript(BrowserScripts.saveBlob(url, token, name), null));
            return;
        }
        log("[download] started " + name + " from " + url, false);
        mDownloads.execute(() -> {
            try {
                java.io.File target = uniqueFile(name);
                if (url.startsWith("data:")) {
                    writeDataUrl(url, target);
                } else {
                    java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                    c.setInstanceFollowRedirects(true);
                    c.setConnectTimeout(20000);
                    c.setReadTimeout(60000);
                    if (userAgent != null) c.setRequestProperty("User-Agent", userAgent);
                    String cookies = android.webkit.CookieManager.getInstance().getCookie(url);
                    if (cookies != null) c.setRequestProperty("Cookie", cookies);
                    int code = c.getResponseCode();
                    if (code >= 400) {
                        throw new java.io.IOException("HTTP " + code);
                    }
                    try (java.io.InputStream in = c.getInputStream();
                         java.io.OutputStream out = new java.io.FileOutputStream(target)) {
                        byte[] buf = new byte[64 * 1024];
                        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                    } finally {
                        c.disconnect();
                    }
                }
                log("[download] saved " + target.getAbsolutePath() + " (" + target.length() + " bytes)", true);
            } catch (Exception e) {
                log("[download] failed " + name + ": " + e.getMessage(), true);
            }
            changed();
        });
    }

    private static java.io.File uniqueFile(String name) throws java.io.IOException {
        java.io.File dir = downloadDir();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new java.io.IOException("cannot create " + dir);
        }
        String safe = name.replaceAll("[/\\\\:*?\"<>|\\x00-\\x1f]", "_");
        if (safe.isEmpty() || safe.startsWith(".")) safe = "download" + safe;
        int dot = safe.lastIndexOf('.');
        String base = dot > 0 ? safe.substring(0, dot) : safe, ext = dot > 0 ? safe.substring(dot) : "";
        java.io.File f = new java.io.File(dir, safe);
        for (int i = 1; f.exists(); i++) {
            f = new java.io.File(dir, base + " (" + i + ")" + ext);
        }
        return f;
    }

    private static void writeDataUrl(String url, java.io.File target) throws java.io.IOException {
        int comma = url.indexOf(',');
        if (comma < 0) throw new java.io.IOException("bad data: URL");
        String meta = url.substring(5, comma);
        String data = url.substring(comma + 1);
        byte[] bytes = meta.endsWith(";base64") ? Base64.decode(data, Base64.DEFAULT)
                : Uri.decode(data).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        try (java.io.OutputStream out = new java.io.FileOutputStream(target)) {
            out.write(bytes);
        }
    }

    /** What page JavaScript may call: only hand back a blob download this app asked for. */
    private final class Bridge {
        @android.webkit.JavascriptInterface
        public void saveDataUrl(String token, String name, String dataUrl) {
            if (token == null || !mBlobTokens.remove(token)) {
                return;
            }
            mDownloads.execute(() -> {
                try {
                    if (dataUrl == null || dataUrl.isEmpty()) throw new java.io.IOException("the page could not read it");
                    java.io.File target = uniqueFile(name == null ? "download" : name);
                    writeDataUrl(dataUrl, target);
                    log("[download] saved " + target.getAbsolutePath() + " (" + target.length() + " bytes)", true);
                } catch (Exception e) {
                    log("[download] failed " + name + ": " + e.getMessage(), true);
                }
                changed();
            });
        }
    }

    // ---- User agent ------------------------------------------------------------------------

    /**
     * Desktop sites check the user agent, not only the window size. Desktop: a Linux Chrome user
     * agent with the same Chrome version; otherwise WebView's own (mobile). Reloads when it
     * changes. Returns whether it changed.
     */
    boolean setDesktop(boolean desktop) throws Exception {
        if (mDesktop == desktop) {
            return false;
        }
        mDesktop = desktop;
        onMain(() -> {
            WebView w = webView();
            if (desktop) {
                String ua = w.getSettings().getUserAgentString();
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("Chrome/([\\d.]+)").matcher(ua == null ? "" : ua);
                String version = m.find() ? m.group(1) : "120.0.0.0";
                w.getSettings().setUserAgentString("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/"
                        + version + " Safari/537.36");
            } else {
                w.getSettings().setUserAgentString(null);
            }
            if (hasPage()) {
                w.reload();
            }
            return null;
        }, 5000);
        return true;
    }

    boolean desktop() {
        return mDesktop;
    }

    // ---- Operations (agent thread) ----------------------------------------------------------

    /** Runs {@code task} on the main thread and waits for it. */
    <T> T onMain(Callable<T> task, long timeoutMs) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return task.call();
        }
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Exception> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        mMain.post(() -> {
            try {
                result.set(task.call());
            } catch (Exception e) {
                error.set(e);
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw new IllegalStateException("the browser did not respond in time");
        }
        if (error.get() != null) {
            throw error.get();
        }
        return result.get();
    }

    void load(String url) throws Exception {
        onMain(() -> {
            mLoadError = null;
            mLoading = true;
            mUrl = url;
            webView().loadUrl(url);
            changed();
            return null;
        }, 5000);
    }

    void navigate(String how) throws Exception {
        onMain(() -> {
            WebView w = webView();
            switch (how) {
                case "back":
                    if (!w.canGoBack()) throw new IllegalStateException("no previous page");
                    w.goBack();
                    break;
                case "forward":
                    if (!w.canGoForward()) throw new IllegalStateException("no next page");
                    w.goForward();
                    break;
                default:
                    w.reload();
            }
            return null;
        }, 5000);
    }

    /** Waits until the page stops loading, or the timeout. Returns a load error, if any. */
    String waitForLoad(long timeoutMs, BooleanSupplier abort) throws InterruptedException {
        long end = SystemClock.uptimeMillis() + timeoutMs;
        long idleSince = -1;
        while (SystemClock.uptimeMillis() < end) {
            if (abort != null && abort.getAsBoolean()) {
                break;
            }
            boolean busy = mLoading || mProgress < 100;
            if (busy) {
                idleSince = -1;
            } else if (idleSince < 0) {
                idleSince = SystemClock.uptimeMillis();
            } else if (SystemClock.uptimeMillis() - idleSince >= 300) {
                break;
            }
            Thread.sleep(100);
        }
        return mLoadError;
    }

    /** Evaluates {@code script}; returns its JSON-encoded value ("null" when there is none). */
    String eval(String script, long timeoutMs) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<String> value = new AtomicReference<>("null");
        onMain(() -> {
            webView().evaluateJavascript(script, v -> {
                value.set(v == null ? "null" : v);
                latch.countDown();
            });
            return null;
        }, 5000);
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            throw new IllegalStateException("the page did not answer in time (busy or frozen?)");
        }
        return value.get();
    }

    /** Whether real touch and key events can be sent (the WebView is in a window). */
    boolean live() throws Exception {
        return onMain(() -> webView().isAttachedToWindow(), 5000);
    }

    /** Taps at viewport pixel {@code (x, y)} with real touch events. */
    void tap(float x, float y) throws Exception {
        onMain(() -> {
            WebView w = webView();
            long t = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0);
            down.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            w.dispatchTouchEvent(down);
            down.recycle();
            MotionEvent up = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0);
            up.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
            w.dispatchTouchEvent(up);
            up.recycle();
            TapListener l = mTapListener;
            if (l != null) {
                l.onAgentTap(x, y);
            }
            return null;
        }, 5000);
    }

    /** Sends a real key press (the focused element of the page gets it). */
    void key(int keyCode) throws Exception {
        onMain(() -> {
            WebView w = webView();
            w.requestFocus();
            long t = SystemClock.uptimeMillis();
            w.dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, keyCode, 0));
            w.dispatchKeyEvent(new KeyEvent(t, t + 30, KeyEvent.ACTION_UP, keyCode, 0));
            return null;
        }, 5000);
    }

    /** Pixels per CSS pixel in the viewport. */
    float cssScale(int innerWidth) {
        return innerWidth <= 0 ? 1f : mViewportWidth / (float) innerWidth;
    }

    /** The visible page as a JPEG data: URL, at most {@code maxWidth} pixels wide. */
    String screenshot(int maxWidth) throws Exception {
        Bitmap shot = onMain(() -> {
            WebView w = webView();
            if (w.getWidth() <= 0 || w.getHeight() <= 0) {
                layoutOffscreen(w);
            }
            float scale = Math.min(1f, maxWidth / (float) w.getWidth());
            Bitmap out = Bitmap.createBitmap(Math.max(1, Math.round(w.getWidth() * scale)),
                    Math.max(1, Math.round(w.getHeight() * scale)), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);
            canvas.drawColor(Color.WHITE);
            // Drawn scaled straight into the small bitmap: a desktop-sized page never needs a
            // full-size copy. A software canvas draws the visible part at the view's scroll.
            canvas.scale(scale, scale);
            canvas.translate(-w.getScrollX(), -w.getScrollY());
            w.draw(canvas);
            return out;
        }, 10000);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        shot.compress(Bitmap.CompressFormat.JPEG, 75, bytes);
        shot.recycle();
        return "data:image/jpeg;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP);
    }

    /** Lets the user browse: loads {@code url} without waiting. Main thread. */
    public void userOpen(String url) {
        mLoadError = null;
        webView().loadUrl(normalizeUrl(url));
    }

    public void userReload() {
        webView().reload();
    }

    public boolean userBack() {
        WebView w = webView();
        if (w.canGoBack()) {
            w.goBack();
            return true;
        }
        return false;
    }

    /** Closes the browser window; the page stays loaded and the agent can keep using it. */
    public void close() {
        setMode(Mode.HIDDEN);
    }

    /** "example.com" → https, "localhost:8000" → http, "/sdcard/x.html" → file. */
    static String normalizeUrl(String raw) {
        String url = raw == null ? "" : raw.trim();
        if (url.isEmpty()) {
            return "about:blank";
        }
        if (url.matches("(?i)^[a-z][a-z0-9+.-]*:.*") && !url.matches("(?i)^(localhost|[0-9.]+):\\d+.*")) {
            return url;
        }
        if (url.startsWith("/")) {
            return "file://" + url;
        }
        if (url.matches("(?i)^(localhost|127\\.|10\\.|192\\.168\\.|0\\.0\\.0\\.0).*")) {
            return "http://" + url;
        }
        if (!url.contains(".") && !url.contains(":")) {
            return "https://duckduckgo.com/?q=" + Uri.encode(url);
        }
        return "https://" + url;
    }
}
