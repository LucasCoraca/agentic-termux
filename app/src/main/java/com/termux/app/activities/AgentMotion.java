package com.termux.app.activities;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Shader;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.animation.Interpolator;
import android.view.animation.LinearInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.termux.R;

/**
 * Small, fast UI motion for the agent screen (Material 3 easing and durations). Every helper is a
 * no-op when the system "Remove animations" setting (animator duration scale 0) is on, and none
 * of them run per streamed token: they are only used when a view appears, opens or changes state.
 */
public final class AgentMotion {

    /** Material 3 "emphasized decelerate": things entering the screen. */
    public static final Interpolator ENTER = new PathInterpolator(0.05f, 0.7f, 0.1f, 1f);
    /** Material 3 "standard": things changing size or state on screen. */
    public static final Interpolator STANDARD = new PathInterpolator(0.2f, 0f, 0f, 1f);
    /** Material 3 "emphasized accelerate": things leaving the screen. */
    public static final Interpolator EXIT = new PathInterpolator(0.3f, 0f, 0.8f, 0.15f);

    private static final int TAG_SIZE_ANIMATOR = R.id.agent_motion_size_tag;
    private static final int TAG_SHIMMER = R.id.agent_shimmer_tag;
    private static final int TAG_SHOWN = R.id.agent_motion_shown_tag;

    private AgentMotion() {
    }

    /** False when the user turned animations off in the system settings. */
    public static boolean enabled(Context context) {
        try {
            return Settings.Global.getFloat(context.getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private static float dp(View view, float value) {
        return value * view.getResources().getDisplayMetrics().density;
    }

    /** A new message or card: fades in while rising a few dp into place. */
    public static void enter(View view) {
        if (!enabled(view.getContext())) {
            return;
        }
        view.setAlpha(0f);
        view.setTranslationY(dp(view, 12));
        view.animate().alpha(1f).translationY(0f).setDuration(220).setStartDelay(0)
                .setInterpolator(ENTER).withLayer().start();
    }

    /** A picture that just finished loading. */
    public static void fadeIn(View view) {
        if (!enabled(view.getContext())) {
            return;
        }
        view.setAlpha(0f);
        view.animate().alpha(1f).setDuration(180).setInterpolator(STANDARD).start();
    }

    /** A panel replacing another: fades in, rising slightly. */
    public static void reveal(View view) {
        view.animate().cancel();
        if (!enabled(view.getContext())) {
            view.setAlpha(1f);
            view.setTranslationY(0f);
            return;
        }
        view.setAlpha(0f);
        view.setTranslationY(dp(view, 16));
        view.animate().alpha(1f).translationY(0f).setDuration(200).setInterpolator(ENTER).start();
    }

    /** A floating button (jump to latest): scales and fades in or out. */
    public static void showFloating(final View view, boolean show) {
        Object shown = view.getTag(TAG_SHOWN);
        boolean current = shown instanceof Boolean ? (Boolean) shown : view.getVisibility() == View.VISIBLE;
        if (current == show) {
            return;
        }
        view.setTag(TAG_SHOWN, show);
        view.animate().cancel();
        if (!enabled(view.getContext())) {
            view.setAlpha(1f);
            view.setScaleX(1f);
            view.setScaleY(1f);
            view.setVisibility(show ? View.VISIBLE : View.GONE);
            return;
        }
        if (show) {
            if (view.getVisibility() != View.VISIBLE) {
                view.setAlpha(0f);
                view.setScaleX(0.6f);
                view.setScaleY(0.6f);
                view.setVisibility(View.VISIBLE);
            }
            view.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200)
                    .setInterpolator(ENTER).withEndAction(null).start();
        } else {
            view.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).setDuration(150)
                    .setInterpolator(EXIT).withEndAction(() -> {
                        if (Boolean.FALSE.equals(view.getTag(TAG_SHOWN))) {
                            view.setVisibility(View.GONE);
                        }
                    }).start();
        }
    }

    /** Whether a collapsible body is open, or opening (its visibility lags while it closes). */
    public static boolean isExpanded(View body) {
        Object shown = body.getTag(TAG_SHOWN);
        if (shown instanceof Boolean && body.getTag(TAG_SIZE_ANIMATOR) != null) {
            return (Boolean) shown;
        }
        return body.getVisibility() == View.VISIBLE;
    }

    /** Opens or closes a collapsible body, animating its height (fading only when it is very tall). */
    public static void setExpanded(final View body, final boolean expand) {
        Object running = body.getTag(TAG_SIZE_ANIMATOR);
        if (running instanceof ValueAnimator) {
            ((ValueAnimator) running).cancel();
        }
        body.setTag(TAG_SIZE_ANIMATOR, null);
        body.setTag(TAG_SHOWN, expand);
        body.animate().cancel();
        final ViewGroup.LayoutParams lp = body.getLayoutParams();
        if (!enabled(body.getContext()) || lp == null || !(body.getParent() instanceof View)) {
            resetSize(body, lp);
            body.setVisibility(expand ? View.VISIBLE : View.GONE);
            return;
        }
        int start;
        int end;
        if (expand) {
            View parent = (View) body.getParent();
            int width = parent.getWidth() - parent.getPaddingLeft() - parent.getPaddingRight();
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                width -= ((ViewGroup.MarginLayoutParams) lp).leftMargin + ((ViewGroup.MarginLayoutParams) lp).rightMargin;
            }
            if (width <= 0) {
                resetSize(body, lp);
                body.setVisibility(View.VISIBLE);
                return;
            }
            resetSize(body, lp);
            body.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            start = body.getVisibility() == View.VISIBLE ? body.getHeight() : 0;
            end = body.getMeasuredHeight();
            if (body.getVisibility() != View.VISIBLE) {
                body.setAlpha(0f);
            }
            body.setVisibility(View.VISIBLE);
        } else {
            if (body.getVisibility() != View.VISIBLE) {
                return;
            }
            start = body.getHeight();
            end = 0;
        }
        int screen = body.getResources().getDisplayMetrics().heightPixels;
        if (Math.max(start, end) > screen) {
            // Long text: animating its height would relayout a lot every frame. Fade instead.
            resetSize(body, lp);
            if (expand) {
                body.animate().alpha(1f).setDuration(150).setInterpolator(STANDARD).start();
            } else {
                body.setAlpha(1f);
                body.setVisibility(View.GONE);
            }
            return;
        }
        lp.height = start;
        body.setLayoutParams(lp);
        // Longer distances take a little longer, within 160-280ms.
        long duration = Math.max(160, Math.min(280, 160 + Math.round(Math.abs(end - start) / dp(body, 1) / 4)));
        final ValueAnimator animator = ValueAnimator.ofInt(start, end);
        animator.setDuration(duration);
        animator.setInterpolator(STANDARD);
        animator.addUpdateListener(a -> {
            lp.height = (Integer) a.getAnimatedValue();
            body.setLayoutParams(lp);
            if (expand) {
                body.setAlpha(Math.min(1f, a.getAnimatedFraction() * 1.6f));
            } else {
                body.setAlpha(Math.max(0f, 1f - a.getAnimatedFraction() * 1.6f));
            }
        });
        animator.addListener(new AnimatorListenerAdapter() {
            private boolean mCanceled;

            @Override
            public void onAnimationCancel(Animator animation) {
                mCanceled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (body.getTag(TAG_SIZE_ANIMATOR) == animator) {
                    body.setTag(TAG_SIZE_ANIMATOR, null);
                }
                if (mCanceled) {
                    return;
                }
                resetSize(body, lp);
                body.setAlpha(1f);
                if (!expand) {
                    body.setVisibility(View.GONE);
                }
            }
        });
        body.setTag(TAG_SIZE_ANIMATOR, animator);
        animator.start();
    }

    private static void resetSize(View body, ViewGroup.LayoutParams lp) {
        body.setAlpha(1f);
        if (lp != null && lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            body.setLayoutParams(lp);
        }
    }

    /** A chevron that points right when closed and down when open. */
    public static void rotateChevron(View chevron, boolean open) {
        float target = open ? 90f : 0f;
        chevron.animate().cancel();
        if (!enabled(chevron.getContext())) {
            chevron.setRotation(target);
            return;
        }
        chevron.animate().rotation(target).setDuration(200).setInterpolator(STANDARD).start();
    }

    // ---- Shimmer ------------------------------------------------------------------------------

    /**
     * A highlight that sweeps across the text of running work ("Thinking", a running tool), like
     * the Claude apps. All views given the same {@code anchor} share one sweep, so the band moves
     * across the tool name and its detail as one line. Static text when animations are off.
     */
    public static void startShimmer(final TextView view, final View anchor, final TextView endText) {
        if (view == null || view.getTag(TAG_SHIMMER) != null || !enabled(view.getContext())) {
            return;
        }
        final Matrix matrix = new Matrix();
        final int highlight = ContextCompat.getColor(view.getContext(), R.color.agent_text_strong);
        final float band = dp(view, 72);
        final LinearGradient[] shader = new LinearGradient[1];
        final int[] shaderBase = new int[1];
        final ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(1600);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(a -> {
            int base = view.getCurrentTextColor();
            if (shader[0] == null || shaderBase[0] != base) {
                shaderBase[0] = base;
                shader[0] = new LinearGradient(0, 0, band, 0,
                        new int[]{base, highlight, base}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
                view.getPaint().setShader(shader[0]);
            }
            View host = anchor != null ? anchor : view;
            // Only across the text itself, not the empty end of a wide row: up to the end of
            // endText (or of this view's own text).
            TextView last = endText != null ? endText : view;
            CharSequence text = last.getText();
            int span = offsetIn(last, host) + last.getPaddingLeft()
                    + Math.round(last.getPaint().measureText(text, 0, text.length()));
            span = Math.max(1, Math.min(span, Math.max(host.getWidth(), view.getWidth())));
            float x = -band + (Float) a.getAnimatedValue() * (span + 2 * band) - offsetIn(view, host);
            matrix.setTranslate(x, 0);
            shader[0].setLocalMatrix(matrix);
            view.invalidate();
        });
        final View.OnAttachStateChangeListener detach = new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                stopShimmer(view);
            }
        };
        view.addOnAttachStateChangeListener(detach);
        view.setTag(TAG_SHIMMER, new Object[]{animator, detach});
        sShimmers.add(animator);
        animator.start();
        if (sPaused) {
            animator.pause();
        }
    }

    public static void stopShimmer(TextView view) {
        if (view == null) {
            return;
        }
        Object tag = view.getTag(TAG_SHIMMER);
        if (!(tag instanceof Object[])) {
            return;
        }
        view.setTag(TAG_SHIMMER, null);
        Object[] parts = (Object[]) tag;
        sShimmers.remove(parts[0]);
        ((ValueAnimator) parts[0]).cancel();
        view.removeOnAttachStateChangeListener((View.OnAttachStateChangeListener) parts[1]);
        view.getPaint().setShader(null);
        view.invalidate();
    }

    private static final java.util.Set<ValueAnimator> sShimmers = new java.util.HashSet<>();
    private static boolean sPaused;

    /** The screen went to the background: stop the sweeps from ticking. */
    public static void pauseShimmers() {
        sPaused = true;
        for (ValueAnimator a : sShimmers) {
            a.pause();
        }
    }

    public static void resumeShimmers() {
        sPaused = false;
        for (ValueAnimator a : sShimmers) {
            a.resume();
        }
    }

    /** Horizontal position of {@code view} inside {@code ancestor}. */
    private static int offsetIn(View view, View ancestor) {
        int x = 0;
        View v = view;
        while (v != null && v != ancestor) {
            x += v.getLeft();
            ViewParent p = v.getParent();
            v = p instanceof View ? (View) p : null;
        }
        return x;
    }
}
