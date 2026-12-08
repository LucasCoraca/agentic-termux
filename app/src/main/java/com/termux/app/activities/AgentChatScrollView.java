package com.termux.app.activities;

import android.content.Context;
import android.graphics.Rect;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ScrollView;

/**
 * Chat scroll view that follows new content like a terminal: while the user is at the bottom,
 * growing messages keep it pinned there (after layout, so the newest line is visible). Once the
 * user scrolls up it stays put until they come back to the bottom.
 * <p>
 * Focus changes never scroll it: a plain ScrollView jumps to whichever child has focus whenever
 * its size changes, which yanked the chat up while replies streamed.
 */
public final class AgentChatScrollView extends ScrollView {

    public interface FollowListener {
        void onFollowChanged(boolean following);
    }

    private boolean mFollow = true;
    private boolean mTouching;
    private int mSlop;
    private FollowListener mListener;

    public AgentChatScrollView(Context context) {
        this(context, null);
    }

    public AgentChatScrollView(Context context, AttributeSet attrs) {
        super(context, attrs);
        mSlop = Math.round(48 * context.getResources().getDisplayMetrics().density);
    }

    public void setFollowListener(FollowListener listener) {
        mListener = listener;
    }

    public boolean isFollowing() {
        return mFollow;
    }

    /** Pins to the bottom again (e.g. the user sent a message or tapped "jump to latest"). */
    public void followBottom() {
        setFollow(true);
        scrollToEnd();
        // Again after the pending layout pass, once new views have their height.
        post(this::scrollToEndIfFollowing);
    }

    /** Scrolls to the end only if the user hasn't scrolled away. */
    public void scrollToEndIfFollowing() {
        if (mFollow) {
            scrollToEnd();
        }
    }

    private void scrollToEnd() {
        int max = maxScroll();
        if (getScrollY() != max) {
            scrollTo(0, max);
        }
    }

    private int maxScroll() {
        if (getChildCount() == 0) {
            return 0;
        }
        View child = getChildAt(0);
        return Math.max(0, child.getHeight() + getPaddingTop() + getPaddingBottom() - getHeight());
    }

    private void setFollow(boolean follow) {
        if (mFollow != follow) {
            mFollow = follow;
            if (mListener != null) {
                mListener.onFollowChanged(follow);
            }
        }
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        // Content grew (streamed text, new card) or the viewport shrank (keyboard): stay pinned.
        scrollToEndIfFollowing();
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            mTouching = true;
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            mTouching = false;
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    protected void onScrollChanged(int l, int t, int oldl, int oldt) {
        super.onScrollChanged(l, t, oldl, oldt);
        boolean atBottom = t >= maxScroll() - mSlop;
        if (mTouching || !atBottom) {
            // Dragging or flinging up leaves follow mode; reaching the bottom again re-enters it.
            if (t < oldt && !atBottom) {
                setFollow(false);
            } else if (atBottom) {
                setFollow(true);
            }
        } else {
            setFollow(true);
        }
    }

    @Override
    protected int computeScrollDeltaToGetChildRectOnScreen(Rect rect) {
        return 0; // Never scroll because a child took focus or asked to be shown.
    }
}
