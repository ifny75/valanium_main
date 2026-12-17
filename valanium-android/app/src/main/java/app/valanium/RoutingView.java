package app.valanium;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Route preferences and a single preview of the configured path, independent of live status. */
public final class RoutingView extends LinearLayout {
    public interface OnModeChangedListener { void onModeChanged(String mode); }

    private static final String[] MODES = {"auto", "basic", "onion"};
    private static final int[] TITLES = {R.string.transport_auto_title, R.string.transport_basic_title,
            R.string.transport_onion_title};
    private static final int[] HINTS = {R.string.transport_auto_hint, R.string.transport_basic_hint,
            R.string.transport_onion_card_hint};
    private static final int[] SYMBOLS = {R.drawable.ic_pulse, R.drawable.routing_database, R.drawable.routing_tor};

    private final TextView[] titles = new TextView[MODES.length], hints = new TextView[MODES.length];
    private final ImageView[] icons = new ImageView[MODES.length], checks = new ImageView[MODES.length];
    private OnModeChangedListener listener;
    private LinearLayout path;
    private int selected = 2;
    private int accent = 0xffa4afff, ink = Color.WHITE, secondary = Color.LTGRAY;

    public RoutingView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setOrientation(VERTICAL);
        setTag(R.id.self_colored_tag, true);
        for (int i = 0; i < MODES.length; i++) {
            LinearLayout row = new LinearLayout(context);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(64));
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            row.setFocusable(true);
            final int index = i;
            row.setOnClickListener(v -> {
                if (selected == index) return;
                setMode(MODES[index]);
                if (listener != null) listener.onModeChanged(MODES[index]);
            });
            icons[i] = icon(SYMBOLS[i]);
            row.addView(icons[i], dp(21), dp(21));
            LinearLayout copy = new LinearLayout(context);
            copy.setOrientation(VERTICAL);
            copy.setPadding(dp(12), 0, dp(8), 0);
            titles[i] = text(TITLES[i], 15);
            hints[i] = text(HINTS[i], 12);
            hints[i].setPadding(0, dp(3), 0, 0);
            copy.addView(titles[i]);
            copy.addView(hints[i]);
            row.addView(copy, new LayoutParams(0, -2, 1));
            checks[i] = icon(R.drawable.ic_messenger_check);
            row.addView(checks[i], dp(20), dp(20));
            addView(row, -1, -2);
        }
        render();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView text(int resource, int size) {
        TextView view = new TextView(getContext());
        view.setText(resource);
        view.setTextSize(size);
        view.setTypeface(getResources().getFont(size == 15 ? R.font.inter_medium : R.font.inter_regular));
        return view;
    }

    private ImageView icon(int resource) {
        ImageView view = new ImageView(getContext());
        view.setImageResource(resource);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        view.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    void attachPath(LinearLayout container) {
        path = container;
        path.setTag(R.id.self_colored_tag, true);
        render();
    }

    public void setMode(String mode) {
        for (int i = 0; i < MODES.length; i++) {
            if (MODES[i].equals(mode) && selected != i) {
                selected = i;
                render();
            }
        }
    }

    public void setOnModeChangedListener(OnModeChangedListener value) { listener = value; }

    void setPalette(int accent, int ink, int secondary) {
        this.accent = accent;
        this.ink = ink;
        this.secondary = secondary;
        render();
    }

    private void render() {
        int tint = (accent & 0x00ffffff) | 0x20000000;
        for (int i = 0; i < MODES.length; i++) {
            boolean active = i == selected;
            View row = getChildAt(i);
            row.setSelected(active);
            GradientDrawable fill = new GradientDrawable();
            fill.setColor(active ? tint : Color.TRANSPARENT);
            fill.setCornerRadius(dp(16));
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(tint), fill, null));
            titles[i].setTextColor(active ? accent : ink);
            hints[i].setTextColor(secondary);
            icons[i].setImageTintList(ColorStateList.valueOf(active ? accent : secondary));
            checks[i].setVisibility(active ? VISIBLE : INVISIBLE);
            checks[i].setImageTintList(ColorStateList.valueOf(accent));
        }
        if (path == null) return;
        path.removeAllViews();
        addNode(R.drawable.routing_laptop, R.string.route_device);
        if (selected == 2) {
            addNode(R.drawable.routing_tor, R.string.route_tor);
            addNode(R.drawable.routing_database, R.string.route_onion);
        } else {
            addNode(SYMBOLS[selected], TITLES[selected]);
        }
        addNode(R.drawable.routing_envelope, R.string.route_main);
    }

    private void addNode(int symbol, int name) {
        if (path.getChildCount() != 0) {
            View link = new View(getContext());
            link.setBackgroundColor((accent & 0x00ffffff) | 0x77000000);
            LayoutParams params = new LayoutParams(dp(14), dp(1));
            params.topMargin = dp(19);
            path.addView(link, params);
        }
        LinearLayout node = new LinearLayout(getContext());
        node.setOrientation(VERTICAL);
        node.setGravity(Gravity.CENTER_HORIZONTAL);
        ImageView image = icon(symbol);
        image.setPadding(dp(9), dp(9), dp(9), dp(9));
        image.setImageTintList(ColorStateList.valueOf(accent));
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor((accent & 0x00ffffff) | 0x20000000);
        image.setBackground(circle);
        node.addView(image, dp(38), dp(38));
        TextView caption = text(name, 12);
        caption.setGravity(Gravity.CENTER);
        caption.setTextColor(ink);
        caption.setPadding(0, dp(5), 0, 0);
        node.addView(caption, -1, -2);
        path.addView(node, new LayoutParams(0, -2, 1));
    }
}
