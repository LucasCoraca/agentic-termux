package com.termux.app.activities;

import android.text.Selection;
import android.text.Spannable;
import android.text.method.ArrowKeyMovementMethod;
import android.text.style.ClickableSpan;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.TextView;

/**
 * Text that can be selected and whose links open on a tap. Selectable text views use the
 * arrow-key movement method, which ignores links; LinkMovementMethod would lose selection.
 * A tap (no drag, nothing selected) on a link opens it; everything else selects as usual.
 */
final class SelectableLinkMovement extends ArrowKeyMovementMethod {

    static final SelectableLinkMovement INSTANCE = new SelectableLinkMovement();

    private float mDownX;
    private float mDownY;
    private long mDownTime;

    private SelectableLinkMovement() {
    }

    @Override
    public boolean onTouchEvent(TextView widget, Spannable buffer, MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            mDownX = event.getX();
            mDownY = event.getY();
            mDownTime = event.getEventTime();
        } else if (action == MotionEvent.ACTION_UP) {
            int slop = ViewConfiguration.get(widget.getContext()).getScaledTouchSlop();
            boolean tap = Math.abs(event.getX() - mDownX) < slop && Math.abs(event.getY() - mDownY) < slop
                    && event.getEventTime() - mDownTime < ViewConfiguration.getLongPressTimeout();
            boolean selecting = Selection.getSelectionStart(buffer) != Selection.getSelectionEnd(buffer);
            if (tap && !selecting) {
                ClickableSpan link = linkAt(widget, buffer, event);
                if (link != null) {
                    link.onClick(widget);
                    return true;
                }
            }
        }
        return super.onTouchEvent(widget, buffer, event);
    }

    private static ClickableSpan linkAt(TextView widget, Spannable buffer, MotionEvent event) {
        android.text.Layout layout = widget.getLayout();
        if (layout == null) {
            return null;
        }
        int x = (int) event.getX() - widget.getTotalPaddingLeft() + widget.getScrollX();
        int y = (int) event.getY() - widget.getTotalPaddingTop() + widget.getScrollY();
        int line = layout.getLineForVertical(y);
        if (x < layout.getLineLeft(line) || x > layout.getLineRight(line)) {
            return null;
        }
        int offset = layout.getOffsetForHorizontal(line, x);
        ClickableSpan[] links = buffer.getSpans(offset, offset, ClickableSpan.class);
        // The offset is the nearest character boundary: check the tap is inside the span.
        for (ClickableSpan link : links) {
            int start = buffer.getSpanStart(link), end = buffer.getSpanEnd(link);
            if (offset >= start && offset <= end && end > start) {
                return link;
            }
        }
        return null;
    }
}
