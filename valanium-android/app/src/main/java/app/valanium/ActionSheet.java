package app.valanium;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Bottom panel shared by conversation actions and privacy choices. */
final class ActionSheet extends Dialog {
    private final LinearLayout panel, rows;
    private final int ink, accent, subdued;
    private final boolean light;
    private final MotionSpring spring;
    private float dragStart;

    ActionSheet(Activity host, String title, int ink, int accent, int subdued, boolean light) {
        super(host, android.R.style.Theme_Material_Dialog_NoActionBar);
        this.light = light;
        this.ink = ink;
        this.accent = accent;
        this.subdued = subdued;
        int surface = light ? Color.WHITE : 0xff1b1b20;
        Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        window.setWindowAnimations(0);
        window.setDimAmount(light ? .22f : .38f);
        if ((host.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0)
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        setCanceledOnTouchOutside(true);
        setTitle(title);

        panel = new LinearLayout(host);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(10), 0, dp(10), dp(10));
        panel.setBackground(round(surface, 26));
        panel.setClipToOutline(true);
        spring = new MotionSpring(value -> panel.setTranslationY(value));

        LinearLayout handle = new LinearLayout(host) {
            @Override public boolean performClick() {
                super.performClick();
                dismiss();
                return true;
            }

            @Override public boolean onTouchEvent(MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        spring.snap(panel.getTranslationY());
                        dragStart = event.getRawY() - panel.getTranslationY();
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        spring.snap(Math.max(0, event.getRawY() - dragStart));
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (panel.getTranslationY() > Math.min(dp(76), panel.getHeight() * .28f))
                            return performClick();
                        if (event.getY() < dp(20) && Math.abs(event.getRawY() - dragStart) < dp(6))
                            return performClick();
                        break;
                    case MotionEvent.ACTION_CANCEL: break;
                    default: return true;
                }
                spring.animateTo(0);
                return true;
            }
        };
        handle.setOrientation(LinearLayout.VERTICAL);
        handle.setGravity(Gravity.CENTER_HORIZONTAL);
        handle.setPadding(dp(10), dp(9), 0, dp(4));
        View grip = new View(host);
        grip.setBackground(round(light ? 0xffd5d6dd : 0xff55555c, 3));
        handle.addView(grip, dp(38), dp(4));
        LinearLayout heading = horizontal();
        TextView caption = text(title, 17, ink);
        if (android.os.Build.VERSION.SDK_INT >= 28) caption.setAccessibilityHeading(true);
        heading.addView(caption, new LinearLayout.LayoutParams(0, -2, 1));
        ImageButton close = new ImageButton(host);
        close.setContentDescription(host.getString(R.string.sheet_close));
        close.setImageResource(R.drawable.ic_sheet_close);
        close.setImageTintList(ColorStateList.valueOf(subdued));
        close.setBackground(ripple(Color.TRANSPARENT));
        close.setOnClickListener(v -> dismiss());
        heading.addView(close, dp(48), dp(48));
        handle.addView(heading, -1, -2);
        panel.addView(handle, -1, -2);

        ScrollView scroll = new ScrollView(host);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        rows = new LinearLayout(host);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows, -1, -2);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, -2, 1));
        android.widget.FrameLayout frame = new android.widget.FrameLayout(host);
        frame.setPadding(dp(9), dp(16), dp(9), dp(10));
        frame.addView(panel, -1, -2);
        setContentView(frame);
    }

    private int dp(int value) {
        return Math.round(value * getContext().getResources().getDisplayMetrics().density);
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(radius));
        return bg;
    }

    private RippleDrawable ripple(int fill) {
        return new RippleDrawable(ColorStateList.valueOf(light ? 0x17000000 : 0x24ffffff),
                round(fill, 16), round(Color.WHITE, 16));
    }

    private LinearLayout horizontal() {
        LinearLayout line = new LinearLayout(getContext());
        line.setGravity(Gravity.CENTER_VERTICAL);
        return line;
    }

    private TextView text(String value, int size, int color) {
        TextView view = new TextView(getContext());
        view.setText(value);
        view.setTextSize(size);
        view.setTypeface(getContext().getResources().getFont(size >= 17 ? R.font.inter_medium : R.font.inter_regular));
        view.setTextColor(color);
        return view;
    }

    private void activate(View view, Runnable action) {
        view.setFocusable(true);
        view.setOnClickListener(v -> {
            dismiss();
            action.run();
        });
    }

    void options(String[] labels, int selected, java.util.function.IntConsumer onSelect) {
        for (int i = 0; i < labels.length; i++) {
            final int index = i;
            row(labels[i], 0, false, selected == i, () -> onSelect.accept(index));
        }
    }

    void action(String label, int icon, Runnable action) {
        row(label, icon, icon == R.drawable.ic_delete, false, action);
    }

    private void row(String label, int icon, boolean destructive, boolean selected, Runnable action) {
        int color = destructive ? (light ? 0xffbc2c3c : 0xffff8691) : ink;
        LinearLayout line = horizontal();
        line.setSelected(selected);
        line.setPadding(dp(12), dp(8), dp(14), dp(8));
        line.setMinimumHeight(dp(52));
        line.setBackground(ripple(selected ? 0x22000000 | (accent & 0x00ffffff) : Color.TRANSPARENT));
        if (icon != 0) {
            ImageView image = new ImageView(getContext());
            image.setImageResource(icon);
            image.setImageTintList(ColorStateList.valueOf(color));
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(21), dp(21));
            params.setMarginEnd(dp(16));
            line.addView(image, params);
        }
        line.addView(text(label, 15, color), new LinearLayout.LayoutParams(0, -2, 1));
        if (selected) {
            ImageView check = new ImageView(getContext());
            check.setImageResource(R.drawable.ic_messenger_check);
            check.setImageTintList(ColorStateList.valueOf(accent));
            line.addView(check, dp(21), dp(21));
        }
        activate(line, action);
        rows.addView(line, -1, -2);
    }

    void content(View view) {
        rows.addView(view, -1, -2);
    }

    void input(android.widget.EditText field) {
        field.setTextColor(ink);
        field.setTextSize(16);
        field.setBackground(round(light ? 0xfff2f2f6 : 0xff29292f, 16));
        field.setPadding(dp(15), dp(14), dp(15), dp(14));
        field.setSelection(field.length());
        content(field);
        field.requestFocus();
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    void explanation(String value) {
        TextView hint = text(value, 14, subdued);
        hint.setLineSpacing(dp(2), 1f);
        hint.setPadding(dp(12), dp(4), dp(12), dp(14));
        rows.addView(hint, -1, -2);
    }

    void divider() {
        View divider = new View(getContext());
        divider.setBackgroundColor(light ? 0x13000000 : 0x1fffffff);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, dp(1));
        params.setMargins(dp(12), dp(5), dp(12), dp(5));
        rows.addView(divider, params);
    }

    void reactions(String[] choices, java.util.function.Consumer<String> send) {
        LinearLayout line = horizontal();
        line.setBackground(round(light ? 0xfff3f4f7 : 0xff29292f, 20));
        for (String emoji : choices) {
            TextView item = text(emoji, 23, ink);
            item.setGravity(Gravity.CENTER);
            item.setBackground(ripple(Color.TRANSPARENT));
            item.setMinimumHeight(dp(56));
            activate(item, () -> send.accept(emoji));
            line.addView(item, new LinearLayout.LayoutParams(0, -2, 1));
        }
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(6);
        rows.addView(line, params);
    }

    @Override public void show() {
        super.show();
        getWindow().setLayout(Math.min(dp(540), getContext().getResources().getDisplayMetrics().widthPixels), -2);
        spring.snap(dp(56));
        spring.animateTo(0);
    }

    @Override protected void onStop() {
        spring.snap(0);
        super.onStop();
    }
}
