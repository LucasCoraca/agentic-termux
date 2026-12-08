package com.termux.app.activities;

import android.content.Context;
import android.util.AttributeSet;
import android.util.TypedValue;
import android.widget.ScrollView;

/** A ScrollView that grows with its content up to a maximum height (default 288dp), then scrolls. */
public final class AgentMaxHeightScrollView extends ScrollView {

    private int mMaxHeight;

    public AgentMaxHeightScrollView(Context context) {
        this(context, null);
    }

    public AgentMaxHeightScrollView(Context context, AttributeSet attrs) {
        super(context, attrs);
        mMaxHeight = Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 288, getResources().getDisplayMetrics()));
    }

    public void setMaxHeight(int px) {
        mMaxHeight = px;
        requestLayout();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int mode = MeasureSpec.getMode(heightMeasureSpec);
        int size = MeasureSpec.getSize(heightMeasureSpec);
        int limit = mode == MeasureSpec.UNSPECIFIED ? mMaxHeight : Math.min(size, mMaxHeight);
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
    }
}
