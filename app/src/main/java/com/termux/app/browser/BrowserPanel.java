package com.termux.app.browser;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.R;

/**
 * The full-screen browser in the agent screen: a bar (address, reload, floating window, close),
 * a progress line, and the page. The chat's message box stays below it.
 */
public final class BrowserPanel extends LinearLayout implements AgentBrowser.Listener {

    public interface Host {
        /** Close the browser window (the page keeps running). */
        void onClose();

        /** Switch to the floating window. */
        void onFloat();
    }

    private final AgentBrowser mBrowser;
    private final Host mHost;
    private final EditText mAddress;
    private final View mProgress;
    private final FrameLayout mPage;
    private final TextView mActionLabel;
    private BrowserViewport mViewport;

    public BrowserPanel(Context context, Host host) {
        super(context);
        mBrowser = AgentBrowser.get(context);
        mHost = host;
        setOrientation(VERTICAL);
        setBackgroundColor(BrowserViewport.color(context, R.color.agent_background));

        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(BrowserViewport.dp(context, 56));
        int pad = BrowserViewport.dp(context, 4);
        bar.setPadding(BrowserViewport.dp(context, 12), 0, pad, 0);

        mAddress = new EditText(context);
        mAddress.setSingleLine(true);
        mAddress.setTextSize(14);
        mAddress.setTextColor(BrowserViewport.color(context, R.color.agent_text));
        mAddress.setHintTextColor(BrowserViewport.color(context, R.color.agent_text_tertiary));
        mAddress.setHint(R.string.agent_browser_address_hint);
        mAddress.setImeOptions(EditorInfo.IME_ACTION_GO);
        mAddress.setInputType(EditorInfo.TYPE_CLASS_TEXT | EditorInfo.TYPE_TEXT_VARIATION_URI);
        mAddress.setSelectAllOnFocus(true);
        GradientDrawable field = new GradientDrawable();
        field.setColor(BrowserViewport.color(context, R.color.agent_input));
        field.setCornerRadius(BrowserViewport.dp(context, 20));
        mAddress.setBackground(field);
        int hp = BrowserViewport.dp(context, 14), vp = BrowserViewport.dp(context, 8);
        mAddress.setPadding(hp, vp, hp, vp);
        mAddress.setOnEditorActionListener((v, actionId, event) -> {
            boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER && event.getAction() == KeyEvent.ACTION_DOWN;
            if (actionId == EditorInfo.IME_ACTION_GO || enter) {
                mBrowser.userOpen(mAddress.getText().toString());
                hideKeyboard();
                mAddress.clearFocus();
                return true;
            }
            return false;
        });
        mAddress.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) {
                onBrowserChanged();
            }
        });
        LayoutParams addressLp = new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        addressLp.setMarginStart(0);
        addressLp.setMarginEnd(BrowserViewport.dp(context, 4));
        bar.addView(mAddress, addressLp);
        bar.addView(iconButton(context, R.drawable.ic_oc_refresh, R.string.agent_browser_reload, v -> mBrowser.userReload()));
        bar.addView(iconButton(context, R.drawable.ic_oc_float, R.string.agent_browser_float, v -> mHost.onFloat()));
        bar.addView(iconButton(context, R.drawable.ic_oc_close, R.string.agent_browser_close, v -> mHost.onClose()));
        addView(bar, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        mProgress = new View(context);
        mProgress.setBackgroundColor(BrowserViewport.color(context, R.color.agent_series_1));
        mProgress.setPivotX(0);
        addView(mProgress, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, BrowserViewport.dp(context, 2)));

        mPage = new FrameLayout(context) {
            @Override
            protected void onSizeChanged(int w, int h, int oldw, int oldh) {
                super.onSizeChanged(w, h, oldw, oldh);
                // Make the page exactly fill this area (unless the agent chose a size).
                post(() -> mBrowser.fitDefaultViewport(w, h));
            }
        };
        mActionLabel = actionLabel(context);
        FrameLayout.LayoutParams labelLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        labelLp.bottomMargin = BrowserViewport.dp(context, 12);
        mPage.addView(mActionLabel, labelLp);
        addView(mPage, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
    }

    /** Puts the page in this panel (it leaves the floating window, if it was there). */
    public void showPage() {
        if (mViewport == null) {
            mViewport = new BrowserViewport(getContext());
            mPage.addView(mViewport, 0, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            mViewport.reclaim();
        }
        onBrowserChanged();
    }

    /** Gives the page up (panel hidden or the app left); it keeps running off screen. */
    public void hidePage() {
        if (mViewport != null) {
            mPage.removeView(mViewport);
            mViewport = null;
        }
        hideKeyboard();
    }

    public boolean focusAddressIfEmpty() {
        if (mBrowser.hasPage()) {
            return false;
        }
        mAddress.requestFocus();
        InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.showSoftInput(mAddress, 0);
        }
        return true;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mBrowser.addListener(this);
        onBrowserChanged();
    }

    @Override
    protected void onDetachedFromWindow() {
        mBrowser.removeListener(this);
        super.onDetachedFromWindow();
    }

    @Override
    public void onBrowserChanged() {
        if (!mAddress.hasFocus()) {
            String url = mBrowser.url();
            mAddress.setText(mBrowser.hasPage() ? url : "");
        }
        boolean loading = mBrowser.loading() || mBrowser.progress() < 100;
        mProgress.setVisibility(loading ? View.VISIBLE : View.INVISIBLE);
        mProgress.setScaleX(Math.max(0.05f, mBrowser.progress() / 100f));
        showAction(mActionLabel, mBrowser.lastAction());
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(getWindowToken(), 0);
        }
    }

    static ImageButton iconButton(Context context, int icon, int description, View.OnClickListener click) {
        ImageButton b = new ImageButton(context);
        b.setImageResource(icon);
        b.setBackgroundResource(R.drawable.agent_bg_icon_button);
        b.setContentDescription(context.getString(description));
        b.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        int p = BrowserViewport.dp(context, 12);
        b.setPadding(p, p, p, p);
        b.setOnClickListener(click);
        int size = BrowserViewport.dp(context, 48);
        b.setLayoutParams(new LayoutParams(size, size));
        return b;
    }

    /** A pill over the page that says what the agent is doing ("click [3]"). */
    static TextView actionLabel(Context context) {
        TextView t = new TextView(context);
        t.setTextSize(12);
        t.setTextColor(BrowserViewport.color(context, R.color.agent_background));
        t.setMaxLines(1);
        t.setEllipsize(TextUtils.TruncateAt.END);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(BrowserViewport.color(context, R.color.agent_text));
        bg.setCornerRadius(BrowserViewport.dp(context, 14));
        t.setBackground(bg);
        int hp = BrowserViewport.dp(context, 12), vp = BrowserViewport.dp(context, 5);
        t.setPadding(hp, vp, hp, vp);
        t.setAlpha(0.88f);
        t.setVisibility(View.GONE);
        return t;
    }

    static void showAction(TextView label, String action) {
        if (TextUtils.isEmpty(action)) {
            label.setVisibility(View.GONE);
        } else {
            label.setText(label.getContext().getString(R.string.agent_browser_agent_action, action));
            label.setVisibility(View.VISIBLE);
        }
    }
}
