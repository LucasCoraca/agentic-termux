package com.termux.app.browser;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;
import android.widget.FrameLayout;

import androidx.core.content.ContextCompat;

import com.termux.R;

/**
 * Shows the agent's browser scaled to fit. The page keeps its fixed viewport whatever the size of
 * this view (the floating window shows it smaller), so what the agent sees never changes.
 * Touches are scaled back by the framework, so the user can use the page too.
 */
public final class BrowserViewport extends FrameLayout implements AgentBrowser.TapListener {

    private static final long TAP_MS = 700;

    private final AgentBrowser mBrowser;
    private final Paint mTapPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float mScale = 1f;
    private float mOffsetX;
    private float mTapX, mTapY;
    private long mTapAt;

    public BrowserViewport(Context context) {
        super(context);
        mBrowser = AgentBrowser.get(context);
        setBackgroundColor(ContextCompat.getColor(context, R.color.agent_canvas_weak));
        setWillNotDraw(false);
        mTapPaint.setColor(ContextCompat.getColor(context, R.color.agent_series_1));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mBrowser.attach(this, this);
    }

    @Override
    protected void onDetachedFromWindow() {
        mBrowser.release(this);
        super.onDetachedFromWindow();
    }

    /** Takes the page back after another host had it (e.g. the floating window closed). */
    public void reclaim() {
        if (isAttachedToWindow()) {
            mBrowser.attach(this, this);
            requestLayout();
        }
    }

    public void releasePage() {
        mBrowser.release(this);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        setMeasuredDimension(w, h);
        int vw = mBrowser.viewportWidth(), vh = mBrowser.viewportHeight();
        for (int i = 0; i < getChildCount(); i++) {
            getChildAt(i).measure(MeasureSpec.makeMeasureSpec(vw, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(vh, MeasureSpec.EXACTLY));
        }
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        int w = right - left, h = bottom - top;
        int vw = mBrowser.viewportWidth(), vh = mBrowser.viewportHeight();
        mScale = Math.min(w / (float) vw, h / (float) vh);
        mOffsetX = (w - vw * mScale) / 2f;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            child.layout(0, 0, vw, vh);
            child.setPivotX(0);
            child.setPivotY(0);
            child.setScaleX(mScale);
            child.setScaleY(mScale);
            child.setTranslationX(mOffsetX);
        }
    }

    @Override
    public void onAgentTap(float x, float y) {
        mTapX = mOffsetX + x * mScale;
        mTapY = y * mScale;
        mTapAt = SystemClock.uptimeMillis();
        invalidate();
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        long age = SystemClock.uptimeMillis() - mTapAt;
        if (age < TAP_MS) {
            float t = age / (float) TAP_MS;
            float density = getResources().getDisplayMetrics().density;
            mTapPaint.setStyle(Paint.Style.FILL);
            mTapPaint.setAlpha(Math.round(110 * (1 - t)));
            canvas.drawCircle(mTapX, mTapY, density * (10 + 18 * t), mTapPaint);
            mTapPaint.setStyle(Paint.Style.STROKE);
            mTapPaint.setStrokeWidth(2 * density);
            mTapPaint.setAlpha(Math.round(255 * (1 - t)));
            canvas.drawCircle(mTapX, mTapY, density * (10 + 18 * t), mTapPaint);
            postInvalidateOnAnimation();
        }
    }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static int color(Context c, int res) {
        return ContextCompat.getColor(c, res);
    }
}
