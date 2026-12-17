package app.valanium;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.test.InstrumentationTestCase;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/** Runs only under the isolated QA application id, without opening a real account. */
public final class MessageInteractionDeviceTest extends InstrumentationTestCase {
    public void testTabletEntryResourcesAndSeedOnlyForm() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        assertEquals("app.valanium.qa", context.getPackageName());
        getInstrumentation().runOnMainSync(() -> {
            for (int width : new int[]{400, 600, 1000}) {
                Configuration config = new Configuration(context.getResources().getConfiguration());
                config.screenWidthDp = width;
                Context sized = context.createConfigurationContext(config);
                View entry = LayoutInflater.from(sized).inflate(R.layout.entry_screen, null);
                assertNotNull(entry.findViewById(R.id.entry_submit));
                assertNotNull(entry.findViewById(R.id.open_recover));
                assertNotNull(entry.findViewById(R.id.entry_tor_only));
                assertEquals(width >= 840, entry instanceof LinearLayout);
                assertEquals("No personal credential inputs", 1, countInputs(entry));
            }
        });
    }

    private int countInputs(View view) {
        int count = view instanceof EditText ? 1 : 0;
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) count += countInputs(group.getChildAt(i));
        }
        return count;
    }

    public void testNativeCallHistoryIsLocalAndSeparateFromMessages() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        assertEquals("app.valanium.qa", context.getPackageName());
        java.io.File file = new java.io.File(context.getCacheDir(), "call-log-" + System.nanoTime() + ".db");
        app.valanium.core.Core core = new app.valanium.core.Core();
        try {
            assertTrue(core.open(file.getAbsolutePath(), "fixture-only"));
            assertTrue(core.submit(app.valanium.core.Commands.callHistory("abcd")));
            long deadline = android.os.SystemClock.elapsedRealtime() + 5000;
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                String raw = core.poll(200);
                if (raw == null) continue;
                org.json.JSONObject event = new org.json.JSONObject(raw);
                if (!"call_history".equals(event.optString("type"))) continue;
                assertEquals("abcd", event.getString("conversation"));
                assertEquals(0, event.getJSONArray("calls").length());
                return;
            }
            fail("Missing local call history response");
        } finally {
            core.close();
            android.database.sqlite.SQLiteDatabase.deleteDatabase(file);
        }
    }

    public void testMetadataWrapsWithoutCoveringMessage() {
        Context context = getInstrumentation().getTargetContext();
        getInstrumentation().runOnMainSync(() -> {
            float density = context.getResources().getDisplayMetrics().density;
            TextView body = new TextView(context);
            TextView status = new TextView(context);
            body.setTextSize(14);
            status.setTextSize(10);
            status.setText("19:20");
            MessageLine line = new MessageLine(context, body, status, (int) (320 * density), (int) (7 * density));
            int width = View.MeasureSpec.makeMeasureSpec((int) (270 * density), View.MeasureSpec.AT_MOST);
            for (int direction : new int[]{View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL}) {
                line.setLayoutDirection(direction);
                for (String message : new String[]{"OK", "One line\nAnother", "Long text ".repeat(20)}) {
                    body.setText(message);
                    line.measure(width, 0);
                    line.layout(0, 0, line.getMeasuredWidth(), line.getMeasuredHeight());
                    if (message.equals("OK")) {
                        assertTrue(status.getTop() < body.getBottom());
                        assertTrue(status.getLeft() >= body.getRight() || status.getRight() <= body.getLeft());
                    } else {
                        assertTrue(status.getTop() >= body.getBottom());
                    }
                    assertTrue(status.getRight() <= line.getWidth());
                    assertTrue(line.getWidth() <= View.MeasureSpec.getSize(width));
                }
            }
        });
    }

    public void testNativeSwipeExecutesOnlyOnReleaseAndCancelDoesNothing() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        assertEquals("app.valanium.qa", context.getPackageName());
        getInstrumentation().runOnMainSync(() -> {
            AtomicInteger calls = new AtomicInteger();
            TextView bubble = new TextView(context); bubble.setText("Test message");
            SwipeMessageLayout layout = new SwipeMessageLayout(context, bubble,
                    Arrays.asList(new SwipeMessageLayout.Action("Reply", R.drawable.ic_reply, calls::incrementAndGet)), 0xff8251dd, true);
            android.widget.FrameLayout parent = new android.widget.FrameLayout(context);
            parent.addView(layout);
            assertEquals(0f, layout.getChildAt(0).getAlpha(), 0f);
            assertEquals(0f, layout.getChildAt(1).getAlpha(), 0f);
            float d = context.getResources().getDisplayMetrics().density;
            touch(layout, true, MotionEvent.ACTION_DOWN, 220 * d, 40 * d);
            assertTrue(touch(layout, true, MotionEvent.ACTION_MOVE, 150 * d, 41 * d));
            assertEquals(0, calls.get());
            touch(layout, false, MotionEvent.ACTION_UP, 150 * d, 41 * d);
            assertEquals(1, calls.get());
            touch(layout, true, MotionEvent.ACTION_DOWN, 220 * d, 40 * d);
            touch(layout, true, MotionEvent.ACTION_MOVE, 150 * d, 41 * d);
            touch(layout, false, MotionEvent.ACTION_CANCEL, 150 * d, 41 * d);
            assertEquals(1, calls.get());
        });
    }

    public void testShortIncomingAndLongOutgoingStayInsideFullRow() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        assertEquals("app.valanium.qa", context.getPackageName());
        getInstrumentation().runOnMainSync(() -> {
            float d = context.getResources().getDisplayMetrics().density;
            for (boolean outgoing : new boolean[]{false, true}) {
                for (int bubbleWidth : new int[]{48, 300}) {
                    AtomicInteger calls = new AtomicInteger();
                    TextView bubble = new TextView(context);
                    bubble.setText("АГА"); bubble.setWidth(Math.round(bubbleWidth * d));
                    SwipeMessageLayout layout = new SwipeMessageLayout(context, bubble,
                            Arrays.asList(new SwipeMessageLayout.Action("Reply", R.drawable.ic_reply, calls::incrementAndGet)),
                            0xff8251dd, outgoing);
                    android.widget.FrameLayout parent = new android.widget.FrameLayout(context);
                    parent.addView(layout, new android.widget.FrameLayout.LayoutParams(-1, -2));
                    parent.measure(View.MeasureSpec.makeMeasureSpec(Math.round(360 * d), View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                    parent.layout(0, 0, parent.getMeasuredWidth(), parent.getMeasuredHeight());
                    float x = (bubble.getLeft() + bubble.getRight()) / 2f;
                    float y = (bubble.getTop() + bubble.getBottom()) / 2f;
                    float end = x + (outgoing ? -90 : 90) * d;
                    touch(layout, true, MotionEvent.ACTION_DOWN, x, y);
                    assertTrue(touch(layout, true, MotionEvent.ACTION_MOVE, end, y));
                    assertTrue(bubble.getLeft() + bubble.getTranslationX() >= 0);
                    assertTrue(bubble.getRight() + bubble.getTranslationX() <= layout.getWidth());
                    assertEquals(0, calls.get());
                    touch(layout, false, MotionEvent.ACTION_UP, end, y);
                    assertEquals(1, calls.get());
                }
            }
        });
    }

    private boolean touch(SwipeMessageLayout layout, boolean intercept, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(1, 2, action, x, y, 0);
        try { return intercept ? layout.onInterceptTouchEvent(event) : layout.onTouchEvent(event); }
        finally { event.recycle(); }
    }

    public void testEmptySendKeepsComposerFocused() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        assertEquals("app.valanium.qa", context.getPackageName());
        Activity activity = getInstrumentation().startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        getInstrumentation().runOnMainSync(() -> {
            try {
                Method show = MainActivity.class.getDeclaredMethod("show", View.class); show.setAccessible(true);
                show.invoke(activity, activity.findViewById(R.id.screen_conversation));
                EditText composer = activity.findViewById(R.id.composer);
                composer.setText("");
                activity.findViewById(R.id.send).performClick();
                assertTrue(composer.hasFocus());
            } catch (Exception error) { throw new AssertionError(error); }
            activity.finish();
        });
    }
}
