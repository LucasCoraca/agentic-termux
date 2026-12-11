package com.termux.app.activities;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.AnimationUtils;

import androidx.core.content.ContextCompat;

import com.termux.R;

/**
 * Three dots that brighten in turn, shown next to the status line while the agent works. It only
 * draws (and so only animates) while visible and on screen; with system animations off the dots
 * stay still.
 */
public final class AgentTypingDots extends View {

    private static final long PERIOD_MS = 1200;
    private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float mRadius;
    private final float mGap;
    private boolean mAnimate;

    public AgentTypingDots(Context context) {
        this(context, null);
    }

    public AgentTypingDots(Context context, AttributeSet attrs) {
        super(context, attrs);
        float density = getResources().getDisplayMetrics().density;
        mRadius = 2.75f * density;
        mGap = 4.5f * density;
        mPaint.setColor(ContextCompat.getColor(context, R.color.agent_text_secondary));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        mAnimate = AgentMotion.enabled(getContext());
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = Math.round(6 * mRadius + 2 * mGap) + getPaddingLeft() + getPaddingRight();
        int h = Math.round(2 * mRadius * 1.3f) + getPaddingTop() + getPaddingBottom();
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float cy = getPaddingTop() + (getHeight() - getPaddingTop() - getPaddingBottom()) / 2f;
        float x = getPaddingLeft() + mRadius;
        long now = AnimationUtils.currentAnimationTimeMillis();
        for (int i = 0; i < 3; i++) {
            float level = 0.6f;
            if (mAnimate) {
                // Each dot rises and falls once per period, a third of a period after the one before.
                float phase = ((now % PERIOD_MS) / (float) PERIOD_MS - i * 0.18f + 1f) % 1f;
                float wave = phase < 0.5f ? (float) Math.sin(phase * 2 * Math.PI) : 0f;
                level = 0.3f + 0.7f * Math.max(0f, wave);
            }
            mPaint.setAlpha(Math.round(255 * level));
            canvas.drawCircle(x, cy, mRadius * (0.85f + 0.15f * level), mPaint);
            x += 2 * mRadius + mGap;
        }
        if (mAnimate && getVisibility() == VISIBLE) {
            postInvalidateOnAnimation();
        }
    }
}
