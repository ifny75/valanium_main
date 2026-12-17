package app.valanium;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

/** The three tab symbols share a 28-unit grid. Only the newly selected symbol moves. */
public final class TabGlyph extends View {
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path bubble = new Path(), phone = new Path(), shoulders = new Path();
    private final ValueAnimator pulse = ValueAnimator.ofFloat(0f, 1f);
    private float phase = 1f;
    private boolean active;

    public TabGlyph(Context context, AttributeSet attrs) {
        super(context, attrs);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        ink.setStrokeWidth(2.15f);
        bubble.moveTo(6, 20);
        bubble.cubicTo(-1, 13, 4, 4, 14, 4);
        bubble.cubicTo(28, 4, 29, 22, 14, 22);
        bubble.quadTo(12, 22, 10, 21.5f);
        bubble.lineTo(5, 24);
        bubble.close();
        phone.moveTo(5, 4);
        phone.quadTo(8, 1.8f, 10, 5);
        phone.lineTo(12, 9);
        phone.quadTo(12.5f, 10.5f, 10, 12);
        phone.quadTo(11.5f, 16, 16, 18);
        phone.quadTo(18, 15, 20, 16.3f);
        phone.lineTo(24, 18.5f);
        phone.quadTo(26, 20, 23.5f, 23);
        phone.cubicTo(18, 29, -2, 10, 5, 4);
        phone.close();
        shoulders.moveTo(6, 24);
        shoulders.cubicTo(2, 24, 5, 15, 14, 15);
        shoulders.cubicTo(23, 15, 26, 24, 22, 24);
        shoulders.close();
        pulse.setDuration(510);
        pulse.setInterpolator(new LinearInterpolator());
        pulse.addUpdateListener(a -> {
            phase = (float) a.getAnimatedValue();
            invalidate();
        });
    }

    void select(boolean next, int color, boolean animate) {
        ink.setColor(color);
        if (active != next) {
            active = next;
            pulse.cancel();
            phase = 1;
            if (next && animate && ValueAnimator.areAnimatorsEnabled()) pulse.start();
        }
        invalidate();
    }

    @Override protected void onDetachedFromWindow() {
        pulse.cancel();
        phase = 1;
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        float unit = Math.min(getWidth(), getHeight()) / 28f;
        canvas.save();
        canvas.translate(getWidth() / 2f, getHeight() / 2f);
        canvas.scale(unit, unit);
        canvas.translate(-14, -14);
        ink.setStyle(active ? Paint.Style.FILL : Paint.Style.STROKE);
        float lift = phase == 1 ? 0 : (float) Math.sin(Math.PI * phase);
        if (getId() == R.id.nav_chats_icon) {
            // Leave room between the speech outline and the typing dots.
            ink.setStyle(Paint.Style.STROKE);
            ink.setStrokeWidth(active ? 2.6f : 2.1f);
            canvas.drawPath(bubble, ink);
            ink.setStyle(Paint.Style.FILL);
            for (int i = 0; i < 3; i++) {
                float t = Math.max(0, Math.min(1, (phase - i * .17f) / .56f));
                canvas.drawCircle(9.5f + i * 4.5f, 13 - 3 * (float) Math.sin(t * Math.PI),
                        active ? 1.55f : 1.25f, ink);
            }
        } else if (getId() == R.id.nav_calls_icon) {
            canvas.rotate(18 * lift * (float) Math.sin(phase * 5 * Math.PI), 14, 14);
            canvas.scale(.84f, .84f, 14, 14);
            canvas.drawPath(phone, ink);
        } else {
            canvas.drawPath(shoulders, ink);
            canvas.drawCircle(14, 8 - 2.4f * lift, 4.5f, ink);
        }
        canvas.restore();
    }
}
