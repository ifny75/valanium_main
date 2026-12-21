package app.valanium;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.util.Base64;
import org.json.JSONObject;

/** One bar renderer for the moving microphone trace and the entire saved clip. */
final class VoiceProgress extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float fraction;
    private byte[] levels = new byte[0];
    private VoiceEnvelope live;
    private long sampleAt;

    VoiceProgress(Context context, int color) {
        super(context);
        paint.setColor(color);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(2.5f * getResources().getDisplayMetrics().density);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }
    void setColor(int color) { paint.setColor(color); invalidate(); }
    void showLive(VoiceEnvelope input) {
        live = input;
        sampleAt = android.os.SystemClock.elapsedRealtime();
        invalidate();
    }
    void bind(JSONObject content) {
        String encoded = content.optString("waveform");
        if (!encoded.isEmpty() && encoded.length() <= 512) {
            try { levels = Base64.decode(encoded, Base64.NO_WRAP); }
            catch (IllegalArgumentException ignored) { levels = new byte[0]; }
        }
        if (levels.length == 0) VoiceDecoder.load(this, content.optString("data"));
    }
    void setLevels(byte[] samples) { levels = samples; invalidate(); }

    void setProgress(int value) {
        fraction = value / 1000f;
        invalidate();
    }

    @Override protected void onDraw(Canvas canvas) {
        float mid = getHeight() / 2f, radius = paint.getStrokeWidth()/2f;
        int count = Math.max(1, (int) (getWidth() / (paint.getStrokeWidth() * 1.8f)));
        float step = getWidth() / (float) count;
        float slide = live == null || !android.animation.ValueAnimator.areAnimatorsEnabled() ? 1f
                : Math.min(1f,(android.os.SystemClock.elapsedRealtime()-sampleAt)/(float)VoiceEnvelope.INTERVAL);
        for (int i=0; i<count; i++) {
            float x = (i + .5f) * step;
            int value = 0;
            if (live != null) {
                int back = count - i - 1;
                value = Math.round(live.recent(back+1)*(1-slide)+live.recent(back)*slide);
            } else if (levels.length>0) {
                int from = i*levels.length/count;
                int end = Math.max(from+1, (i+1)*levels.length/count);
                for (int j=from; j<end; j++) value = Math.max(value, levels[j] & 255);
            }
            float half = radius*.3f + Math.max(0,mid - radius*1.5f) * value / 255f;
            paint.setAlpha(live!=null ? (value>0 ? 240 : 70) : x < getWidth()*fraction ? 255 : 110);
            canvas.drawLine(x, mid-half, x, mid+half, paint);
        }
        if (slide<1f) postInvalidateOnAnimation();
    }
}
