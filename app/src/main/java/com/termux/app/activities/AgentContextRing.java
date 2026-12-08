package com.termux.app.activities;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.view.View;

import androidx.core.content.ContextCompat;

import com.termux.R;

/**
 * Context-usage gauge drawn around the header menu button: a 3dp ring with round caps over a
 * faint track. Text colour normally, warning colour from 80%, error colour from 95%.
 */
public final class AgentContextRing extends View {

    private final Paint mTrack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mArc = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF mOval = new RectF();
    private float mFraction;

    public AgentContextRing(Context context) {
        this(context, null);
    }

    public AgentContextRing(Context context, AttributeSet attrs) {
        super(context, attrs);
        float stroke = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 3, getResources().getDisplayMetrics());
        mTrack.setStyle(Paint.Style.STROKE);
        mTrack.setStrokeWidth(stroke);
        mTrack.setColor(ContextCompat.getColor(context, R.color.agent_border));
        mArc.setStyle(Paint.Style.STROKE);
        mArc.setStrokeWidth(stroke);
        mArc.setStrokeCap(Paint.Cap.ROUND);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setFraction(0);
    }

    /** Sets usage in [0, 1]; a negative value hides the ring. */
    public void setFraction(float fraction) {
        mFraction = fraction;
        int color;
        if (fraction >= 0.95f) {
            color = R.color.agent_error;
        } else if (fraction >= 0.8f) {
            color = R.color.agent_warning;
        } else {
            color = R.color.agent_text;
        }
        mArc.setColor(ContextCompat.getColor(getContext(), color));
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (mFraction < 0) {
            return;
        }
        float half = mArc.getStrokeWidth() / 2f;
        mOval.set(getPaddingLeft() + half, getPaddingTop() + half,
                getWidth() - getPaddingRight() - half, getHeight() - getPaddingBottom() - half);
        canvas.drawOval(mOval, mTrack);
        float sweep = 360f * Math.min(1f, mFraction);
        if (sweep > 0.5f) {
            canvas.drawArc(mOval, -90f, sweep, false, mArc);
        }
    }
}
