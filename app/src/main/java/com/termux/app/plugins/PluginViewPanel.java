package com.termux.app.plugins;

import android.annotation.SuppressLint;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import com.termux.R;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * What a plugin shows, in place of the header and chat, in the app's colors and without anything of
 * a browser. The message box stays below it. The page may send {"say": text} to the agent and
 * {"title": text, "status": text} for the bar above it.
 */
@SuppressLint("ViewConstructor")
public final class PluginViewPanel extends LinearLayout {

    public interface Host {
        void onClose();

        /** Something the user said on the page, for the agent. */
        void onSay(String text);
    }

    private final Host mHost;
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private final TextView mTitle;
    private final TextView mStatus;
    private final ImageButton mBack;
    private final FrameLayout mPlace;
    private PluginView mView;
    private String mPath = "";
    private String mAddress;
    private Process mProcess;
    private WebView mWeb;

    public PluginViewPanel(Context context, Host host) {
        super(context);
        mHost = host;
        setOrientation(VERTICAL);
        setBackgroundColor(color(R.color.agent_background));
        LinearLayout bar = new LinearLayout(context);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(dp(56));
        bar.setPadding(dp(4), 0, dp(4), 0);
        mBack = button(R.drawable.ic_oc_back, R.string.agent_files_back, v -> open(""));
        bar.addView(mBack);
        LinearLayout titles = new LinearLayout(context);
        titles.setOrientation(VERTICAL);
        titles.setPadding(dp(8), 0, dp(4), 0);
        mTitle = line(16, R.color.agent_text);
        mStatus = line(12, R.color.agent_text_secondary);
        titles.addView(mTitle);
        titles.addView(mStatus);
        bar.addView(titles, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bar.addView(button(R.drawable.ic_oc_close, R.string.agent_view_close, v -> mHost.onClose()));
        addView(bar, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        mPlace = new FrameLayout(context);
        addView(mPlace, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
    }

    public boolean isOpen() {
        return mView != null;
    }

    /** Shows a plugin's page; its program starts with the first one. */
    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    public void show(PluginView view, String path) {
        if (mView != null && (!mView.id.equals(view.id) || mProcess != null && !running(mProcess))) {
            end();
        }
        if (mView == null) {
            mView = view;
            try {
                mWeb = new WebView(getContext());
            } catch (RuntimeException e) {
                mView = null; // No WebView on this device, or it is just being updated.
                Toast.makeText(getContext(), R.string.agent_view_failed, Toast.LENGTH_LONG).show();
                return;
            }
            WebSettings s = mWeb.getSettings();
            s.setJavaScriptEnabled(true);
            s.setAllowFileAccess(false);
            s.setAllowContentAccess(false);
            s.setGeolocationEnabled(false);
            mWeb.setBackgroundColor(color(R.color.agent_background));
            mWeb.addJavascriptInterface(new Page(), "app");
            mWeb.setWebViewClient(new Client());
            mWeb.setDownloadListener((url, agent, disposition, type, length) -> {
                if (mAddress != null && url.startsWith(mAddress)) {
                    save(url, URLUtil.guessFileName(url, disposition, null));
                }
            });
            mPlace.addView(mWeb, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            start(view);
        }
        open(path);
    }

    private void start(PluginView view) {
        Context context = getContext().getApplicationContext();
        new Thread(() -> {
            Process process = null;
            String address = null;
            try {
                process = view.start(context);
                address = PluginView.address(process);
            } catch (IOException ignored) {
                // Said below.
            }
            final Process p = process;
            final String a = address;
            mMain.post(() -> {
                if (mView != view) {
                    stop(p); // Closed meanwhile.
                    return;
                }
                mProcess = p;
                mAddress = a;
                if (a == null) {
                    Toast.makeText(getContext(), R.string.agent_view_failed, Toast.LENGTH_LONG).show();
                } else {
                    open(mPath);
                }
            });
        }, "plugin-view").start();
    }

    private void open(String path) {
        boolean same = path.equals(mPath) && mWeb.getUrl() != null;
        mPath = path;
        mBack.setVisibility(path.isEmpty() ? GONE : VISIBLE);
        if (!same) {
            mTitle.setText(mView.title);
            status("");
        }
        if (mAddress != null && !same) {
            mWeb.loadUrl(mAddress + path + "#" + look());
        }
    }

    /** From a design back to the list of them; false when there is nothing to go back to. */
    public boolean back() {
        if (mPath.isEmpty()) {
            return false;
        }
        open("");
        return true;
    }

    /** Ends the page and the plugin's program: a view that is not seen costs nothing. */
    public void end() {
        mView = null;
        stop(mProcess);
        mProcess = null;
        mAddress = null;
        if (mWeb != null) {
            mPlace.removeView(mWeb);
            mWeb.destroy();
            mWeb = null;
        }
    }

    /** The app went to the background, or came back. */
    public void setActive(boolean active) {
        if (mWeb == null) {
            return;
        }
        if (active) {
            mWeb.onResume();
        } else {
            mWeb.onPause();
        }
    }

    private static boolean running(Process p) {
        try {
            p.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    private static void stop(Process p) {
        if (p == null) {
            return;
        }
        try {
            p.getOutputStream().close();
        } catch (IOException ignored) {
            // It had ended.
        }
        p.destroy();
    }

    // ---------------------------------------------------------------- the page

    private final class Client extends WebViewClient {
        @Override
        @SuppressWarnings("deprecation")
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            if (mAddress == null || !url.startsWith(mAddress)) {
                return true; // Nothing but the plugin's own pages.
            }
            String path = url.substring(mAddress.length());
            int hash = path.indexOf('#');
            path = hash < 0 ? path : path.substring(0, hash);
            if (!path.contains("/api/")) {
                mPath = path;
                mBack.setVisibility(path.isEmpty() ? GONE : VISIBLE);
                mTitle.setText(mView == null ? "" : mView.title);
                status("");
            }
            return false;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return shouldOverrideUrlLoading(view, request.getUrl().toString());
        }

        @Override
        public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
            mHost.onClose(); // Out of memory: the app goes on.
            return true;
        }
    }

    private final class Page {
        @JavascriptInterface
        public void postMessage(String text) {
            final String say;
            final String status;
            final String title;
            try {
                JSONObject o = new JSONObject(text);
                say = o.optString("say", "").trim();
                status = o.has("status") ? o.optString("status", "") : null;
                title = o.optString("title", "");
            } catch (JSONException e) {
                return;
            }
            mMain.post(() -> {
                if (mWeb == null) {
                    return;
                }
                if (!title.isEmpty() && !mPath.isEmpty()) {
                    mTitle.setText(title);
                }
                if (status != null) {
                    status(status);
                }
                if (!say.isEmpty()) {
                    mHost.onSay(say.length() > 4000 ? say.substring(0, 4000) : say);
                }
            });
        }
    }

    /** The app's colors, after the address, where they are not sent anywhere. */
    private String look() {
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        StringBuilder sb = new StringBuilder("app=").append(dark ? "dark" : "light");
        String[] names = {"bg", "panel", "ink", "soft", "line", "accent", "on-accent", "bad", "good"};
        int[] colors = {R.color.agent_background, R.color.agent_background, R.color.agent_text, R.color.agent_text_secondary, R.color.agent_border,
                R.color.agent_accent, R.color.agent_send_fg, R.color.agent_error, R.color.agent_success};
        for (int i = 0; i < names.length; i++) {
            sb.append('&').append(names[i]).append('=').append(String.format(java.util.Locale.ROOT, "%06x", color(colors[i]) & 0xFFFFFF));
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- files

    /** A file the page offers: saved, then handed to the app the user chooses, such as a slicer. */
    private void save(String url, String suggested) {
        String name = suggested.replaceAll("[^A-Za-z0-9._-]", "_");
        File dir = new File(getContext().getCacheDir(), "agent-views");
        new Thread(() -> {
            File file = new File(dir, name);
            boolean ok = false;
            try {
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setReadTimeout(120_000);
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(file)) {
                    byte[] buffer = new byte[16384];
                    for (int n; (n = in.read(buffer)) > 0; ) {
                        out.write(buffer, 0, n);
                    }
                    ok = true;
                } finally {
                    c.disconnect();
                }
            } catch (IOException ignored) {
                // Said below.
            }
            final boolean saved = ok;
            mMain.post(() -> {
                if (saved) {
                    share(file);
                } else {
                    Toast.makeText(getContext(), R.string.agent_view_failed, Toast.LENGTH_LONG).show();
                }
            });
        }, "plugin-view-file").start();
    }

    private void share(File file) {
        try {
            Uri uri = androidx.core.content.FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".agent.files", file);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("application/octet-stream");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.setClipData(android.content.ClipData.newRawUri(file.getName(), uri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getContext().startActivity(Intent.createChooser(send, file.getName()));
        } catch (IllegalArgumentException | ActivityNotFoundException e) {
            Toast.makeText(getContext(), R.string.agent_files_no_app, Toast.LENGTH_SHORT).show();
        }
    }

    // ---------------------------------------------------------------- small things

    private void status(String text) {
        mStatus.setText(text);
        mStatus.setVisibility(text.isEmpty() ? GONE : VISIBLE);
    }

    private TextView line(int size, int color) {
        TextView t = new TextView(getContext());
        t.setTextSize(size);
        t.setTextColor(color(color));
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private ImageButton button(int icon, int description, View.OnClickListener click) {
        ImageButton b = new ImageButton(getContext());
        b.setImageResource(icon);
        b.setBackgroundResource(R.drawable.agent_bg_icon_button);
        b.setContentDescription(getContext().getString(description));
        b.setScaleType(ImageView.ScaleType.FIT_CENTER);
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        b.setOnClickListener(click);
        b.setLayoutParams(new LayoutParams(dp(48), dp(48)));
        return b;
    }

    private int color(int id) {
        return ContextCompat.getColor(getContext(), id);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
