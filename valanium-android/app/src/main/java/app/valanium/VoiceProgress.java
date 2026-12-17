package app.valanium;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** A stylised progress track. The recording format has no amplitude samples. */
final class VoiceProgress extends View {
    private static final int[] HEIGHTS = {5, 9, 6, 4, 7, 10, 8, 5, 4, 6, 5, 9, 7, 4, 7, 6, 5, 8, 10, 7, 4};
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float fraction;

    VoiceProgress(Context context, int color) {
        super(context);
        paint.setColor(color);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(2.4f * getResources().getDisplayMetrics().density);
    }

    void setProgress(int value) {
        fraction = value / 1000f;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        float mid = getHeight() / 2f;
        int count = Math.max(1, (int) (getWidth() / (paint.getStrokeWidth() * 1.8f)));
        float step = getWidth() / (float) count;
        for (int i = 0; i < count; i++) {
            float x = (i + .5f) * step;
            float half = mid * HEIGHTS[i % HEIGHTS.length] / 12f;
            paint.setAlpha(x < getWidth() * fraction ? 255 : 70);
            canvas.drawLine(x, mid - half, x, mid + half, paint);
        }
    }
}
