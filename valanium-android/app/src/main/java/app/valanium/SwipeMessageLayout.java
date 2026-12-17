package app.valanium;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import java.util.List;

/** Full-row hit area; messages swipe toward the center without leaving the row. */
final class SwipeMessageLayout extends FrameLayout {
    static final class Action {
        final String label;
        final int icon;
        final Runnable run;
        Action(String label, int icon, Runnable run) {
            this.label = label; this.icon = icon; this.run = run;
        }
    }
    private View bubble;
    private final ImageView indicator;
    private final ImageView previous;
    private final List<Action> actions;
    private MessageSwipe gesture;
    private MotionSpring returnMotion;
    private VelocityTracker tracker;
    private float dragOrigin;
    private float startX, startY;
    private int displayed = -1;
    private boolean ignored;
    private final float density;
    private final boolean outgoing;

    SwipeMessageLayout(Context context, View bubble, List<Action> actions, int accent, boolean outgoing) {
        super(context);
        this.bubble = bubble; this.actions = actions; this.outgoing = outgoing;
        density = getResources().getDisplayMetrics().density;
        indicator = actionIcon(context, accent);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL); circle.setColor(accent);
        indicator.setBackground(circle);
        indicator.setAlpha(0f);
        indicator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LayoutParams iconParams = new LayoutParams(dp(44), dp(44), (outgoing ? Gravity.END : Gravity.START) | Gravity.CENTER_VERTICAL);
        if (outgoing) iconParams.rightMargin = dp(6);
        else iconParams.leftMargin = dp(6);
        addView(indicator, iconParams);
        previous = actionIcon(context, accent);
        previous.setBackground(circle.getConstantState().newDrawable().mutate());
        previous.setAlpha(0f); previous.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(previous, new LayoutParams(iconParams));
        LayoutParams bubbleParams = new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, (outgoing ? Gravity.END : Gravity.START) | Gravity.CENTER_VERTICAL);
        bubbleParams.leftMargin = outgoing ? dp(48) : 0;
        bubbleParams.rightMargin = outgoing ? 0 : dp(48);
        addView(bubble, bubbleParams);
        setMinimumHeight(dp(44));
        setClipChildren(true);
    }

    void reserveSelectionSpace() {
        if (outgoing) return;
        LayoutParams params = (LayoutParams) bubble.getLayoutParams();
        params.leftMargin = dp(34);
        params.rightMargin = dp(14);
        bubble.setLayoutParams(params);
    }

    void replaceBubble(View replacement) {
        LayoutParams params = (LayoutParams) bubble.getLayoutParams();
        removeView(bubble);
        bubble = replacement;
        addView(bubble, params);
    }

    private int dp(float value) { return Math.round(value * density); }

    @Override public boolean onInterceptTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            indicator.animate().cancel(); indicator.setAlpha(0f);
            previous.animate().cancel(); previous.setAlpha(0f);
            displayed = -1; ignored = false;
            startX = event.getX(); startY = event.getY();
            // Use row coordinates, not the width of the bubble or screen rawX.
            // Incoming short messages have room to their right; outgoing to their left.
            float room = outgoing ? startX : getWidth() - startX;
            float maximum = Math.max(44, Math.min(240, room / density - 8));
            gesture = new MessageSwipe(actions.size(), maximum, outgoing ? -1 : 1);
            if (bubble.getWidth() > 0 && (startX < bubble.getX() || startX > bubble.getX() + bubble.getWidth()
                    || startY < bubble.getTop() || startY > bubble.getBottom())) ignored = true;
        } else if (event.getPointerCount() > 1) {
            cancelGesture(); ignored = true;
        } else if (!ignored && gesture != null && event.getActionMasked() == MotionEvent.ACTION_MOVE
                && gesture.move((event.getX() - startX) / density, (event.getY() - startY) / density)) {
            getParent().requestDisallowInterceptTouchEvent(true);
            // Keep selection thresholds relative to this drag, even if the previous one is settling.
            dragOrigin = bubble.getTranslationX();
            if (returnMotion != null) returnMotion.snap(dragOrigin);
            tracker = VelocityTracker.obtain();
            tracker.addMovement(event);
            renderSelection();
            return true;
        }
        return false;
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        if (gesture == null || ignored) return false;
        if (event.getPointerCount() > 1) { cancelGesture(); ignored = true; return true; }
        if (tracker != null) tracker.addMovement(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                gesture.move((event.getX() - startX) / density, (event.getY() - startY) / density);
                renderSelection();
                return true;
            case MotionEvent.ACTION_UP:
                gesture.move((event.getX() - startX) / density, (event.getY() - startY) / density);
                int selected = gesture.release(false);
                float speed = 0;
                if (tracker != null) {
                    tracker.computeCurrentVelocity(1000, dp(1350));
                    speed = tracker.getXVelocity();
                }
                resetVisuals(speed);
                if (selected >= 0) {
                    performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK);
                    actions.get(selected).run.run();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                cancelGesture(); return true;
            default: return true;
        }
    }

    private void renderSelection() {
        bubble.setTranslationX(MessageSwipe.boundedOffset(dragOrigin + gesture.offset * density,
                bubble.getLeft(), bubble.getRight(), getWidth()));
        int next = gesture.active;
        if (next == displayed) return;
        previous.animate().cancel(); previous.setAlpha(0f);
        if (displayed >= 0) {
            previous.setImageResource(actions.get(displayed).icon);
            previous.setTranslationY(0); previous.setAlpha(indicator.getAlpha());
            previous.animate().translationY(-dp(16)).alpha(0).setDuration(120).start();
        }
        displayed = next;
        indicator.animate().cancel();
        if (next < 0) { indicator.setAlpha(0f); return; }
        indicator.setImageResource(actions.get(next).icon);
        indicator.setContentDescription(actions.get(next).label);
        indicator.setTranslationY(dp(14)); indicator.setAlpha(0f);
        indicator.animate().translationY(0).alpha(1).setDuration(120).start();
    }

    private ImageView actionIcon(Context context, int accent) {
        ImageView icon = new ImageView(context);
        int inset = dp(11);
        icon.setPadding(inset, inset, inset, inset);
        icon.setImageTintList(android.content.res.ColorStateList.valueOf(
                Color.luminance(accent) > .18 ? Color.BLACK : Color.WHITE));
        return icon;
    }

    private void cancelGesture() {
        if (gesture != null) gesture.release(true);
        resetVisuals(0);
    }

    private void resetVisuals(float speed) {
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
        if (tracker != null) { tracker.recycle(); tracker = null; }
        if (returnMotion == null) {
            returnMotion = new MotionSpring(value -> bubble.setTranslationX(
                    MessageSwipe.boundedOffset(value, bubble.getLeft(), bubble.getRight(), getWidth())));
        }
        float offset = bubble.getTranslationX();
        // Keep a fast reversal from crossing the rest position.
        float velocity = offset > 0 ? Math.max(-20 * offset, speed) : Math.min(-20 * offset, speed);
        returnMotion.release(offset, velocity, 0);
        indicator.animate().alpha(0).translationY(-dp(12)).setDuration(120).start();
        previous.animate().alpha(0).setDuration(100).start();
        if (gesture != null) gesture.reset();
        displayed = -1;
    }

    @Override protected void onDetachedFromWindow() {
        if (tracker != null) { tracker.recycle(); tracker = null; }
        if (returnMotion != null) returnMotion.snap(0);
        indicator.animate().cancel(); indicator.setAlpha(0f);
        previous.animate().cancel(); previous.setAlpha(0f);
        if (gesture != null) gesture.reset();
        super.onDetachedFromWindow();
    }
}
