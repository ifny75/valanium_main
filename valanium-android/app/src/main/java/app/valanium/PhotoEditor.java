package app.valanium;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.util.Base64;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.GestureDetector;
import android.widget.ScrollView;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;

/**
 * Правка снимка перед отправкой: кадр, поворот, отражение, тон.
 *
 * Всё считается на месте, в {@link Bitmap}. Исходник никуда не уходит и нигде не
 * остаётся: наружу выходит только пережатый JPEG, который и попадает в
 * шифрованное сообщение. Метаданные снимка — EXIF с геопозицией, моделью камеры
 * и временем — при этом теряются. Это не побочный эффект, а одна из причин гнать
 * фотографию через перерисовку, а не отправлять файл как есть.
 *
 * <p>Класс намеренно ничего не знает ни о сети, ни о ядре: он получает исходник
 * и отдаёт base64 через {@link Result}.
 */
final class PhotoEditor {

    /** Длинная сторона рабочего изображения. Больше в переписке не нужно. */
    private static final int WORK_MAX_SIDE = 1600;
    /** Минимальная сторона кадра: меньше уже не кадрирование, а промах. */
    private static final int MIN_CROP = 48;

    interface Result {
        void ready(String base64, int width, int height);
    }

    private final Activity activity;
    private final Bitmap source;
    private final int maxBase64;
    private final int outputMaxSide;
    private final Result result;

    /** Исходник, уже повёрнутый и отражённый. */
    private Bitmap work;
    /** Кадр в координатах {@link #work}. */
    private RectF crop;
    private int rotation;
    private boolean flipped;
    /** 0 — свободное соотношение. */
    private float ratio;
    private int quality = 82;
    private int brightness = 100;
    private int contrast = 100;
    private int saturation = 100;

    private static final class Stroke {
        final Path path = new Path();
        final int color;
        final float width;
        Stroke(int color, float width) { this.color = color; this.width = width; }
    }
    private final java.util.List<Stroke> strokes = new java.util.ArrayList<>();
    private boolean drawing;
    private int ink = Color.RED;
    private float brushWidth = 8f;

    private void drawStrokes(Canvas canvas) {
        Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
        brush.setStyle(Paint.Style.STROKE);
        brush.setStrokeCap(Paint.Cap.ROUND);
        brush.setStrokeJoin(Paint.Join.ROUND);
        for (Stroke stroke : strokes) {
            brush.setColor(stroke.color); brush.setStrokeWidth(stroke.width);
            canvas.drawPath(stroke.path, brush);
        }
    }

    private void transformStrokes(Matrix matrix) {
        for (Stroke stroke : strokes) stroke.path.transform(matrix);
    }

    private CropView view;
    private TextView size;
    private Button send;
    private SeekBar zoomBar;
    private TextView zoomLabel;

    PhotoEditor(Activity activity, Bitmap source, float ratio, int maxBase64, Result result) {
        this(activity,source,ratio,maxBase64,WORK_MAX_SIDE,result);
    }
    PhotoEditor(Activity activity, Bitmap source, float ratio, int maxBase64, int outputMaxSide,Result result) {
        this.activity = activity;
        this.source = source;
        this.ratio = ratio;
        this.maxBase64 = maxBase64;
        this.outputMaxSide=outputMaxSide;
        this.result = result;
    }

    private int primary, surface, muted, text, contrastText;
    private final java.util.List<SeekBar> adjustments = new java.util.ArrayList<>();
    private LinearLayout ratios;
    private boolean avatar;
    private float originalRatio;

    private android.graphics.drawable.GradientDrawable pill(int fill) {
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(dp(22));
        return bg;
    }
    private void select(LinearLayout row, int index) {
        for (int i=0; i<row.getChildCount(); i++) {
            Button item = (Button)row.getChildAt(i);
            item.setSelected(i==index);
            item.setTextColor(i==index ? contrastText : text);
            item.setBackground(pill(i==index ? primary : surface));
        }
    }

    void show() {
        rebuildWork();
        resetCrop();
        avatar = ratio==1;
        originalRatio = ratio;
        android.content.SharedPreferences prefs = activity.getSharedPreferences("appearance",0);
        boolean light = "light".equals(prefs.getString("theme","dark"));
        primary = prefs.getInt("accent_color",0xff5264ff);
        surface = light ? 0xffeceef3 : 0xff25262d;
        muted = light ? 0xff575967 : 0xffb5b6c1;
        text = light ? 0xff16171d : Color.WHITE;
        contrastText = Color.luminance(primary)>.42 ? 0xff111217 : Color.WHITE;
        int background = light ? Color.WHITE : 0xff101115;
        android.app.Dialog dialog = new android.app.Dialog(activity, android.R.style.Theme_Material_NoActionBar);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        android.view.Window window = dialog.getWindow();
        if ((activity.getWindow().getAttributes().flags & android.view.WindowManager.LayoutParams.FLAG_SECURE)!=0)
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(background);
        root.setOnApplyWindowInsetsListener((v,insets)->{
            v.setPadding(insets.getSystemWindowInsetLeft(),insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(),insets.getSystemWindowInsetBottom());
            return insets;
        });
        if (android.os.Build.VERSION.SDK_INT>=30) window.setDecorFitsSystemWindows(false);
        else window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE|View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN|View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        window.setStatusBarColor(Color.TRANSPARENT); window.setNavigationBarColor(Color.TRANSPARENT);
        if (light) window.getDecorView().setSystemUiVisibility(window.getDecorView().getSystemUiVisibility()
                |View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);

        LinearLayout top = new LinearLayout(activity);
        top.setGravity(Gravity.CENTER_VERTICAL); top.setPadding(dp(10),dp(8),dp(10),dp(8));
        Button back = tool(I18n.t("Отмена"),dialog::dismiss,0);
        back.setBackground(null);
        top.addView(back, new LinearLayout.LayoutParams(-2,dp(44)));
        size = new TextView(activity);
        size.setTextColor(muted); size.setGravity(Gravity.CENTER); size.setTextSize(12);
        size.setMaxLines(2);
        top.addView(size,new LinearLayout.LayoutParams(0,-2,1));
        send = tool(I18n.t(avatar ? "Сохранить" : "Отправить"),()->{
            Rendered rendered = render();
            if (rendered==null) return;
            dialog.dismiss();
            result.ready(rendered.base64,rendered.width,rendered.height);
        },0);
        send.setPadding(dp(15),0,dp(15),0);
        send.setBackground(pill(primary)); send.setTextColor(contrastText);
        top.addView(send,new LinearLayout.LayoutParams(-2,dp(44)));
        root.addView(top,new LinearLayout.LayoutParams(-1,-2));

        view = new CropView(activity);
        view.setBackgroundColor(0xff08090c);
        root.addView(view,new LinearLayout.LayoutParams(-1,0,1));

        LinearLayout controls = new LinearLayout(activity);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(12),dp(10),dp(12),dp(10));
        root.addView(controls,new LinearLayout.LayoutParams(-1,-2));
        LinearLayout tabs = new LinearLayout(activity);
        tabs.setBackground(pill(surface));
        controls.addView(tabs,new LinearLayout.LayoutParams(-1,dp(42)));
        android.widget.FrameLayout panels = new android.widget.FrameLayout(activity);
        controls.addView(panels, new LinearLayout.LayoutParams(-1,dp(160)));
        LinearLayout[] pages = new LinearLayout[3];
        String[] titles={"Кадр","Настроить","Рисовать"};
        for (int i=0;i<pages.length;i++) {
            final int mode=i;
            ScrollView scroll = new ScrollView(activity);
            scroll.setVerticalScrollBarEnabled(false);
            pages[i]=new LinearLayout(activity);
            pages[i].setOrientation(LinearLayout.VERTICAL);
            scroll.addView(pages[i]);
            panels.addView(scroll,new android.widget.FrameLayout.LayoutParams(-1,-1));
            scroll.setVisibility(i==0?View.VISIBLE:View.GONE);
            tabs.addView(tool(I18n.t(titles[i]),()->{
                drawing = mode==2;
                for(int j=0;j<3;j++) panels.getChildAt(j).setVisibility(mode==j?View.VISIBLE:View.GONE);
                select(tabs,mode);
                view.invalidate();
                if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    scroll.setAlpha(.45f);
                    scroll.animate().alpha(1).setDuration(150).start();
                }
            },0));
        }
        select(tabs,0);
        LinearLayout zoomControl = (LinearLayout)slider(I18n.t("Масштаб"),100,800,100,
                value -> view.zoomTo(value/100f,view.cropOnScreen().centerX(),view.cropOnScreen().centerY()));
        zoomBar=(SeekBar)zoomControl.getChildAt(1);
        zoomLabel=(TextView)zoomControl.getChildAt(0);
        view.updateZoomLabel();
        pages[0].addView(zoomControl);
        if (!avatar) {
            ratios=(LinearLayout)ratioRow();
            pages[0].addView(ratios);
            select(ratios,0);
        }
        pages[0].addView(toolRow());
        if (avatar) {
            TextView hint=new TextView(activity);
            hint.setText(I18n.t("Двойное касание меняет масштаб. Перетащите фото внутри рамки."));
            hint.setTextColor(muted); hint.setGravity(Gravity.CENTER); hint.setTextSize(12);
            hint.setPadding(dp(8),dp(10),dp(8),0); pages[0].addView(hint);
        }
        pages[1].addView(slider(I18n.t("Яркость"),50,160,brightness,v->brightness=v));
        pages[1].addView(slider(I18n.t("Контраст"),50,160,contrast,v->contrast=v));
        pages[1].addView(slider(I18n.t("Насыщенность"),0,200,saturation,v->saturation=v));
        pages[1].addView(slider(I18n.t("Качество"),40,95,quality,v->quality=v));
        pages[2].addView(slider(I18n.t("Кисть"),2,40,8,v->brushWidth=v));
        LinearLayout palette = new LinearLayout(activity);
        int[] colors={0xfffa524f,0xffffbf36,0xff55d89c,0xff529bfa,Color.WHITE,Color.BLACK};
        String[] names={"Красный","Жёлтый","Зелёный","Синий","Белый","Чёрный"};
        ink=colors[0];
        for (int i=0;i<colors.length;i++) {
            int color=colors[i];
            android.widget.ImageButton swatch = new android.widget.ImageButton(activity);
            swatch.setContentDescription(I18n.t(names[i]));
            swatch.setBackground(null);
            android.graphics.drawable.GradientDrawable circle=pill(color);
            circle.setSize(dp(30),dp(30));circle.setStroke(dp(1),muted);
            swatch.setImageDrawable(circle);
            swatch.setOnClickListener(v->{
                ink=color;
                for(int j=0;j<palette.getChildCount();j++){
                    View item=palette.getChildAt(j); item.setSelected(item==v);
                    item.setAlpha(item==v?1f:.62f);item.setScaleX(item==v?1.18f:1f);item.setScaleY(item.getScaleX());
                }
            });
            palette.addView(swatch,new LinearLayout.LayoutParams(0,dp(48),1));
        }
        palette.getChildAt(0).performClick();
        pages[2].addView(palette);
        pages[2].addView(tool(I18n.t("Отменить штрих"),()->{
            if (!strokes.isEmpty()) strokes.remove(strokes.size()-1);
            view.invalidate();updateEstimate();
        },0),new LinearLayout.LayoutParams(-1,dp(44)));

        root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            int available=b-t-v.getPaddingTop()-v.getPaddingBottom();
            int h=Math.max(dp(52),Math.min(dp(160),available-dp(280)));
            if (panels.getLayoutParams().height!=h) {
                panels.getLayoutParams().height=h;
                panels.post(panels::requestLayout);
            }
        });
        dialog.setContentView(root);
        dialog.show();
        window.setLayout(-1,-1);
        updateEstimate();
    }

    // --- сборка изображения ---------------------------------------------------

    /** Пересобирает {@link #work} с учётом поворота и отражения. */
    private void rebuildWork() {
        Matrix matrix = new Matrix();
        matrix.postRotate(rotation);
        if (flipped) matrix.postScale(-1, 1);

        Bitmap turned = Bitmap.createBitmap(source, 0, 0, source.getWidth(), source.getHeight(), matrix, true);
        float scale = Math.min(1f, (float) WORK_MAX_SIDE / Math.max(turned.getWidth(), turned.getHeight()));
        if (scale < 1f) {
            int width = Math.max(1, Math.round(turned.getWidth() * scale));
            int height = Math.max(1, Math.round(turned.getHeight() * scale));
            Bitmap scaled = Bitmap.createScaledBitmap(turned, width, height, true);
            if (scaled != turned && turned != source) turned.recycle();
            turned = scaled;
        }
        if (work != null && work != source) work.recycle();
        work = turned;
    }

    /** Кадр по умолчанию: всё изображение, подрезанное под соотношение. */
    private void resetCrop() {
        if (view != null) view.resetViewport();
        float width = work.getWidth();
        float height = work.getHeight();
        if (ratio == 0) {
            crop = new RectF(0, 0, width, height);
            return;
        }
        float cropWidth = width;
        float cropHeight = width / ratio;
        if (cropHeight > height) {
            cropHeight = height;
            cropWidth = height * ratio;
        }
        float left = (width - cropWidth) / 2;
        float top = (height - cropHeight) / 2;
        crop = new RectF(left, top, left + cropWidth, top + cropHeight);
    }

    private ColorMatrixColorFilter filter() {
        ColorMatrix matrix = new ColorMatrix();
        matrix.setSaturation(saturation / 100f);

        // Яркость — сдвиг, контраст — масштаб вокруг середины диапазона.
        float c = contrast / 100f;
        float b = (brightness - 100) * 255f / 100f;
        float shift = 127.5f * (1 - c) + b;
        ColorMatrix tone = new ColorMatrix(new float[]{
                c, 0, 0, 0, shift,
                0, c, 0, 0, shift,
                0, 0, c, 0, shift,
                0, 0, 0, 1, 0,
        });
        matrix.postConcat(tone);
        return new ColorMatrixColorFilter(matrix);
    }

    private static final class Rendered {
        final String base64;
        final int width;
        final int height;

        Rendered(String base64, int width, int height) {
            this.base64 = base64;
            this.width = width;
            this.height = height;
        }
    }

    /** Итоговый JPEG. Качество снижается, пока результат не влезет в лимит. */
    private Rendered render() {
        int width = Math.max(1, Math.round(crop.width()));
        int height = Math.max(1, Math.round(crop.height()));
        float resize=Math.min(1f,(float)outputMaxSide/Math.max(width,height));
        width=Math.max(1,Math.round(width*resize));height=Math.max(1,Math.round(height*resize));

        Bitmap out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        canvas.drawColor(Color.BLACK);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        paint.setColorFilter(filter());
        Rect src = new Rect(Math.round(crop.left), Math.round(crop.top),
                Math.round(crop.right), Math.round(crop.bottom));
        canvas.drawBitmap(work, src, new Rect(0, 0, width, height), paint);

        canvas.save();
        canvas.scale((float)width / crop.width(), (float)height / crop.height());
        canvas.translate(-crop.left, -crop.top);
        drawStrokes(canvas);
        canvas.restore();

        int attempt = quality;
        String encoded = null;
        while (attempt >= 40) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            out.compress(Bitmap.CompressFormat.JPEG, attempt, buffer);
            encoded = Base64.encodeToString(buffer.toByteArray(), Base64.NO_WRAP);
            if (encoded.length() <= maxBase64) break;
            attempt -= 10;
        }
        out.recycle();

        if (encoded == null || encoded.length() > maxBase64) return null;
        return new Rendered(encoded, width, height);
    }

    /** Показывает вес результата: иначе отказ прилетает уже при отправке. */
    private final Runnable estimateTask=this::estimateNow;
    private void updateEstimate() {
        if(view==null)return;view.removeCallbacks(estimateTask);view.postDelayed(estimateTask,120);
    }
    private void estimateNow() {
        Rendered rendered = render();
        if (rendered == null) {
            size.setText(I18n.t("не помещается — уменьшите кадр"));
            if (send != null) send.setEnabled(false);
            return;
        }
        int kb = Math.round(rendered.base64.length() * 0.75f / 1024);
        size.setText(rendered.width + "×" + rendered.height + " · " + kb + I18n.t(" КБ"));
        if (send != null) send.setEnabled(true);
    }

    // --- органы управления ------------------------------------------------------

    private View ratioRow() {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        params.topMargin = dp(9);
        row.setLayoutParams(params);

        String[][] options = {{I18n.t("Свободно"), "0"}, {"1:1", "1"}, {"4:3", "1.3333"}, {"16:9", "1.7778"}};
        for (String[] option : options) {
            Button button = tool(option[0],()->{},row.getChildCount()==0?0:dp(4));
            button.setOnClickListener(v -> {
                select(row,row.indexOfChild(v));
                ratio = Float.parseFloat(option[1]);
                resetCrop();
                view.invalidate();
                updateEstimate();
            });
            row.addView(button);
        }
        return row;
    }

    private View toolRow() {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44));
        params.topMargin = dp(5);
        row.setLayoutParams(params);

        row.addView(tool(I18n.t("Повернуть"), () -> {
            Matrix turn = new Matrix();
            if (flipped) turn.setValues(new float[]{0, 1, 0, -1, 0, work.getWidth(), 0, 0, 1});
            else turn.setValues(new float[]{0, -1, work.getHeight(), 1, 0, 0, 0, 0, 1});
            transformStrokes(turn);
            rotation = (rotation + 90) % 360;
            rebuildWork();
            resetCrop();
            view.invalidate();
            updateEstimate();
        }, 0));
        row.addView(tool(I18n.t("Отразить"), () -> {
            Matrix mirror = new Matrix();
            mirror.setValues(new float[]{-1, 0, work.getWidth(), 0, 1, 0, 0, 0, 1});
            transformStrokes(mirror);
            flipped = !flipped;
            rebuildWork();
            view.invalidate();
            updateEstimate();
        }, dp(4)));
        row.addView(tool(I18n.t("Сбросить"), () -> {
            strokes.clear();
            rotation = 0;
            flipped = false;
            brightness = contrast = saturation = 100;
            quality=82; brushWidth=8f; ratio=originalRatio;
            if(ratios!=null) select(ratios,0);
            for(SeekBar bar:adjustments) bar.setProgress((Integer)bar.getTag());
            rebuildWork();
            resetCrop();
            view.invalidate();
            updateEstimate();
        }, dp(4)));
        return row;
    }

    private Button tool(String caption, Runnable action, int leftMargin) {
        Button button = new Button(activity, null, 0, R.style.Valanium_Button_Dark_Small);
        button.setText(caption);
        button.setTextSize(12);
        button.setAllCaps(false);
        button.setMinWidth(0); button.setMinimumWidth(0);
        button.setPadding(dp(4),0,dp(4),0);
        button.setGravity(Gravity.CENTER); button.setSingleLine();
        button.setTextColor(text); button.setBackgroundTintList(null);
        button.setBackground(pill(surface));
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        params.leftMargin = leftMargin;
        button.setLayoutParams(params);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private interface OnValue {
        void changed(int value);
    }

    private View slider(String caption, int min, int max, int value, OnValue listener) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView label = new TextView(activity);
        label.setText(caption);
        label.setTextColor(muted);
        label.setTextSize(12);
        label.setLayoutParams(new LinearLayout.LayoutParams(dp(105),
                LinearLayout.LayoutParams.WRAP_CONTENT));
        row.addView(label);

        SeekBar bar = new SeekBar(activity);
        bar.setMax(max - min);
        bar.setProgress(value - min);
        bar.setContentDescription(caption);
        if (min!=100) {bar.setTag(value-min);adjustments.add(bar);}
        int tint=Color.luminance(primary)>.8 && Color.luminance(surface)>.6 ? 0xff5366ed : primary;
        bar.setThumbTintList(android.content.res.ColorStateList.valueOf(tint));
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(tint));
        bar.setLayoutParams(new LinearLayout.LayoutParams(0, dp(40), 1f));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {listener.changed(min + progress); view.invalidate();updateEstimate();}
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        row.addView(bar);
        return row;
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    // --- холст с рамкой кадра -----------------------------------------------------

    /**
     * Показывает изображение вписанным и даёт таскать рамку.
     *
     * Масштаб считается явно, а не отдаётся на откуп ImageView: рамка живёт в
     * координатах изображения, и без известного масштаба её нечем переводить в
     * пиксели экрана.
     */
    private final class CropView extends View {

        private final Paint framePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shadePaint = new Paint();
        private final Paint imagePaint = new Paint(Paint.FILTER_BITMAP_FLAG);

        /** Что тянем: null — всю рамку, иначе угол. */
        private String handle;
        private float startX;
        private float startY;
        private RectF startCrop, startFrame;
        private float zoom=1f, panX, panY, startPanX, startPanY;
        private boolean transformed;
        private final ScaleGestureDetector scaler;
        private final GestureDetector gestures;
        private final Runnable estimate = () -> updateEstimate();

        CropView(Activity context) {
            super(context);
            framePaint.setStyle(Paint.Style.STROKE);
            framePaint.setStrokeWidth(dp(2));
            framePaint.setColor(Color.WHITE);
            shadePaint.setColor(Color.argb(140, 0, 0, 0));
            scaler = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
                float lastX,lastY;
                @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                    lastX=d.getFocusX();lastY=d.getFocusY();return true;
                }
                @Override public boolean onScale(ScaleGestureDetector detector) {
                    transformed=true;
                    float x=detector.getFocusX(),y=detector.getFocusY();
                    transform(zoom*detector.getScaleFactor(),lastX,lastY,x,y);
                    lastX=x;lastY=y;return true;
                }
            });
            scaler.setQuickScaleEnabled(false);
            gestures = new GestureDetector(context,new GestureDetector.SimpleOnGestureListener(){
                @Override public boolean onDown(MotionEvent event){return true;}
                @Override public boolean onDoubleTap(MotionEvent event){transformed=true;zoomTo(zoom>1.1f?1f:2f,event.getX(),event.getY());return true;}
            });
        }

        private float scale() {
            return zoom * Math.min(Math.max(1f,getWidth()-dp(28)) / work.getWidth(), Math.max(1f,getHeight()-dp(28)) / work.getHeight());
        }

        private float offsetX() {
            return (getWidth() - work.getWidth() * scale()) / 2 + panX;
        }

        private float offsetY() {
            return (getHeight() - work.getHeight() * scale()) / 2 + panY;
        }

        void updateZoomLabel() {
            if(zoomBar==null)return;
            zoomBar.setProgress(Math.round((zoom-1)*100));
            String label=I18n.t("Масштаб")+" "+String.format(java.util.Locale.getDefault(),"%.1f×",zoom);
            zoomLabel.setText(label);zoomBar.setContentDescription(label);
        }
        void resetViewport() { zoom=1f;panX=panY=0;updateZoomLabel(); }
        @Override protected void onSizeChanged(int width,int height,int oldWidth,int oldHeight) {
            super.onSizeChanged(width,height,oldWidth,oldHeight);
            if(oldWidth>0 && oldHeight>0) {
                panX=(work.getWidth()/2f-crop.centerX())*scale();
                panY=(work.getHeight()/2f-crop.centerY())*scale();
            }
        }
        void zoomTo(float wanted,float focusX,float focusY) {
            transform(wanted,focusX,focusY,focusX,focusY);
        }
        void transform(float wanted,float focusX,float focusY,float targetX,float targetY) {
            if(getWidth()==0||getHeight()==0)return;
            RectF frame = cropOnScreen();
            float before=scale();
            float anchorX=(focusX-offsetX())/before,anchorY=(focusY-offsetY())/before;
            zoom=Math.max(1f,Math.min(8f,wanted));
            float after=scale();
            panX=targetX-anchorX*after-(getWidth()-work.getWidth()*after)/2;
            panY=targetY-anchorY*after-(getHeight()-work.getHeight()*after)/2;
            fitCropToFrame(frame);
            updateZoomLabel();
            invalidate();removeCallbacks(estimate);postDelayed(estimate,150);
        }

        // Keep the frame still. Invert the viewport transform so export uses
        // exactly the pixels under it, including when a pinch hits an edge.
        private void fitCropToFrame(RectF frame) {
            float s = scale();
            float w = Math.min(work.getWidth(), frame.width() / s);
            float h = Math.min(work.getHeight(), frame.height() / s);
            float left = clamp((frame.left - offsetX()) / s, 0, work.getWidth() - w);
            float top = clamp((frame.top - offsetY()) / s, 0, work.getHeight() - h);
            crop.set(left, top, left + w, top + h);
            panX = frame.left - left * s - (getWidth() - work.getWidth() * s) / 2;
            panY = frame.top - top * s - (getHeight() - work.getHeight() * s) / 2;
        }

        private Stroke activeStroke;

        @Override protected void onDetachedFromWindow(){removeCallbacks(estimate);removeCallbacks(estimateTask);super.onDetachedFromWindow();}

        private RectF cropOnScreen() {
            float s = scale();
            return new RectF(
                    offsetX() + crop.left * s, offsetY() + crop.top * s,
                    offsetX() + crop.right * s, offsetY() + crop.bottom * s);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (work == null) return;
            float s = scale();
            RectF target = new RectF(offsetX(), offsetY(),
                    offsetX() + work.getWidth() * s, offsetY() + work.getHeight() * s);
            imagePaint.setColorFilter(filter());
            canvas.drawBitmap(work, null, target, imagePaint);
            canvas.save();
            canvas.translate(offsetX(), offsetY()); canvas.scale(s, s);
            canvas.clipRect(0, 0, work.getWidth(), work.getHeight());
            drawStrokes(canvas);
            canvas.restore();

            // Затемнение вне рамки — четырьмя полосами: без него не видно, что
            // именно уйдёт в сообщение.
            RectF box = cropOnScreen();
            canvas.drawRect(target.left, target.top, target.right, box.top, shadePaint);
            canvas.drawRect(target.left, box.bottom, target.right, target.bottom, shadePaint);
            canvas.drawRect(target.left, box.top, box.left, box.bottom, shadePaint);
            canvas.drawRect(box.right, box.top, target.right, box.bottom, shadePaint);
            if (drawing) return;
            canvas.drawRect(box, framePaint);
            framePaint.setStrokeWidth(dp(4));
            framePaint.setStrokeCap(Paint.Cap.ROUND);
            float grip=Math.min(dp(17),Math.min(box.width(),box.height())*.26f);
            for (int i=0;i<4;i++) {
                float x=(i&1)==0?box.left:box.right,y=i<2?box.top:box.bottom;
                canvas.drawLine(x,y,x+((i&1)==0?grip:-grip),y,framePaint);
                canvas.drawLine(x,y,x,y+(i<2?grip:-grip),framePaint);
            }
            framePaint.setStrokeWidth(dp(1));framePaint.setAlpha(100);
            for(int i=1;i<3;i++){float x=box.left+box.width()*i/3,y=box.top+box.height()*i/3;canvas.drawLine(x,box.top,x,box.bottom,framePaint);canvas.drawLine(box.left,y,box.right,y,framePaint);}
            framePaint.setStrokeWidth(dp(2));framePaint.setAlpha(255);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            if(event.getActionMasked()==MotionEvent.ACTION_DOWN)transformed=false;
            scaler.onTouchEvent(event); gestures.onTouchEvent(event);
            if(scaler.isInProgress()||event.getPointerCount()>1||transformed){
                if(activeStroke!=null) strokes.remove(activeStroke);
                activeStroke = null;
                getParent().requestDisallowInterceptTouchEvent(true);
                if(event.getActionMasked()==MotionEvent.ACTION_UP)updateEstimate();
                return true;
            }
            float s = scale();
            if (drawing) {
                getParent().requestDisallowInterceptTouchEvent(true);
                float x = clamp((event.getX()-offsetX())/s, 0, work.getWidth());
                float y = clamp((event.getY()-offsetY())/s, 0, work.getHeight());
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    activeStroke = new Stroke(ink, brushWidth);
                    activeStroke.path.moveTo(x, y); activeStroke.path.lineTo(x + .01f, y);
                    strokes.add(activeStroke);
                } else if (event.getActionMasked() == MotionEvent.ACTION_MOVE && activeStroke != null) {
                    activeStroke.path.lineTo(x, y);
                } else if (event.getActionMasked() == MotionEvent.ACTION_UP || event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                    activeStroke = null; updateEstimate();
                }
                invalidate(); return true;
            }
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    RectF box = cropOnScreen();
                    float grab = dp(28);
                    handle = null;
                    if (near(event, box.left, box.top, grab)) handle = "nw";
                    else if (near(event, box.right, box.top, grab)) handle = "ne";
                    else if (near(event, box.left, box.bottom, grab)) handle = "sw";
                    else if (near(event, box.right, box.bottom, grab)) handle = "se";
                    startX = event.getX();
                    startY = event.getY();
                    startCrop = new RectF(crop);
                    startFrame = box;
                    startPanX=panX;startPanY=panY;
                    getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    float dx = (event.getX() - startX) / s;
                    float dy = (event.getY() - startY) / s;
                    if (handle == null && zoom > 1f) {
                        panX = startPanX + dx * s;
                        panY = startPanY + dy * s;
                        fitCropToFrame(startFrame);
                    } else {
                        crop = handle == null ? moved(dx, dy) : resized(dx, dy);
                    }
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    updateEstimate();
                    return true;
                default:
                    return super.onTouchEvent(event);
            }
        }

        private boolean near(MotionEvent event, float x, float y, float grab) {
            return Math.abs(event.getX() - x) < grab && Math.abs(event.getY() - y) < grab;
        }

        private RectF moved(float dx, float dy) {
            float width = startCrop.width();
            float height = startCrop.height();
            float left = clamp(startCrop.left + dx, 0, work.getWidth() - width);
            float top = clamp(startCrop.top + dy, 0, work.getHeight() - height);
            return new RectF(left, top, left + width, top + height);
        }

        private RectF resized(float dx, float dy) {
            boolean west=handle.contains("w"),north=handle.contains("n");
            float anchorX=west?startCrop.right:startCrop.left,anchorY=north?startCrop.bottom:startCrop.top;
            float maxWidth=west?anchorX:work.getWidth()-anchorX,maxHeight=north?anchorY:work.getHeight()-anchorY;
            // Even at maximum zoom the handles must remain reachable, and
            // zooming back to 1x must leave enough pixels to fill the frame.
            float s = scale();
            maxWidth = Math.min(maxWidth, Math.min(work.getWidth() / zoom,
                    west ? anchorX + offsetX() / s : (getWidth() - offsetX()) / s - anchorX));
            maxHeight = Math.min(maxHeight, Math.min(work.getHeight() / zoom,
                    north ? anchorY + offsetY() / s : (getHeight() - offsetY()) / s - anchorY));
            float minimum=Math.min(MIN_CROP,Math.min(work.getWidth(),work.getHeight()));
            float width=clamp(startCrop.width()+(west?-dx:dx),Math.min(minimum,maxWidth),maxWidth);
            float height=clamp(startCrop.height()+(north?-dy:dy),Math.min(minimum,maxHeight),maxHeight);
            if(ratio!=0){
                float extent=Math.abs(dx)>=Math.abs(dy)*ratio ? width : height*ratio;
                width=Math.min(extent,Math.min(maxWidth,maxHeight*ratio));height=width/ratio;
            }
            float left=west?anchorX-width:anchorX,top=north?anchorY-height:anchorY;
            return new RectF(left,top,left+width,top+height);
        }

        private float clamp(float value, float min, float max) {
            return Math.min(Math.max(value, min), Math.max(min, max));
        }
    }
}
