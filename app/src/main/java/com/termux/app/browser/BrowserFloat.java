package com.termux.app.browser;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.termux.R;

/**
 * The floating browser window inside the agent screen: a card over the chat with a title bar to
 * drag it (and buttons to go full screen or close it), the page scaled down, and a corner grip
 * to resize it. It belongs to the app; when the app is left the page keeps running off screen.
 */
@SuppressLint("ViewConstructor")
public final class BrowserFloat extends FrameLayout implements AgentBrowser.Listener {

    public interface Host {
        void onFullScreen();

        void onClose();
    }

    /** The browser the screen shows; it changes when the user switches agents. */
    private AgentBrowser browser() {
        return AgentBrowser.get(getContext());
    }
    private final FrameLayout mPage;
    private final TextView mTitle;
    private final TextView mActionLabel;
    private final View mProgress;
    private final int mBarHeight;
    private BrowserViewport mViewport;
    /** Width chosen by the user (0 = default), and position, kept while hidden. */
    private int mWidth;
    private float mX = -1, mY = -1;
    private int mAspectW, mAspectH;

    @SuppressLint("ClickableViewAccessibility")
    public BrowserFloat(Context c, Host host) {
        super(c);
        mBarHeight = BrowserViewport.dp(c, 40);
        GradientDrawable card = new GradientDrawable();
        card.setColor(BrowserViewport.color(c, R.color.agent_background));
        card.setCornerRadius(BrowserViewport.dp(c, 14));
        card.setStroke(BrowserViewport.dp(c, 1), BrowserViewport.color(c, R.color.agent_border_strong));
        setBackground(card);
        setClipToOutline(true);
        setElevation(BrowserViewport.dp(c, 8));

        LinearLayout column = new LinearLayout(c);
        column.setOrientation(LinearLayout.VERTICAL);
        addView(column, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout bar = new LinearLayout(c);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(BrowserViewport.dp(c, 10), 0, BrowserViewport.dp(c, 2), 0);
        ImageView globe = new ImageView(c);
        globe.setImageResource(R.drawable.ic_oc_tool_web);
        int g = BrowserViewport.dp(c, 16);
        bar.addView(globe, new LinearLayout.LayoutParams(g, g));
        mTitle = new TextView(c);
        mTitle.setTextSize(12);
        mTitle.setMaxLines(1);
        mTitle.setEllipsize(TextUtils.TruncateAt.END);
        mTitle.setTextColor(BrowserViewport.color(c, R.color.agent_text));
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        titleLp.setMarginStart(BrowserViewport.dp(c, 6));
        bar.addView(mTitle, titleLp);
        bar.addView(smallButton(c, R.drawable.ic_oc_fullscreen, R.string.agent_browser_full_screen, v -> host.onFullScreen()));
        bar.addView(smallButton(c, R.drawable.ic_oc_close, R.string.agent_browser_close, v -> host.onClose()));
        column.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, mBarHeight));

        mProgress = new View(c);
        mProgress.setBackgroundColor(BrowserViewport.color(c, R.color.agent_series_1));
        mProgress.setPivotX(0);
        column.addView(mProgress, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, BrowserViewport.dp(c, 2)));

        mPage = new FrameLayout(c);
        mActionLabel = BrowserPanel.actionLabel(c);
        LayoutParams labelLp = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        labelLp.bottomMargin = BrowserViewport.dp(c, 8);
        mPage.addView(mActionLabel, labelLp);
        column.addView(mPage, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        ImageView grip = new ImageView(c);
        grip.setImageResource(R.drawable.ic_oc_resize);
        grip.setAlpha(0.6f);
        int gp = BrowserViewport.dp(c, 4);
        grip.setPadding(gp, gp, gp, gp);
        int gs = BrowserViewport.dp(c, 28);
        addView(grip, new LayoutParams(gs, gs, Gravity.BOTTOM | Gravity.END));

        bar.setOnTouchListener(new OnTouchListener() {
            float startX, startY, originX, originY;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = e.getRawX();
                        startY = e.getRawY();
                        originX = getX();
                        originY = getY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        mX = originX + e.getRawX() - startX;
                        mY = originY + e.getRawY() - startY;
                        place();
                        return true;
                    default:
                        return true;
                }
            }
        });
        grip.setOnTouchListener(new OnTouchListener() {
            float startX;
            int startWidth;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        startX = e.getRawX();
                        startWidth = getWidth();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        mWidth = Math.round(startWidth + e.getRawX() - startX);
                        resize();
                        return true;
                    default:
                        return true;
                }
            }
        });
    }

    /** Shows the page in this window (it leaves the full-screen panel). */
    public void showPage() {
        setVisibility(VISIBLE);
        if (mViewport == null) {
            mViewport = new BrowserViewport(getContext());
            mPage.addView(mViewport, 0, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            mViewport.reclaim();
        }
        post(this::resize);
        onBrowserChanged();
    }

    public void hidePage() {
        if (mViewport != null) {
            mPage.removeView(mViewport);
            mViewport = null;
        }
        setVisibility(GONE);
    }

    /** The chat area changed size (keyboard, rotation): keep the card inside it. */
    private final OnLayoutChangeListener mParentLayout = (v, l, t, r, b, ol, ot, or, ob) -> {
        if (r - l != or - ol || b - t != ob - ot) {
            post(this::resize);
        }
    };

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        browser().addListener(this);
        ((View) getParent()).addOnLayoutChangeListener(mParentLayout);
    }

    @Override
    protected void onDetachedFromWindow() {
        browser().removeListener(this);
        ((View) getParent()).removeOnLayoutChangeListener(mParentLayout);
        super.onDetachedFromWindow();
    }

    @Override
    public void onBrowserChanged() {
        if (getVisibility() != VISIBLE) {
            return;
        }
        String title = browser().title();
        mTitle.setText(!TextUtils.isEmpty(title) ? title
                : browser().hasPage() ? browser().url() : getContext().getString(R.string.agent_browser));
        boolean loading = browser().loading() || browser().progress() < 100;
        mProgress.setVisibility(loading ? View.VISIBLE : View.INVISIBLE);
        mProgress.setScaleX(Math.max(0.05f, browser().progress() / 100f));
        BrowserPanel.showAction(mActionLabel, browser().lastAction());
        if (mAspectW != browser().viewportWidth() || mAspectH != browser().viewportHeight()) {
            resize(); // the agent changed the window size: keep the page's shape
        }
    }

    /** Sizes the card to the page's shape, within the parent; the default is 55% of its width. */
    private void resize() {
        View parent = (View) getParent();
        if (parent == null || parent.getWidth() == 0) {
            return;
        }
        mAspectW = browser().viewportWidth();
        mAspectH = browser().viewportHeight();
        int pw = parent.getWidth(), ph = parent.getHeight();
        int chrome = mBarHeight + BrowserViewport.dp(getContext(), 2);
        int width = mWidth > 0 ? mWidth : Math.round(pw * 0.55f);
        width = Math.max(Math.round(pw * 0.3f), Math.min(pw, width));
        int height = chrome + Math.round(width * mAspectH / (float) mAspectW);
        if (height > ph) {
            // Too tall for the chat area: narrow it to fit.
            height = ph;
            width = Math.round((ph - chrome) * mAspectW / (float) mAspectH);
        }
        ViewGroup.LayoutParams lp = getLayoutParams();
        if (lp.width != width || lp.height != height) {
            lp.width = width;
            lp.height = height;
            setLayoutParams(lp);
        }
        if (mX < 0) {
            mX = pw - width - BrowserViewport.dp(getContext(), 12);
            mY = BrowserViewport.dp(getContext(), 12);
        }
        place(width, height);
    }

    private void place() {
        place(getWidth(), getHeight());
    }

    /** Keeps the card inside its parent (the bar always reachable). */
    private void place(int width, int height) {
        View parent = (View) getParent();
        if (parent == null) {
            return;
        }
        mX = Math.max(0, Math.min(parent.getWidth() - width, mX));
        mY = Math.max(0, Math.min(parent.getHeight() - height, mY));
        setX(mX);
        setY(mY);
    }

    private static View smallButton(Context c, int icon, int description, View.OnClickListener click) {
        View b = BrowserPanel.iconButton(c, icon, description, click);
        int size = BrowserViewport.dp(c, 40);
        int p = BrowserViewport.dp(c, 11);
        b.setPadding(p, p, p, p);
        b.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        return b;
    }
}
