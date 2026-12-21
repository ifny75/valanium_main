package app.valanium;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import org.json.JSONObject;

/** Foreground-only linking UI. Account secrets never appear in a QR or a label. */
final class PairingUi {
    static final int SCAN = 4783;
    interface Host { void send(String command); boolean ready(); }
    private final Activity activity;
    private final Host host;
    private final android.content.SharedPreferences prefs;
    private boolean identity, running, offered;
    private TextView syncState;
    private String lastState = "unlinked";
    private android.net.wifi.WifiManager.MulticastLock discoveryLock;

    private boolean syncEnabled() { return prefs.getBoolean("lan_sync", true); }
    private void updateSync() {
        command("lan_sync", "enabled", identity && syncEnabled());
        lanState(lastState);
    }
    void lanState(String state) {
        lastState = state;
        boolean active = identity && syncEnabled();
        boolean searching = active && "searching".equals(state);
        if (syncState != null) syncState.setText(I18n.t(!active ? "Синхронизация выключена"
                : "connected".equals(state) ? "Подключено · чаты синхронизируются"
                : searching ? "Поиск связанного устройства в локальной сети…"
                : "Подключите устройство по QR для синхронизации"));
        try {
            if (searching && host.ready() && discoveryLock == null) {
                android.net.wifi.WifiManager wifi = activity.getApplicationContext().getSystemService(android.net.wifi.WifiManager.class);
                if (wifi != null) {
                    discoveryLock = wifi.createMulticastLock("valanium:linked");
                    discoveryLock.setReferenceCounted(false);
                    discoveryLock.acquire();
                }
            } else if (!searching) releaseDiscovery();
        } catch (RuntimeException unavailable) { releaseDiscovery(); }
    }
    void releaseDiscovery() {
        try { if (discoveryLock != null && discoveryLock.isHeld()) discoveryLock.release(); }
        catch (RuntimeException ignored) {}
        discoveryLock = null;
    }
    private String session = "", qr = "", pendingQr = "";
    private AlertDialog dialog, proposal;
    private TextView status, codeLabel;
    private LinearLayout options;
    private Button retry;
    private ImageView image;
    private Button confirm;
    private EditText password;
    private boolean waitingForQr, internet;
    private String selected = "";

    PairingUi(Activity activity, Host host) {
        this.activity = activity; this.host = host;
        prefs = activity.getSharedPreferences("appearance", 0);
    }
    private void send(String type) { command(type, null, null); }
    private void command(String type, String key, Object value) {
        try { JSONObject command = new JSONObject().put("type", type);
            if (key != null) command.put(key, value);
            host.send(command.toString());
        } catch (Exception ignored) { fail(); }
    }
    void status(boolean hasIdentity) {
        identity = hasIdentity;
        updateSync();
        if (!pendingQr.isEmpty() && host.ready()) {
            String value = pendingQr;
            pendingQr = "";
            showDialog();
            chooseDirection(value);
        } else if (identity && !running && prefs.getBoolean("pairing_discovery", true)) {
            running = true;
            command("pairing_discover", "enabled", true);
        }
    }
    void stop() {
        command("pairing_discover", "enabled", false);
        send("pairing_cancel");
        running = false; offered = false; qr = ""; session = ""; pendingQr = "";
        clearInvitation();
        if (proposal != null) { proposal.dismiss(); proposal = null; }
        if (dialog != null) { dialog.setOnDismissListener(null); dialog.dismiss(); dialog = null; }
    }
    ViewGroup controls() {
        float d = activity.getResources().getDisplayMetrics().density;
        LinearLayout controls = new LinearLayout(activity, null, 0, R.style.Valanium_Card); controls.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams card = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        card.topMargin = (int) (12 * d); controls.setLayoutParams(card);
        TextView title = new TextView(activity, null, 0, R.style.Valanium_SettingTitle); title.setText(I18n.t("Другие устройства")); controls.addView(title);
        TextView hint = new TextView(activity, null, 0, R.style.Valanium_Micro);
        hint.setText(I18n.t("Перенесите аккаунт и чаты по локальной сети. Для переноса через интернет отсканируйте QR с компьютера."));
        hint.setPadding(0, (int) (4 * d), 0, 0); controls.addView(hint);
        Button open = new Button(activity, null, 0, R.style.Valanium_Button_Dark); open.setAllCaps(false); open.setText(I18n.t("Подключить устройство"));
        LinearLayout.LayoutParams openParams = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (int) (52 * d));
        openParams.topMargin = (int) (12 * d);
        open.setOnClickListener(v -> open()); controls.addView(open, openParams);
        Switch automatic = new Switch(activity); automatic.setText(I18n.t("Находить устройства в локальной сети"));
        automatic.setTextSize(14); automatic.setPadding(0, (int) (12 * d), 0, 0);
        automatic.setChecked(prefs.getBoolean("pairing_discovery", true));
        automatic.setOnCheckedChangeListener((b, enabled) -> {
            prefs.edit().putBoolean("pairing_discovery", enabled).apply();
            if (!enabled) stop(); else status(identity);
        }); controls.addView(automatic);
        Switch sync = new Switch(activity);
        sync.setText(I18n.t("Синхронизировать чаты в локальной сети"));
        sync.setTextSize(14); sync.setPadding(0,(int)(12*d),0,0);
        sync.setChecked(syncEnabled());
        sync.setOnCheckedChangeListener((button, checked) -> {
            prefs.edit().putBoolean("lan_sync",checked).apply();
            updateSync();
        });
        controls.addView(sync);
        syncState = new TextView(activity, null, 0, R.style.Valanium_Micro);
        syncState.setPadding(0,(int)(6*d),0,0);
        controls.addView(syncState);
        return controls;
    }
    void open() { showDialog(); }

    private Button action(String title) {
        Button button = new Button(activity, null, 0, R.style.Valanium_Button_Dark);
        button.setAllCaps(false);
        button.setText(I18n.t(title));
        float density = activity.getResources().getDisplayMetrics().density;
        button.setMinimumHeight((int)(48 * density));
        button.setPadding((int)(14 * density), (int)(10 * density), (int)(14 * density), (int)(10 * density));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = (int)(8 * activity.getResources().getDisplayMetrics().density);
        button.setLayoutParams(lp);
        return button;
    }

    private void chooseDirection(String value) {
        clearInvitation();
        options.removeAllViews();
        options.setVisibility(android.view.View.VISIBLE);
        image.setVisibility(android.view.View.GONE);
        codeLabel.setVisibility(android.view.View.GONE);
        PairingDirection direction = PairingDirection.resolve(identity, value);
        if (direction == null) {
            fail();
            status.setText(I18n.t(identity
                    ? "На ПК выберите «Телефон → Компьютер» и отсканируйте новый QR. Текущий профиль ПК сохранится."
                    : "Сначала войдите на одном из устройств. Сейчас оба ждут аккаунт."));
            return;
        }
        selected = value;
        internet = PairingDirection.online(value);
        status.setText(I18n.t(internet
                ? "Перенос через интернет. Valanium передаст зашифрованные данные. На исходном устройстве всё останется."
                : "Куда перенести аккаунт и чаты? На исходном устройстве всё останется."));
        for (PairingDirection choice : PairingDirection.values()) {
            Button button = action(choice == PairingDirection.FROM_PC ? "С компьютера на телефон" : "С телефона на компьютер");
            boolean allowed = choice == direction;
            button.setEnabled(allowed);
            button.setAlpha(allowed ? 1f : .45f);
            button.setOnClickListener(v -> {
                if (selected.isEmpty() || choice != PairingDirection.resolve(identity, selected)) return;
                String invitation = selected;
                selected = "";
                options.removeAllViews();
                options.setVisibility(android.view.View.GONE);
                if (internet) {
                    connectOnline(invitation);
                    return;
                }
                status.setText(I18n.t("Ищем устройство в этой сети…"));
                if (choice == PairingDirection.TO_PC && PairingDirection.shortCode(invitation)) {
                    command("pairing_send_by_code", "code", invitation);
                } else command("pairing_connect", "qr", invitation);
            });
            options.addView(button);
        }
        TextView hint = new TextView(activity);
        hint.setPadding(0, 24, 0, 0);
        hint.setText(I18n.t(identity ? "Аккаунт открыт на телефоне. Компьютер готов к входу."
                : "Аккаунт открыт на компьютере. Телефон готов к входу."));
        options.addView(hint);
        ThemeSurfaces.apply(options, prefs.getInt("accent_color",0xff9770ff), "light".equals(prefs.getString("theme","dark")));
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            options.setAlpha(0f);
            options.animate().alpha(1f).setDuration(180).start();
        }
    }

    private void connectOnline(String invitation) {
        AlertDialog owner = dialog;
        boolean onion = !"auto".equals(prefs.getString("transport", "onion"));
        status.setText(I18n.t(onion ? "Подключаем Tor…" : "Соединяем устройства через интернет…"));
        new Thread(() -> {
            boolean ready = !onion;
            if (onion) {
                try {
                    String address = app.valanium.core.Core.startTor(new java.io.File(activity.getFilesDir(),"tor").getAbsolutePath());
                    ready = address != null && !address.isEmpty();
                } catch (RuntimeException ignored) {}
            }
            boolean connected = ready;
            activity.runOnUiThread(() -> {
                if (owner == null || owner != dialog || !host.ready()) return;
                if (!connected) { fail(); status.setText(I18n.t("Tor недоступен. Проверьте подключение и повторите.")); return; }
                status.setText(I18n.t("Соединяем устройства через интернет…"));
                try {
                    host.send(new JSONObject().put("type","pairing_online").put("sending",identity)
                            .put("onion",onion).put("qr",invitation).toString());
                } catch (Exception error) { fail(); }
            });
        }, "pairing-route").start();
    }

    private void confirmTransfer() {
        String id = session;
        if (id.isEmpty() || !host.ready()) return;
        confirm.setEnabled(false);
        if (!identity) { sendConfirmation(id, null); return; }
        String entered = password.getText().toString();
        password.setText("");
        LocalSecretStore secrets = new LocalSecretStore(activity);
        new Thread(() -> {
            try {
                String secret = secrets.appPassword() ? secrets.loadWithPassword(entered) : secrets.load();
                byte[] bytes = secret.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                StringBuilder hex = new StringBuilder();
                for (byte b : bytes) hex.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
                java.util.Arrays.fill(bytes, (byte)0);
                activity.runOnUiThread(() -> sendConfirmation(id, hex.toString()));
            } catch (Exception error) {
                activity.runOnUiThread(() -> {
                    if (dialog == null || !id.equals(session) || !host.ready()) return;
                    confirm.setEnabled(true);
                    status.setText(I18n.t(error instanceof LocalSecretStore.WrongPassword
                            ? "Неверный пароль" : "Разблокируйте приложение и повторите сопряжение."));
                });
            }
        }, "pairing-unlock").start();
    }

    private void sendConfirmation(String id, String unlock) {
        if (dialog == null || !host.ready() || !id.equals(session)) return;
        try {
            JSONObject request = new JSONObject().put("type", "pairing_confirm").put("session", id);
            if (unlock != null) request.put("unlock", unlock);
            host.send(request.toString());
            password.setVisibility(android.view.View.GONE);
            status.setText(I18n.t("Ожидаем подтверждение второго устройства…"));
        } catch (Exception error) { fail(); }
    }

    private void showDialog() {
        if (dialog != null) return;
        internet = false;
        running = true;
        LinearLayout root = new LinearLayout(activity); root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int)(20 * activity.getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        status = new TextView(activity);
        status.setText(I18n.t(identity
                ? "На ПК выберите «Телефон → Компьютер». Если сети разные, включите «Через интернет» на ПК."
                : "На ПК откройте профиль → «Подключить устройство» → «Компьютер → Телефон»."));
        status.setPadding(0, 0, 0, pad/2);
        root.addView(status);
        image = new ImageView(activity);
        image.setAdjustViewBounds(true);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setVisibility(android.view.View.GONE);
        root.addView(image, new LinearLayout.LayoutParams(-1, pad * 11));
        codeLabel = new TextView(activity);
        codeLabel.setGravity(android.view.Gravity.CENTER);
        codeLabel.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        codeLabel.setTextSize(21);
        codeLabel.setPadding(0, pad/2, 0, pad/2);
        codeLabel.setVisibility(android.view.View.GONE);
        root.addView(codeLabel);
        confirm = action("Код совпадает — подключить");
        confirm.setVisibility(android.view.View.GONE);
        password = new EditText(activity);
        password.setHint(I18n.t("Пароль приложения"));
        password.setSingleLine(true);
        password.setSaveEnabled(false);
        password.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setVisibility(android.view.View.GONE);
        root.addView(password);
        confirm.setOnClickListener(v -> confirmTransfer());
        root.addView(confirm);
        options = new LinearLayout(activity);
        options.setOrientation(LinearLayout.VERTICAL);
        root.addView(options);
        Button scan = action("Сканировать QR с компьютера");
        scan.setOnClickListener(v -> activity.startActivityForResult(new Intent(activity, PairingScannerActivity.class), SCAN));
        options.addView(scan);
        EditText input = new EditText(activity);
        input.setHint("RRXT-5351");
        input.setSaveEnabled(false);
        input.setContentDescription(I18n.t("Код подключения"));
        input.setSingleLine(true);
        input.setGravity(android.view.Gravity.CENTER);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setTypeface(android.graphics.Typeface.MONOSPACE);
        input.setFilters(new android.text.InputFilter[]{ new android.text.InputFilter.LengthFilter(2048) });
        options.addView(input);
        Button enter = action("Подключить по коду");
        enter.setOnClickListener(v -> {
            String value = input.getText().toString().trim();
            if (!PairingDirection.isInvitation(value)) {
                input.setError(I18n.t("Введите 4 буквы и 4 цифры"));
                return;
            }
            input.setText("");
            chooseDirection(value);
        });
        options.addView(enter);
        Button show = action("Показать QR и код на телефоне");
        show.setOnClickListener(v -> {
            options.setVisibility(android.view.View.GONE);
            waitingForQr = true;
            status.setText(I18n.t("Готовим QR…"));
            send(identity ? "pairing_offer" : "pairing_listen");
        });
        options.addView(show);
        retry = action("Повторить");
        retry.setVisibility(android.view.View.GONE);
        retry.setOnClickListener(v -> {
            dialog.dismiss();
            activity.getWindow().getDecorView().post(() -> {
                if (host.ready() && !activity.isFinishing()) open();
            });
        });
        root.addView(retry);
        ThemeSurfaces.apply(root, prefs.getInt("accent_color",0xff9770ff), "light".equals(prefs.getString("theme","dark")));
        ScrollView scroll = new ScrollView(activity); scroll.addView(root);
        dialog = new AlertDialog.Builder(activity).setTitle(I18n.t(identity ? "Подключить устройство" : "Войти по QR или коду"))
                .setView(scroll).setNegativeButton(I18n.t("Закрыть"), null).create();
        dialog.setOnDismissListener(d -> {
            clearInvitation();
            dialog = null; session = ""; running = false;
            send("pairing_cancel");
        });
        dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE | android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        dialog.show();

    }
    private void clearInvitation() {
        qr = selected = "";
        waitingForQr = false;
        if (password != null) {
            password.setText("");
            password.setVisibility(android.view.View.GONE);
        }
        if (image != null) image.setImageDrawable(null);
        if (codeLabel != null) codeLabel.setText("");
    }

    private void renderQr() {
        if (image == null || qr.isEmpty()) return;
        try {
            com.google.zxing.common.BitMatrix matrix = VerificationQr.encode(qr);
            int size = matrix.getWidth(); int[] pixels = new int[size*size];
            for (int y=0;y<size;y++) for (int x=0;x<size;x++) pixels[y*size+x] = matrix.get(x,y) ? Color.BLACK : Color.WHITE;
            image.setImageBitmap(Bitmap.createBitmap(pixels,size,size,Bitmap.Config.ARGB_8888));
            image.setVisibility(android.view.View.VISIBLE);
            status.setText(I18n.t(identity
                    ? codeLabel.getVisibility() == android.view.View.VISIBLE
                        ? "На новом устройстве в той же сети Wi-Fi отсканируйте QR или введите код. Срок действия — 3 минуты."
                        : "Отсканируйте этот QR камерой на новом устройстве. QR действует 3 минуты."
                    : "На компьютере выберите «Ввести код с телефона». Код действует 3 минуты."));
        } catch (Exception error) { fail(); }
    }
    void event(JSONObject event) {
        if ("pairing_found".equals(event.optString("type"))) {
            if (!identity || offered || !prefs.getBoolean("pairing_discovery", true) || dialog != null) return;
            offered = true;
            proposal = new AlertDialog.Builder(activity).setTitle(I18n.t("Рядом найдено устройство Valanium"))
                    .setMessage(I18n.t("Подключить к нему аккаунт? Понадобится отсканировать QR на втором устройстве и сверить код."))
                    .setPositiveButton(I18n.t("Подключить"), (d,w) -> open()).setNegativeButton(I18n.t("Не сейчас"), null).show();
            return;
        }
        String state = event.optString("state"), id = event.optString("session");
        if (dialog == null || id.isEmpty()) return;
        if ("listening".equals(state) && waitingForQr) {
            waitingForQr = false;
            session = id;
            qr = event.optString("qr");
            String code = event.optString("code");
            if (!code.isEmpty()) {
                codeLabel.setText(code);
                codeLabel.setVisibility(android.view.View.VISIBLE);
            }
            renderQr();
            return;
        }
        if ("connecting".equals(state)) { session=id; return; }
        if (!id.equals(session)) return;
        if ("transferring".equals(state)) {
            codeLabel.setVisibility(android.view.View.GONE);
            if (status != null) status.setText(I18n.t("Переносим чаты и сообщения… ") + event.optString("code"));
            if (confirm != null) confirm.setVisibility(android.view.View.GONE);
            if (image != null) image.setVisibility(android.view.View.GONE);
        } else if ("verify".equals(state)) {
            qr = "";
            if (identity && new LocalSecretStore(activity).appPassword()) password.setVisibility(android.view.View.VISIBLE);
            image.setImageDrawable(null);
            options.setVisibility(android.view.View.GONE);
            status.setText(I18n.t("Сверьте код на обоих экранах. Подтвердите только при полном совпадении."));
            codeLabel.setText(event.optString("code"));
            codeLabel.setVisibility(android.view.View.VISIBLE);
            image.setVisibility(android.view.View.GONE); confirm.setVisibility(android.view.View.VISIBLE); confirm.setEnabled(true);
        } else if ("complete".equals(state)) {
            if (dialog != null) { dialog.setOnDismissListener(null); dialog.dismiss(); dialog=null; }
            clearInvitation();
            session = ""; running = false; status(identity);
            android.widget.Toast.makeText(activity,I18n.t("Устройство подключено. Чаты и история перенесены."),android.widget.Toast.LENGTH_LONG).show();
        } else if ("failed".equals(state)) fail();
    }
    void result(int code, Intent data) {
        if (code == Activity.RESULT_OK && data != null) {
            pendingQr = data.getStringExtra("pairing_qr");
            if (pendingQr == null) pendingQr = "";
            if (host.ready()) status(identity);
        }
    }
    void fail() {
        clearInvitation();
        session = "";
        if (dialog == null) return;
        options.setVisibility(android.view.View.GONE);
        codeLabel.setVisibility(android.view.View.GONE);
        retry.setVisibility(android.view.View.VISIBLE);
        if (image != null) image.setVisibility(android.view.View.GONE);
        if (confirm != null) confirm.setVisibility(android.view.View.GONE);
        if (status != null) status.setText(I18n.t(internet
                ? "Проверьте подключение и маршрут на обоих устройствах. Откройте новый QR для интернета."
                : "Не удалось соединиться в локальной сети. Выберите «Через интернет» на ПК и отсканируйте новый QR."));
    }
}
