package app.valanium;

import android.content.Context;
import android.view.ViewGroup;
import android.widget.TextView;

/** Keep the timestamp beside a short message, and below a wrapped or wide one. */
final class MessageLine extends ViewGroup {
    private final TextView body, status;
    private final int limit, gap;
    private boolean inline;

    MessageLine(Context context, TextView body, TextView status, int limit, int gap) {
        super(context);
        this.body = body;
        this.status = status;
        this.limit = limit;
        this.gap = gap;
        addView(body);
        addView(status);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int available = MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED
                ? limit : Math.min(limit, MeasureSpec.getSize(widthSpec));
        int width = MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST);
        int height = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
        body.measure(width, height);
        status.measure(width, height);
        int combined = body.getMeasuredWidth() + gap + status.getMeasuredWidth();
        inline = body.getLineCount() == 1 && status.getLineCount() == 1 && combined <= available;
        int w = inline ? combined : Math.max(body.getMeasuredWidth(), status.getMeasuredWidth());
        int h = inline ? Math.max(body.getMeasuredHeight(), status.getMeasuredHeight())
                : body.getMeasuredHeight() + gap / 3 + status.getMeasuredHeight();
        setMeasuredDimension(resolveSize(w, widthSpec), resolveSize(h, heightSpec));
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
        int x = rtl ? getWidth() - body.getMeasuredWidth() : 0;
        int y = inline ? (getHeight() - body.getMeasuredHeight()) / 2 : 0;
        body.layout(x, y, x + body.getMeasuredWidth(), y + body.getMeasuredHeight());
        int end = rtl ? 0 : getWidth() - status.getMeasuredWidth();
        status.layout(end, getHeight() - status.getMeasuredHeight(),
                end + status.getMeasuredWidth(), getHeight());
    }
}
