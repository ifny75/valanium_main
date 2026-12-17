package app.valanium;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.test.InstrumentationTestCase;
import android.util.Base64;
import android.view.View;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

/** Exercise the real adapters with in-memory contacts. No account or network is required. */
@SuppressWarnings("unchecked")
public final class MessengerDeviceTest extends InstrumentationTestCase {
    private MainActivity activity;
    private static final String PEER = "1".repeat(64);

    private Object field(Object host, String name) throws Exception {
        Field field = host.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(host);
    }

    private Object call(String name, Class<?>[] types, Object... args) throws Exception {
        Method method = MainActivity.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(activity, args);
    }

    private interface Step { void run() throws Exception; }
    private void step(Step step) {
        getInstrumentation().runOnMainSync(() -> {
            try { step.run(); } catch (Exception error) { throw new AssertionError(error); }
        });
        getInstrumentation().waitForIdleSync();
    }

    private void verifyTabAnimation(int icon) throws Exception {
        android.animation.ValueAnimator pulse = (android.animation.ValueAnimator)
                field(activity.findViewById(icon), "pulse");
        assertEquals(android.animation.ValueAnimator.areAnimatorsEnabled(), pulse.isStarted());
    }

    private void previewCall() throws Exception {
        CallUi preview = new CallUi(activity, new CallUi.Host() {
            @Override public void send(JSONObject command) { fail("Unexpected signaling"); }
            @Override public void begin(String id, boolean audio) { fail("Unexpected audio"); }
            @Override public String name(String peer) { return "Алексей Морозов"; }
            @Override public void avatar(TextView view, String peer) {
                ListView list = activity.findViewById(R.id.call_list);
                try {
                    view.setBackground(((TextView) field(list.getChildAt(0).getTag(), "avatar")).getBackground());
                } catch (Exception e) { throw new AssertionError(e); }
            }
            @Override public void banner(View view) {}
        });
        step(() -> {
            Field state = CallUi.class.getDeclaredField("state");
            state.setAccessible(true);
            state.set(preview, "connecting");
            Method paint = CallUi.class.getDeclaredMethod("paint");
            paint.setAccessible(true);
            paint.invoke(preview);
        });
        try { capture("dialer-sheet"); }
        finally { step(preview::hide); }
    }

    private void capture(String name) throws Exception {
        Thread.sleep(640);
        if (name.startsWith("actions") || name.endsWith("-sheet")) {
            android.view.accessibility.AccessibilityNodeInfo root = getInstrumentation().getUiAutomation().getRootInActiveWindow();
            assertNotNull(root);
            assertEquals("app.valanium.qa.visual", root.getPackageName().toString());
            if (name.startsWith("actions"))
                assertFalse(root.findAccessibilityNodeInfosByText("Ответить").isEmpty());
        } else {
            assertTrue("An overlay obscures the preview", activity.hasWindowFocus());
        }
        Bitmap bitmap = getInstrumentation().getUiAutomation().takeScreenshot();
        assertNotNull(bitmap);
        try (FileOutputStream stream = new FileOutputStream(
                new File(activity.getExternalFilesDir(null), "remake-" + name + ".png"))) {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream);
        }
        bitmap.recycle();
    }

    private String fixture(String name) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = name.equals("cafe") ? 2 : 12;
        File source = new File(activity.getExternalFilesDir(null), "visual-fixture-" + name);
        Bitmap image = source.isFile() ? BitmapFactory.decodeFile(source.getPath(), options) : null;
        if (image == null && !name.equals("cafe")) return "";
        if (image == null) {
            image = Bitmap.createBitmap(480, 270, Bitmap.Config.ARGB_8888);
            image.eraseColor(0xff84adc3);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        image.compress(Bitmap.CompressFormat.JPEG, 85, out);
        image.recycle();
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    private void populateChats() throws Exception {
        String[] names = {"Алексей Морозов", "Мия", "Саша Смирнова", "Николай Волков", "София",
                "Егор", "max.way", "Даниил", "Кристина", "Леонид Александрович Петровский", "Кира"};
        String[] previews = {"Отлично, до встречи 🙌", activity.getString(R.string.preview_image),
                "Кто сегодня идёт?", "Сейчас скину ссылку", "Обновила макеты",
                activity.getString(R.string.preview_voice), "Этот плейлист 🔥", "Давай!", "Уже в пути",
                "Очень длинное сообщение, которое не должно закрыть время или счётчик", "Привет"};
        int[] files = {0, 2, 3, 4, 5, 6, 8, 9};
        Map<String,String> chats = (Map<String,String>) field(activity, "conversations");
        chats.clear();
        Map<String,Object> profiles = (Map<String,Object>) field(activity, "profiles");
        Constructor<?> profile = Class.forName("app.valanium.MainActivity$Profile")
                .getDeclaredConstructor(String.class, String.class, String.class, String.class);
        profile.setAccessible(true);
        String ownDevice = (String) field(activity, "myDeviceHex");
        Object own = profile.newInstance(ownDevice, "OBS-DEMO-2026", "image/jpeg", fixture("5"));
        Field name = own.getClass().getDeclaredField("displayName");
        name.setAccessible(true);
        name.set(own, "Анна Волкова");
        profiles.put(ownDevice, own);
        Field code = MainActivity.class.getDeclaredField("ownChatCode");
        code.setAccessible(true);
        code.set(activity, "OBS-DEMO-2026");
        long now = System.currentTimeMillis();
        for (int i = 0; i < names.length; i++) {
            String peer = i == 0 ? PEER : String.format("%064x", i + 2);
            chats.put(peer, "sample-" + i);
            Object value = profile.newInstance(peer, "", "image/jpeg",
                    i < files.length ? fixture(Integer.toString(files[i])) : "");
            Field display = value.getClass().getDeclaredField("displayName");
            display.setAccessible(true);
            display.set(value, names[i]);
            profiles.put(peer, value);
            for (int k = 0; k < (i == 0 ? 3 : i == 1 ? 2 : 1); k++) {
                call("updatePreview", new Class<?>[]{String.class, String.class, boolean.class,
                        long.class, boolean.class}, peer, previews[i], i == 7, now - (i * 13 + 2) * 60000L, i < 2);
            }
        }
        call("renderPeers", new Class<?>[]{});
        call("show", new Class<?>[]{View.class}, activity.findViewById(R.id.screen_chat));
    }

    private String silentAudio() {
        // Two seconds of zero-valued 16-bit mono PCM. No microphone or peer involved.
        int bytes = 2 * 16000 * 2;
        java.nio.ByteBuffer wav = java.nio.ByteBuffer.allocate(44 + bytes)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN);
        wav.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157).putInt(0x20746d66);
        wav.putInt(16).putShort((short) 1).putShort((short) 1);
        wav.putInt(16000).putInt(32000).putShort((short) 2).putShort((short) 16);
        wav.putInt(0x61746164).putInt(bytes);
        return Base64.encodeToString(wav.array(), Base64.NO_WRAP);
    }

    private final long fixtureTime = afternoon();

    private static long afternoon() {
        java.util.Calendar now = java.util.Calendar.getInstance();
        now.set(java.util.Calendar.HOUR_OF_DAY, 16);
        return now.getTimeInMillis();
    }

    private void populateThread() throws Exception {
        populateThread(false);
    }

    private void populateThread(boolean longText) throws Exception {
        Field peer = MainActivity.class.getDeclaredField("currentPeer");
        peer.setAccessible(true);
        peer.set(activity, PEER);
        call("updateConversationHeader", new Class<?>[]{String.class}, PEER);
        Object page = call("page", new Class<?>[]{String.class}, "sample-0");
        Field more = page.getClass().getDeclaredField("hasMore");
        more.setAccessible(true);
        more.setBoolean(page, false);
        List<Object> timeline = (List<Object>) field(page, "timeline");
        timeline.clear();
        Method message = Class.forName("app.valanium.MainActivity$TimelineItem").getDeclaredMethod(
                "message", String.class, boolean.class, long.class, String.class);
        message.setAccessible(true);
        String[] lines = {"Привет! Мы сегодня в силе? 👀", "Да! Заканчиваю пару дел.",
                "image", "voice", "Всё, я за 😍", "Тогда встречаемся в семь!"};
        if (longText) {
            lines[4] = "Забронировал столик у окна на семь. Если задержишься, напиши мне по дороге.";
            lines[5] = "Отлично, я уже выхожу.\nДо встречи!";
        }
        for (int i = 0; i < lines.length; i++) {
            String id = "qa-" + i;
            JSONObject json = new JSONObject().put("type", "text").put("id", id).put("text", lines[i]);
            if (i == 2) json.put("type", "image").put("data", fixture("cafe"));
            if (i == 3) json.put("type", "voice").put("duration", 2).put("data", silentAudio());
            if (longText && (i == 1 || i == 4)) {
                ((Set<String>) field(activity, "readIds")).remove(id);
                ((Map<String,String>) field(activity, "deliveryStates")).put("sample-0:" + id,
                        i == 1 ? "accepted" : "delivered");
            } else {
                ((Set<String>) field(activity, "readIds")).add(id);
            }
            timeline.add(message.invoke(null, "\u2063OBS1:" + json, i == 1 || i == 4,
                    fixtureTime - (30 - 5 * i) * 60000L, id));
        }
        call("paintConversation", new Class<?>[]{String.class}, "sample-0");
        call("show", new Class<?>[]{View.class}, activity.findViewById(R.id.screen_conversation));
    }

    public void testInboxCallsAndThread() throws Exception {
        Context context = getInstrumentation().getTargetContext();
        assertEquals("app.valanium.qa.visual", context.getPackageName());
        context.getSharedPreferences("appearance", 0).edit().putString("theme","dark").putString("language", "ru")
                .remove("message_text_size").remove("large_text").putBoolean("screen_privacy", false).putString("wallpaper", "none").remove("accent_color").commit();
        getInstrumentation().runOnMainSync(() -> I18n.apply(context));
        activity = (MainActivity) getInstrumentation().startActivitySync(new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        try {
            // Let the first-run notification hint leave the foreground.
            Thread.sleep(4900);
            step(() -> call("show", new Class<?>[]{View.class}, activity.findViewById(R.id.screen_entry)));
            capture("entry");
            step(() -> {
                call("renderPeers", new Class<?>[]{});
                call("show", new Class<?>[]{View.class}, activity.findViewById(R.id.screen_chat));
            });
            capture("empty");
            step(this::populateChats);
            capture("chats");
            step(() -> {
                for (int id : new int[]{R.id.contact_list, R.id.request_list, R.id.call_list, R.id.messages_scroll}) {
                    assertEquals(View.OVER_SCROLL_NEVER, activity.findViewById(id).getOverScrollMode());
                }
                ListView chats = activity.findViewById(R.id.contact_list);
                long start = android.os.SystemClock.uptimeMillis();
                for (int event : new int[]{android.view.MotionEvent.ACTION_DOWN,
                        android.view.MotionEvent.ACTION_MOVE, android.view.MotionEvent.ACTION_CANCEL}) {
                    android.view.MotionEvent motion = android.view.MotionEvent.obtain(start, start + event * 60L,
                            event, chats.getWidth() / 2f, event == 0 ? 50 : 240, 0);
                    chats.dispatchTouchEvent(motion);
                    motion.recycle();
                }
                assertEquals(1f, chats.getScaleX(), 0f);
                assertEquals(0, chats.getScrollY());
            });
            step(() -> {
                activity.findViewById(R.id.tab_requests).performClick();
                assertTrue(activity.findViewById(R.id.request_list).isShown());
                activity.findViewById(R.id.tab_chats).performClick();
            });
            step(() -> {
                ListView chats = activity.findViewById(R.id.contact_list);
                TextView time = (TextView) field(chats.getChildAt(0).getTag(), "time");
                assertTrue("Full timestamp fits", time.getWidth() >= time.getPaint().measureText(time.getText().toString()) - 1);
            });
            step(() -> {
                ListView chats = activity.findViewById(R.id.contact_list);
                assertEquals(11, chats.getCount());
                assertEquals("5", ((TextView) activity.findViewById(R.id.nav_unread)).getText().toString());
                EditText search = activity.findViewById(R.id.new_peer);
                search.setText("Мия");
                assertEquals(1, chats.getCount());
                activity.findViewById(R.id.nav_calls).performClick();
                verifyTabAnimation(R.id.nav_calls_icon);
                assertEquals(11, ((ListView) activity.findViewById(R.id.call_list)).getCount());
            });
            capture("calls");
            step(() -> {
                ListView list = activity.findViewById(R.id.call_list);
                assertTrue(list.getChildAt(0).performClick());
            });
            capture("call-sheet");
            step(() -> ((ActionSheet) field(activity, "sheet")).dismiss());
            step(() -> {
                assertTrue(activity.findViewById(R.id.nav_calls).isSelected());
                assertTrue(activity.findViewById(R.id.call_list).isShown());
                ListView list = activity.findViewById(R.id.call_list);
                assertTrue(list.getPaddingBottom() > activity.findViewById(R.id.tab_bar).getHeight());
            });
            previewCall();
            step(() -> {
                activity.findViewById(R.id.nav_profile).performClick();
                verifyTabAnimation(R.id.nav_profile_icon);
            });
            capture("profile");
            step(() -> {
                assertEquals("Анна Волкова", ((TextView) activity.findViewById(R.id.profile_name)).getText().toString());
                assertTrue(activity.findViewById(R.id.profile_chat_code).isShown());
                assertFalse(activity.findViewById(R.id.open_admin).isShown());
            });
            step(() -> activity.findViewById(R.id.profile_edit).performClick());
            capture("edit-sheet");
            step(() -> ((ActionSheet) field(activity, "sheet")).dismiss());
            step(() -> {
                activity.findViewById(R.id.nav_chats).performClick();
                verifyTabAnimation(R.id.nav_chats_icon);
                activity.findViewById(R.id.open_settings).performClick();
            });
            capture("settings");
            step(() -> activity.findViewById(R.id.language_settings).performClick());
            capture("language-sheet");
            step(() -> ((ActionSheet) field(activity, "sheet")).dismiss());
            step(() -> {
                assertTrue(activity.findViewById(R.id.settings_avatar).isShown());
                assertEquals(14, call("messageTextSp", new Class<?>[0]));
                activity.findViewById(R.id.open_privacy).performClick();
            });
            capture("privacy");
            step(() -> activity.findViewById(R.id.privacy_maximize).performClick());
            capture("maximum-sheet");
            step(() -> ((ActionSheet) field(activity, "sheet")).dismiss());
            step(() -> {
                Field rules = MainActivity.class.getDeclaredField("privacy");
                rules.setAccessible(true);
                JSONObject model = new JSONObject();
                for (String id : new String[]{"media", "voice", "files", "calls", "link_previews"})
                    model.put(id, new JSONObject().put("scope", "contacts"));
                rules.set(activity, model);
                ((android.view.ViewGroup) activity.findViewById(R.id.privacy_sections)).getChildAt(2).performClick();
            });
            capture("rules");
            step(() -> {
                View title = activity.findViewById(R.id.rule_title);
                assertTrue(((View) title.getParent().getParent()).performClick());
            });
            capture("privacy-sheet");
            step(() -> {
                ActionSheet sheet = (ActionSheet) field(activity, "sheet");
                java.util.ArrayList<View> matches = new java.util.ArrayList<>();
                sheet.getWindow().getDecorView().findViewsWithText(matches, "Никто", View.FIND_VIEWS_WITH_TEXT);
                assertFalse(matches.isEmpty());
                assertTrue(((View) matches.get(0).getParent()).performClick());
                JSONObject model = (JSONObject) field(activity, "privacy");
                assertEquals("nobody", model.getJSONObject("media").getString("scope"));
                assertEquals("contacts", model.getJSONObject("voice").getString("scope"));
            });
            step(() -> activity.findViewById(R.id.privacy_section_back).performClick());
            step(() -> activity.findViewById(R.id.privacy_back).performClick());
            step(() -> activity.findViewById(R.id.open_appearance).performClick());
            capture("appearance");
            step(() -> activity.findViewById(R.id.appearance_back).performClick());
            step(() -> activity.findViewById(R.id.open_connection).performClick());
            capture("connection");
            step(() -> {
                RoutingView routes = activity.findViewById(R.id.transport_mode);
                assertEquals(3, routes.getChildCount());
                assertTrue(routes.getChildAt(2).isSelected());
                assertEquals(7, ((android.view.ViewGroup) activity.findViewById(R.id.route_path)).getChildCount());
                routes.setMode("basic");
                assertTrue(routes.getChildAt(1).isSelected());
                assertEquals(5, ((android.view.ViewGroup) activity.findViewById(R.id.route_path)).getChildCount());
                routes.setMode("auto");
                assertTrue(routes.getChildAt(0).isSelected());
                routes.setMode("onion");
            });
            step(() -> {
                View details = activity.findViewById(R.id.network_details);
                details.performClick();
                assertTrue(activity.findViewById(R.id.network_info).isShown());
                details.performClick();
                assertFalse(activity.findViewById(R.id.network_info).isShown());
                activity.findViewById(R.id.connection_back).performClick();
            });
            step(() -> activity.findViewById(R.id.open_protection).performClick());
            capture("protection");
            step(() -> activity.findViewById(R.id.protection_back).performClick());
            step(() -> activity.findViewById(R.id.open_chat_settings).performClick());
            capture("messages");
            step(() -> activity.findViewById(R.id.chat_settings_back).performClick());
            step(() -> ((android.widget.ScrollView) activity.findViewById(R.id.settings_scroll)).fullScroll(View.FOCUS_DOWN));
            capture("settings-bottom");
            step(() -> activity.findViewById(R.id.settings_back).performClick());
            step(() -> {
                activity.findViewById(R.id.nav_chats).performClick();
                ((EditText) activity.findViewById(R.id.new_peer)).setText("");
                call("setTheme", new Class<?>[]{String.class}, "light");
            });
            capture("light");
            step(() -> activity.findViewById(R.id.nav_profile).performClick());
            capture("profile-day");
            step(() -> activity.findViewById(R.id.nav_chats).performClick());
            step(() -> activity.findViewById(R.id.open_settings).performClick());
            step(() -> ((android.widget.ScrollView) activity.findViewById(R.id.settings_scroll)).fullScroll(View.FOCUS_UP));
            capture("settings-day");
            step(() -> activity.findViewById(R.id.open_connection).performClick());
            capture("connection-day");
            step(() -> activity.findViewById(R.id.connection_back).performClick());
            step(() -> activity.findViewById(R.id.open_privacy).performClick());
            capture("privacy-day");
            step(() -> activity.findViewById(R.id.privacy_back).performClick());
            step(() -> activity.findViewById(R.id.settings_back).performClick());
            step(this::populateThread);
            capture("hidden");
            step(() -> call("showPeerCard", new Class<?>[]{String.class}, PEER));
            capture("peer-sheet");
            step(() -> ((ActionSheet) field(activity, "sheet")).dismiss());
            step(() -> {
                View hidden = activity.findViewById(R.id.messages_scroll).findViewWithTag("qa-2");
                assertTrue(hidden.getWidth() > 150 * hidden.getResources().getDisplayMetrics().density);
                android.view.ViewGroup content = (android.view.ViewGroup) ((android.view.ViewGroup) hidden).getChildAt(0);
                content.getChildAt(2).performClick();
                assertNotSame(hidden, activity.findViewById(R.id.messages_scroll).findViewWithTag("qa-2"));
                Field rules = MainActivity.class.getDeclaredField("privacy");
                rules.setAccessible(true);
                rules.set(activity, null);
                populateThread();
            });
            capture("thread");
            step(() -> {
                View message = activity.findViewById(R.id.messages_scroll).findViewWithTag("qa-1");
                assertTrue(message.performLongClick());
            });
            capture("actions-day");
            step(() -> {
                ActionSheet sheet = (ActionSheet) field(activity, "sheet");
                java.util.ArrayList<View> replies = new java.util.ArrayList<>();
                sheet.getWindow().getDecorView().findViewsWithText(replies, "Ответить", View.FIND_VIEWS_WITH_TEXT);
                assertTrue(((View) replies.get(0).getParent()).performClick());
                assertTrue(activity.findViewById(R.id.reply_bar).isShown());
            });
            capture("reply");
            step(() -> {
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    assertTrue("Reply opens keyboard", activity.findViewById(R.id.composer)
                            .getRootWindowInsets().isVisible(android.view.WindowInsets.Type.ime()));
                }
                activity.findViewById(R.id.reply_cancel).performClick();
            });
            step(() -> {
                View track = activity.findViewById(R.id.messages_scroll).findViewWithTag("qa-3");
                assertNotNull(track);
                assertTrue("Voice track fits", track.getWidth() > 150 * track.getResources().getDisplayMetrics().density);
            });
            step(() -> {
                EditText input = activity.findViewById(R.id.composer);
                assertTrue(activity.findViewById(R.id.record_voice).isShown());
                input.setText("Хорошо, до встречи!");
                assertTrue(activity.findViewById(R.id.send).isShown());
                assertFalse(activity.findViewById(R.id.record_voice).isShown());
                assertTrue(activity.findViewById(R.id.attach_photo).isShown());
                input.requestFocus();
                ((android.view.inputmethod.InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE))
                        .showSoftInput(input, 0);
            });
            capture("keyboard");
            step(() -> {
                View root = activity.findViewById(R.id.app_root);
                if (android.os.Build.VERSION.SDK_INT >= 30) {
                    int ime = root.getRootWindowInsets().getInsets(android.view.WindowInsets.Type.ime()).bottom;
                    assertTrue("Keyboard is open", ime > 0);
                    View composer = activity.findViewById(R.id.composer_row);
                    int[] xy = new int[2];
                    composer.getLocationInWindow(xy);
                    assertTrue("Composer clears keyboard", xy[1] + composer.getHeight() <= root.getHeight() - ime);
                }
            });
            step(() -> {
                ((EditText) activity.findViewById(R.id.composer)).setText("");
                activity.getSystemService(android.view.inputmethod.InputMethodManager.class)
                        .hideSoftInputFromWindow(activity.findViewById(R.id.composer).getWindowToken(), 0);
            });
            Thread.sleep(400);
            step(() -> {
                Field current = MainActivity.class.getDeclaredField("currentPeer");
                current.setAccessible(true);
                current.set(activity, null);
                call("setTheme", new Class<?>[]{String.class}, "dark");
                populateThread();
            });
            capture("night");
            step(() -> {
                assertEquals(6, ((ListView) activity.findViewById(R.id.messages_scroll)).getCount());
                assertFalse(activity.findViewById(R.id.tab_bar).isShown());
                View voice = activity.findViewById(R.id.messages_scroll).findViewWithTag("qa-3");
                java.util.ArrayList<View> buttons = new java.util.ArrayList<>();
                call("collectVoiceButtons", new Class<?>[]{View.class, List.class}, voice, buttons);
                assertEquals(1, buttons.size());
                View play = buttons.get(0);
                play.performClick();
                assertEquals(activity.getString(R.string.stop_clip), play.getContentDescription());
                assertNotNull(field(activity, "voicePlayer"));
                play.performClick();
                assertEquals(activity.getString(R.string.play_clip), play.getContentDescription());
                assertNull(field(activity, "voicePlayer"));
                populateThread(true);
            });
            capture("multiline");
            step(() -> {
                View message = activity.findViewById(R.id.messages_scroll).findViewWithTag("qa-4");
                assertTrue(message.performClick());
            });
            capture("actions");
            step(() -> {
                ActionSheet sheet = (ActionSheet) field(activity, "sheet");
                java.util.ArrayList<View> matches = new java.util.ArrayList<>();
                sheet.getWindow().getDecorView().findViewsWithText(matches, "Выбрать", View.FIND_VIEWS_WITH_TEXT);
                assertFalse(matches.isEmpty());
                assertTrue(((View) matches.get(0).getParent()).performClick());
            });
            step(() -> {
                assertTrue(activity.findViewById(R.id.pick_bar).isShown());
                assertFalse(activity.findViewById(R.id.composer_row).isShown());
                View message = activity.findViewById(R.id.messages_scroll).findViewWithTag("qa-1");
                android.view.ViewGroup row = (android.view.ViewGroup) message.getParent().getParent();
                assertTrue(row.getChildAt(row.getChildCount() - 1).performClick());
                assertEquals(2, ((Set<?>) field(activity, "selectedItems")).size());
            });
            capture("selection");
            step(() -> activity.findViewById(R.id.pick_delete).performClick());
            capture("deletion-sheet");
            step(() -> {
                ((ActionSheet) field(activity, "sheet")).dismiss();
                activity.findViewById(R.id.pick_cancel).performClick();
                assertTrue(activity.findViewById(R.id.thread_header).isShown());
                assertTrue(activity.findViewById(R.id.composer_row).isShown());
                assertTrue(((Set<?>) field(activity, "selectedItems")).isEmpty());
                long now = fixtureTime;
                org.json.JSONArray calls = new org.json.JSONArray()
                        .put(new JSONObject().put("kind", "missed").put("at", now - 27 * 60000))
                        .put(new JSONObject().put("kind", "outgoing").put("seconds", 74).put("at", now - 12 * 60000));
                JSONObject log = new JSONObject().put("conversation", "sample-0").put("calls", calls);
                call("onCallHistory", new Class<?>[]{JSONObject.class}, log);
                call("onCallHistory", new Class<?>[]{JSONObject.class}, log);
                assertEquals(9, ((ListView) activity.findViewById(R.id.messages_scroll)).getCount());
            });
            capture("call-log");
            step(() -> {
                ListView thread = activity.findViewById(R.id.messages_scroll);
                assertEquals("missed", field(thread.getItemAtPosition(2), "callKind"));
                assertEquals("outgoing", field(thread.getItemAtPosition(6), "callKind"));
                assertEquals(74L, field(thread.getItemAtPosition(6), "callSeconds"));
                long yesterday = fixtureTime - 86400000L;
                org.json.JSONArray calls = new org.json.JSONArray()
                        .put(new JSONObject().put("kind", "incoming").put("at", yesterday));
                JSONObject log = new JSONObject().put("conversation", "sample-0").put("calls", calls);
                call("onCallHistory", new Class<?>[]{JSONObject.class}, log);
                assertTrue((boolean) field(thread.getItemAtPosition(0), "separator"));
                assertEquals("incoming", field(thread.getItemAtPosition(1), "callKind"));
                assertTrue((boolean) field(thread.getItemAtPosition(2), "separator"));
                log.put("calls", new org.json.JSONArray());
                call("onCallHistory", new Class<?>[]{JSONObject.class}, log);
                assertEquals(6, thread.getCount());
            });
            android.app.Instrumentation.ActivityMonitor monitor = getInstrumentation().addMonitor(
                    MainActivity.class.getName(), null, false);
            try {
                step(() -> {
                    call("chooseLanguage", new Class<?>[0]);
                    ActionSheet panel = (ActionSheet) field(activity, "sheet");
                    java.util.ArrayList<View> choices = new java.util.ArrayList<>();
                    panel.getWindow().getDecorView().findViewsWithText(choices, "English", View.FIND_VIEWS_WITH_TEXT);
                    assertEquals(1, choices.size());
                    assertTrue(((View) choices.get(0).getParent()).performClick());
                });
                MainActivity updated = (MainActivity) monitor.waitForActivityWithTimeout(5000);
                assertNotNull("Language change recreates the screen", updated);
                activity = updated;
                assertEquals("Settings", activity.getString(R.string.settings));
                step(() -> call("chooseLanguage", new Class<?>[0]));
                capture("english-sheet");
                step(() -> ((ActionSheet) field(activity, "sheet")).dismiss());
            } finally {
                getInstrumentation().removeMonitor(monitor);
            }
        } finally {
            getInstrumentation().runOnMainSync(activity::finish);
        }
    }
}
