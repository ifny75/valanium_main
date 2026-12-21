package app.valanium;

import android.app.Activity;
import android.app.AlertDialog;
import android.Manifest;
import android.content.pm.PackageManager;
import android.content.Intent;
import android.net.Uri;


import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.Build;
import android.os.Bundle;
import android.util.Base64;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.MotionEvent;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Calendar;

import app.valanium.core.Commands;
import app.valanium.core.Core;

/** Нативный мобильный интерфейс поверх общего Rust-ядра Valanium. */
public final class MainActivity extends Activity implements Events.Listener {
    private static long backgroundedAt = -1L;
    private ActionSheet sheet;
    private android.view.ActionMode selectionMode;
    private boolean selectingChats;
    private boolean pickingMessages;
    private final Set<String> selectedItems = new LinkedHashSet<>();

    private PairingUi pairingUi;
    private CallUi callUi;
    private boolean foregroundAuthorized;
    private boolean warmCoreUnlock;

    private static final String SERVER_BASIC_URL = "wss://valanium.com/ws";
    /*
      Адреса onion-входа здесь нет намеренно: их несколько, они меняются вместе
      с узлами, и сервер называет их сам в HELLO. Приложение просит режим, а
      какой вход открыт сегодня — решает ядро (routes_for в client.rs).
    */
    private static final String SERVER_ONION_URL = "valanium://onion";
    private static final String SERVER_AUTO_URL = "valanium://auto";
    private static final String TRANSPORT_KEY = "transport";
    private static final int LEGACY_VIOLET = Color.rgb(124, 0, 255);
    private static final int MESSENGER_BLUE = 0xff4659ed;
    private static final int FRIENDLY_VIOLET = Color.rgb(151, 112, 255);
    /** Какой узел выбран вторым плечом. Пусто — выбирает сеть. */
    private static final String HOP_KEY = "multihop_node";
    /** Имена те же, что на странице состояния сети: человек выбирает из них же. */
    private static final String[] HOP_NODES = { "alpha", "beta", "gamma" };
    private static final String RELEASES_URL = "https://valanium.com/v1/releases/latest";
    /** Сколько сообщений поднимать за раз. Остальное — по прокрутке вверх. */
    private static final int HISTORY_PAGE = 40;
    private final Set<String> refreshRequests = new HashSet<>();

    /**
     * Уже поднятая переписка — на время сеанса.
     *
     * Хранятся лёгкие модели строк, а View существуют только в видимой области.
     * Повторное открытие не обращается к ядру, а фото декодируются в ограниченный
     * LRU-кэш превью. Всё только в памяти и намеренно: расшифрованный текст в
     * SharedPreferences пережил бы закрытие приложения и обошёл бы весь смысл
     * запечатанной базы.
     */
    private final Map<String, ChatPage> pages = new LinkedHashMap<>();

    /** Превью списка живут только в памяти; исходник остаётся в шифрованной БД. */
    private static final class ConversationPreview {
        String text;
        boolean outgoing;
        long timestamp;
        int unread;
        boolean call;

        ConversationPreview(String text, boolean outgoing, long timestamp) {
            this.text = text;
            this.outgoing = outgoing;
            this.timestamp = timestamp;
        }
    }

    private final Map<String, ConversationPreview> previews = new LinkedHashMap<>();
    private final Set<String> previewRequests = new HashSet<>();

    /** Правила приватности целиком — тот же документ, что лежит в ядре. */
    private JSONObject privacy;
    /** Книга отношений: устройство → запись. */
    private final Map<String, JSONObject> directory = new LinkedHashMap<>();
    private JSONObject access;
    private View screenPrivacy;
    private View screenPrivacySection;
    private View screenSecurity;
    private View screenAdmin;
    private View screenChatSettings;
    private View screenData;

    /** Нижний островок: три корневых экрана и размытая подложка. */
    private BlurPanel tabBar;
    /** Продолжение верхней панели под прозрачной системной строкой Android 15. */
    private View statusBarPanel;

    /** Признаёт ли сервер это устройство владельцем. Решает сервер, не мы. */
    private boolean admin;

    /** Умеет ли сервер значки и цвета. Старый рвёт соединение на таком кадре. */
    private boolean decorSupported;

    /** Свои значок и цвет. Пусто — не выбраны. */
    private String myEmblem = "";
    private String myColor = "";
    private View screenAppearance;
    private View screenConnection;
    private View screenProtection;
    private boolean databaseOpening;

    /**
     * Куда вернёт «назад».
     *
     * Раньше «назад» с любого экрана вело на список переписок, а из приватности
     * и оформления не вело никуда — приложение просто закрывалось. Теперь путь
     * запоминается: раздел приватности → список разделов → настройки → главная.
     */
    private final List<View> history = new ArrayList<>();
    private View currentScreen;

    /**
     * Куда идёт переход: 1 — вглубь, -1 — назад.
     *
     * Экран приезжает с той стороны, куда движется путь, и уезжает в
     * противоположную. Без этого «вперёд» и «назад» выглядят одинаково, и
     * взгляд теряет, где он оказался.
     */
    private int navDirection = 1;
    /** Не переигрывать motion выбранной вкладки при обычной перекраске экрана. */

    /** Чем сейчас отфильтрован список переписок. Пусто — показываем всё. */
    private String listFilter = "";

    private LinearLayout privacyGroups;
    private ListView requestList;

    private static final int CHAT_ROW_SEARCH = 0;
    private static final int CHAT_ROW_NOTICE = 1;
    private static final int CHAT_ROW_EMPTY = 2;
    private static final int CHAT_ROW_ACTION = 3;
    private static final int CHAT_ROW_PEER = 4;

    /** Модель строки списка диалогов; View в ней намеренно нет. */
    private static final class ChatListItem {
        final int kind;
        final String peer;
        final String text;
        final JSONObject search;
        final int action;

        private ChatListItem(int kind, String peer, String text, JSONObject search, int action) {
            this.kind = kind;
            this.peer = peer;
            this.text = text;
            this.search = search;
            this.action = action;
        }

        static ChatListItem search(JSONObject value) {
            return new ChatListItem(CHAT_ROW_SEARCH, null, null, value, 0);
        }

        static ChatListItem notice(String value) {
            return new ChatListItem(CHAT_ROW_NOTICE, null, value, null, 0);
        }

        static ChatListItem empty() {
            return new ChatListItem(CHAT_ROW_EMPTY, null, null, null, 0);
        }

        static ChatListItem action(String label, int action) {
            return new ChatListItem(CHAT_ROW_ACTION, null, label, null, action);
        }

        static ChatListItem peer(String peer) {
            return new ChatListItem(CHAT_ROW_PEER, peer, null, null, 0);
        }
    }

    private static final class RequestListItem {
        final String device;
        final JSONObject entry;

        RequestListItem(String device, JSONObject entry) {
            this.device = device;
            this.entry = entry;
        }
    }

    /** Одна строка виртуализированной ленты. Расшифрованный текст живёт только в памяти. */
    private static final class TimelineItem {
        final boolean separator;
        final String body;
        final boolean outgoing;
        final long timestamp;
        final String id;
        int bottomMarginDp = 8;
        String callKind;
        long callSeconds;

        private TimelineItem(boolean separator, String body, boolean outgoing,
                long timestamp, String id) {
            this.separator = separator;
            this.body = body;
            this.outgoing = outgoing;
            this.timestamp = timestamp;
            this.id = id;
        }

        static TimelineItem separator(long timestamp) {
            return new TimelineItem(true, null, false, timestamp, null);
        }

        static TimelineItem message(String body, boolean outgoing, long timestamp, String id) {
            return new TimelineItem(false, body, outgoing, timestamp, id);
        }
    }

    /** Состояние одной беседы в кэше. */
    private static final class ChatPage {
        final List<TimelineItem> timeline = new ArrayList<>();
        final List<TimelineItem> calls = new ArrayList<>();
        String oldest;
        boolean hasMore = true;
        boolean loading;
        boolean loaded;
        /** Отрицательное — «прокрутить вниз», как при первом открытии. */
        int firstVisible = -1;
        int topOffset;
    }

    private ChatPage page(String conversation) {
        ChatPage entry = pages.get(conversation);
        if (entry == null) {
            entry = new ChatPage();
            pages.put(conversation, entry);
        }
        return entry;
    }
    private static final int NOTIFICATION_PERMISSION_REQUEST = 1001;
    private static final int AVATAR_PICK_REQUEST = 1002;
    private static final int PHOTO_PICK_REQUEST = 1003;
    private static final int WALLPAPER_PICK_REQUEST = 1004;
    private boolean diagnosticsRequested;
    private boolean avatarThumbnailPending;
    private long avatarEditGeneration;
    private Bitmap customWallpaperBitmap;
    private View chatWallpaperLayer;
    private Button customWallpaperSelect, customWallpaperRemove;
    private static final int MICROPHONE_PERMISSION_REQUEST = 1004;
    private static final int VERIFICATION_IMAGE_REQUEST = 1005;
    private String verificationImagePeer;
    private AlertDialog verificationDialog;
    /** Дольше не пишем: сообщение обязано пролезть в один кадр сервера. */
    private static final int MAX_VOICE_SEC = 120;
    private static final String CONTENT_PREFIX = "\u2063OBS1:";

    private final Map<String, String> conversations = new LinkedHashMap<>();
    private final Map<String, Profile> profiles = new LinkedHashMap<>();

    private View screenBoot;
    private View screenMigrate;
    private View screenEntry;
    private View screenChat;
    private View screenCalls;
    private VirtualListAdapter<String> callListAdapter;
    private View screenConversation;
    private View screenProfile;
    private View screenSettings;
    private EditText migrationPassword;
    private EditText invite;
    private Button entrySubmit;
    private TextView myDevice;
    private View status;
    private String statusText = "";
    private EditText newPeer;
    private ListView contactList;
    private ListView messagesList;
    private VirtualListAdapter<ChatListItem> chatListAdapter;
    private VirtualListAdapter<RequestListItem> requestListAdapter;
    private VirtualListAdapter<TimelineItem> messageListAdapter;
    /** Не принимать служебную перекладку адаптера за прокрутку человека к началу. */
    private boolean messagePagingEnabled;
    private View scrollToBottom;
    private EditText composer;
    private TextView peerName;
    private TextView peerAvatar;
    private TextView myChatCode;
    private TextView profileChatCode;
    private TextView profileFingerprint;
    private TextView profileAvatar;
    private SeekBar messageTextSize;
    private SeekBar messageWidth;
    private TextView messageTextValue;
    private TextView messageWidthValue;
    private TextView settingsPreviewIn;
    private TextView settingsPreviewOut;
    private SeekBar interfaceScale;
    private TextView interfaceScaleValue;
    private Switch compactMessages;
    private Switch squareAvatars;
    private SeekBar cornerRadius;
    private SeekBar bubbleRadius;
    private TextView cornerRadiusValue;
    private TextView bubbleRadiusValue;
    private View screenRecover;
    private EditText recoverCode;
    private Button recoverSubmit;
    private TextView recoverError;
    private TextView recoveryCodeText;
    private Button recoveryCodeToggle;
    private Button recoveryCodeCopy;
    private String recoveryCodeValue = "";
    private boolean registrationPending;
    private boolean seedBackupPending;
    private View recordingBar;
    private TextView recordingTime;
    private android.widget.ImageButton recordVoice;
    private MediaRecorder voiceRecorder;
    private File voiceFile;
    private long voiceStartedAt;
    private String recordingPeer;
    private VoiceProgress recordingWave;
    private final VoiceEnvelope voicePeaks = new VoiceEnvelope();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private View inAppBanner;
    private Runnable dismissBanner;
    private Runnable voiceTicker;
    private MediaPlayer voicePlayer;
    private Runnable resetVoiceControls;
    private android.widget.ImageButton activeVoiceButton;
    private SharedPreferences appearancePreferences;
    private final Set<String> readIds = new HashSet<>();
    private final Map<String, String> deliveryStates = new LinkedHashMap<>();
    private boolean deliveryOnline;
    private String deliveryKey(String conversation, String id) {
        return (conversation == null ? "" : conversation) + ":" + id;
    }
    private final Set<String> sentReadIds = new HashSet<>();
    /** Ограниченный кэш превью; полноразмерные расшифрованные Bitmap не удерживаем. */
    private final android.util.LruCache<String, Bitmap> messageThumbnails =
            new android.util.LruCache<String, Bitmap>(12 * 1024) {
                @Override protected int sizeOf(String key, Bitmap value) {
                    return Math.max(1, value.getByteCount() / 1024);
                }
            };

    private String currentPeer;
    private String myDeviceHex = "";
    private String myIdentityHex = "";
    private String ownChatCode = "";
    private String pendingChatCode;
    private boolean profilesSupported;
    private boolean migratedMultiHop;
    private volatile boolean localPolling;
    private Thread localPoller;

    @Override
    protected void attachBaseContext(android.content.Context base) { super.attachBaseContext(I18n.localizedContext(base)); }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        if("light".equals(getSharedPreferences("appearance",0).getString("theme","dark")))super.setTheme(R.style.Valanium_Theme_Light);
        super.onCreate(savedInstanceState);
        rememberDebugServer();
        configureWindow();
        applyScreenPrivacy(screenPrivacyEnabled());
        setContentView(R.layout.activity_main);

        screenBoot = findViewById(R.id.screen_boot);
        screenMigrate = findViewById(R.id.screen_migrate);
        screenEntry = findViewById(R.id.screen_entry);
        screenChat = findViewById(R.id.screen_chat);
        screenCalls = findViewById(R.id.screen_calls);
        screenConversation = findViewById(R.id.screen_conversation);
        screenProfile = findViewById(R.id.screen_profile);
        screenSettings = findViewById(R.id.screen_settings);
        screenPrivacy = findViewById(R.id.screen_privacy);
        screenPrivacySection = findViewById(R.id.screen_privacy_section);
        tabBar = findViewById(R.id.tab_bar);
        screenSecurity = findViewById(R.id.screen_security);
        screenAdmin = findViewById(R.id.screen_admin);
        screenChatSettings = findViewById(R.id.screen_chat_settings);
        screenData = findViewById(R.id.screen_data);
        screenAppearance = findViewById(R.id.screen_appearance);
        screenConnection = findViewById(R.id.screen_connection);
        screenProtection = findViewById(R.id.screen_protection);
        privacyGroups = findViewById(R.id.privacy_groups);
        requestList = findViewById(R.id.request_list);
        migrationPassword = findViewById(R.id.migration_password);
        invite = findViewById(R.id.invite);
        invite.setVisibility(View.GONE);
        entrySubmit = findViewById(R.id.entry_submit);
        myDevice = findViewById(R.id.my_device);
        status = findViewById(R.id.status);
        status.setOnClickListener(v -> toast(statusText));
        newPeer = findViewById(R.id.new_peer);
        contactList = findViewById(R.id.contact_list);
        messagesList = findViewById(R.id.messages_scroll);
        configureVirtualLists();
        scrollToBottom = findViewById(R.id.scroll_to_bottom);
        composer = findViewById(R.id.composer);
        peerName = findViewById(R.id.peer_name);
        peerAvatar = findViewById(R.id.peer_avatar);
        myChatCode = findViewById(R.id.my_chat_code);
        profileChatCode = findViewById(R.id.profile_chat_code);
        profileFingerprint = findViewById(R.id.profile_fingerprint);
        profileAvatar = findViewById(R.id.profile_avatar);
        messageTextSize = findViewById(R.id.message_text_size);
        messageWidth = findViewById(R.id.message_width);
        messageTextValue = findViewById(R.id.message_text_value);
        messageWidthValue = findViewById(R.id.message_width_value);
        settingsPreviewIn = findViewById(R.id.settings_preview_in);
        settingsPreviewOut = findViewById(R.id.settings_preview_out);
        settingsPreviewIn.setTag(R.id.self_colored_tag, Boolean.TRUE);
        settingsPreviewOut.setTag(R.id.self_colored_tag, Boolean.TRUE);
        interfaceScale = findViewById(R.id.interface_scale);
        interfaceScaleValue = findViewById(R.id.interface_scale_value);
        compactMessages = findViewById(R.id.compact_messages);
        squareAvatars = findViewById(R.id.square_avatars);
        cornerRadius = findViewById(R.id.corner_radius);
        bubbleRadius = findViewById(R.id.bubble_radius);
        cornerRadiusValue = findViewById(R.id.corner_radius_value);
        bubbleRadiusValue = findViewById(R.id.bubble_radius_value);
        screenRecover = findViewById(R.id.screen_recover);
        recoverCode = findViewById(R.id.recover_code);
        recoverSubmit = findViewById(R.id.recover_submit);
        recoverError = findViewById(R.id.recover_error);
        recoveryCodeText = findViewById(R.id.recovery_code_text);
        recoveryCodeToggle = findViewById(R.id.recovery_code_toggle);
        recoveryCodeCopy = findViewById(R.id.recovery_code_copy);
        recordingBar = findViewById(R.id.recording_bar);
        recordingTime = findViewById(R.id.recording_time);
        recordVoice = findViewById(R.id.record_voice);

        findViewById(R.id.migrate).setOnClickListener(v -> migrateLegacyDatabase());
        findViewById(R.id.reset_legacy).setOnClickListener(v -> confirmResetLegacyDatabase());
        entrySubmit.setOnClickListener(v -> register());
        findViewById(R.id.send).setFocusable(false);
        findViewById(R.id.send).setOnClickListener(v -> send());
        scrollToBottom.setOnClickListener(v -> scrollToLatest(true));
        composer.setOnFocusChangeListener((view, focused) -> {
            if (focused) ui.postDelayed(() -> scrollToLatest(false), 180);
        });
        composer.setOnClickListener(v -> ui.postDelayed(() -> scrollToLatest(false), 120));
        findViewById(R.id.open_chat).setOnClickListener(v -> openNewChat());
        myDevice.setOnClickListener(v -> copyDevice());
        myChatCode.setOnClickListener(v -> copyChatCode());
        findViewById(R.id.profile_edit).setOnClickListener(v -> editDisplayName(myDeviceHex, true));
        findViewById(R.id.profile_share).setOnClickListener(v -> findViewById(R.id.account_share).performClick());
        findViewById(R.id.chat_back).setOnClickListener(v -> goBack());
        findViewById(R.id.pick_cancel).setOnClickListener(v -> finishPicking());
        findViewById(R.id.pick_copy).setOnClickListener(v -> copyPicked());
        findViewById(R.id.pick_forward).setOnClickListener(v -> forwardPicked());
        findViewById(R.id.pick_delete).setOnClickListener(v -> deletePicked());
        findViewById(R.id.profile_back).setOnClickListener(v -> goBack());
        findViewById(R.id.settings_back).setOnClickListener(v -> goBack());
        findViewById(R.id.privacy_back).setOnClickListener(v -> goBack());
        findViewById(R.id.privacy_section_back).setOnClickListener(v -> goBack());
        findViewById(R.id.appearance_back).setOnClickListener(v -> goBack());
        findViewById(R.id.open_appearance).setOnClickListener(v -> open(screenAppearance));
        LinearLayout details = findViewById(R.id.network_details);
        View info = findViewById(R.id.network_info);
        View arrow = details.getChildAt(details.getChildCount() - 1);
        MotionSpring reveal = new MotionSpring(value -> arrow.setRotation(90f * value));
        details.setOnClickListener(v -> {
            boolean expand = info.getVisibility() != View.VISIBLE;
            info.setVisibility(expand ? View.VISIBLE : View.GONE);
            details.setSelected(expand);
            reveal.animateTo(expand ? 1f : 0f);
            if (expand) {
                renderTorCircuit();
                info.post(() -> {
                    if (info.isShown()) info.requestRectangleOnScreen(
                            new android.graphics.Rect(0, 0, info.getWidth(), Math.min(info.getHeight(), dp(190))));
                });
            }
        });
        findViewById(R.id.open_connection).setOnClickListener(v -> {
            open(screenConnection);
            renderConnectionOverview();
            renderTorCircuit();
        });
        findViewById(R.id.tor_circuit_refresh).setOnClickListener(v -> renderTorCircuit());
        findViewById(R.id.open_protection).setOnClickListener(v -> open(screenProtection));
        findViewById(R.id.connection_back).setOnClickListener(v -> goBack());
        findViewById(R.id.protection_back).setOnClickListener(v -> goBack());
        findViewById(R.id.open_profile_row).setOnClickListener(v -> open(screenProfile));
        findViewById(R.id.chat_code_row).setOnClickListener(v -> copyChatCode());
        findViewById(R.id.nav_chats).setOnClickListener(v -> switchTab(screenChat));
        findViewById(R.id.nav_calls).setOnClickListener(v -> switchTab(screenCalls));
        findViewById(R.id.open_settings).setOnClickListener(v -> open(screenSettings));
        findViewById(R.id.nav_profile).setOnClickListener(v -> switchTab(screenProfile));
        findViewById(R.id.security_back).setOnClickListener(v -> goBack());
        findViewById(R.id.admin_back).setOnClickListener(v -> goBack());
        findViewById(R.id.chat_settings_back).setOnClickListener(v -> goBack());
        findViewById(R.id.data_back).setOnClickListener(v -> goBack());
        findViewById(R.id.open_security).setOnClickListener(v -> open(screenSecurity));
        findViewById(R.id.open_emblem).setOnClickListener(v -> chooseEmblem());
        findViewById(R.id.open_profile_color).setOnClickListener(v -> chooseProfileColor());
        findViewById(R.id.open_fingerprint).setOnClickListener(v -> showFingerprint());
        profileChatCode.setOnClickListener(v -> copyChatCode());
        findViewById(R.id.copy_device_row).setOnClickListener(v -> copyDevice());
        findViewById(R.id.copy_identity_row).setOnClickListener(v -> {
            if (myIdentityHex.isEmpty()) return;
            copyToClipboard(myIdentityHex, getString(R.string.identity_copied));
        });
        findViewById(R.id.open_admin).setOnClickListener(v -> openAdmin());
        wireAdmin();
        wireData();
        callUi=new CallUi(this,new CallUi.Host(){
            public void send(JSONObject command){submit(command.toString());}
            public void begin(String id,boolean audio){stopLocalPolling();ValaniumService.start(MainActivity.this);CallAudioService.start(MainActivity.this,id,audio);}
            public String name(String peer){return displayName(peer);}
            public void avatar(TextView view,String peer){applyAvatar(view,profiles.get(peer),initials(displayName(peer)),peer);}
            public void banner(View view){showCallBanner(view);}
        });
        pairingUi = new PairingUi(this, new PairingUi.Host() {
            public void send(String command) { submit(command); }
            public boolean ready() { return foregroundAuthorized; }
        });
        android.view.View dataClear = findViewById(R.id.data_clear_chats);
        ViewGroup dataParent = (ViewGroup)dataClear.getParent().getParent();
        dataParent.addView(pairingUi.controls());
        Button pairEntry = new Button(this, null, 0, R.style.Valanium_Button_Dark); pairEntry.setAllCaps(false);
        pairEntry.setText(I18n.t("Войти по QR или коду"));
        pairEntry.setMinimumHeight(dp(48));
        pairEntry.setPadding(dp(14), dp(10), dp(14), dp(10));
        pairEntry.setOnClickListener(v -> pairingUi.open());
        findViewById(R.id.profile_link_device).setOnClickListener(v -> pairingUi.open());
        ((ViewGroup)findViewById(R.id.entry_submit).getParent()).addView(pairEntry);
        findViewById(R.id.copy_chat_code).setOnClickListener(v -> copyChatCode());
        findViewById(R.id.open_chat_settings).setOnClickListener(v -> open(screenChatSettings));
        findViewById(R.id.open_data).setOnClickListener(v -> {
            open(screenData);
            renderDataSizes();
        });
        findViewById(R.id.open_privacy).setOnClickListener(v -> {
            open(screenPrivacy);
            renderPrivacySections();
        });
        findViewById(R.id.open_invites).setOnClickListener(v -> showInvites());
        findViewById(R.id.peer_name).setOnClickListener(v -> {
            if (currentPeer != null) showPeerCard(currentPeer);
        });
        findViewById(R.id.peer_avatar).setOnClickListener(v -> {
            if (currentPeer != null) showPeerAvatarOrCard(currentPeer);
        });
        findViewById(R.id.reply_cancel).setOnClickListener(v -> setReply(null, null));
        wireTyping();
        wireSearch();
        wireListTabs();
        findViewById(R.id.call_peer).setOnClickListener(v -> showCallPreview());
        findViewById(R.id.avatar_upload).setOnClickListener(v -> chooseAvatar());
        findViewById(R.id.chat_logo).setOnClickListener(v -> open(screenProfile));
        findViewById(R.id.profile_avatar).setOnClickListener(v -> showOwnAvatarOrChoose());
        findViewById(R.id.attach_photo).setOnClickListener(v -> choosePhoto());

        findViewById(R.id.verify_peer).setOnClickListener(v -> { if (currentPeer != null) submit(Commands.verify(currentPeer)); });
        configureRecovery();
        findViewById(R.id.revoke_other_devices).setOnClickListener(v ->
                new AlertDialog.Builder(this)
                        .setTitle(R.string.revoke_devices_title)
                        .setMessage(R.string.revoke_devices_confirm)
                        .setPositiveButton(R.string.revoke_devices_action,
                                (dialog, which) -> submit(Commands.revokeOtherDevices()))
                        .setNegativeButton(R.string.cancel, null)
                        .show());
        configureVoice();
        configurePreferences();
        configureAccountActions();
        TextView compactStatus = findViewById(R.id.status_text);
        compactStatus.setMaxWidth(dp(76));
        compactStatus.setSingleLine(true);
        compactStatus.setEllipsize(TextUtils.TruncateAt.END);
        // Sharing has a labelled action in the empty state and in settings.
        findViewById(R.id.copy_chat_code).setVisibility(View.GONE);
        configureTransport();
        for (String[][] table : new String[][][]{EMBLEMS, PROFILE_COLORS})
            for (String[] row : table) for (int i=1;i<row.length;i++) row[i]=I18n.t(row[i]);
        findViewById(R.id.language_entry).setOnClickListener(v -> chooseLanguage());
        findViewById(R.id.language_settings).setOnClickListener(v -> chooseLanguage());
        configureEntryExperience();
        wireChatSettings();
        configureInsets();
        // Reserve the measured island height, including its margin, outside root content.
        tabBar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int reserve = tabBar.getHeight() + ((FrameLayout.LayoutParams) tabBar.getLayoutParams()).bottomMargin + dp(12);
            ScrollView profileScroll = findViewById(R.id.profile_scroll);
            profileScroll.setPadding(0, 0, 0, reserve);
            for (int id : new int[]{R.id.contact_list, R.id.request_list, R.id.call_list}) {
                View list = findViewById(id);
                list.setPadding(list.getPaddingLeft(), list.getPaddingTop(), list.getPaddingRight(), reserve);
            }
        });

        show(screenBoot);
        if (migratedMultiHop) {
            new AlertDialog.Builder(this)
                    .setTitle(R.string.route_migrated_title)
                    .setMessage(R.string.route_migrated_message)
                    .setPositiveButton(R.string.ok, null)
                    .show();
        }
        requestNotificationPermission();
        try {
            if (!ValaniumService.isSigningOut() && !ValaniumService.core().isOpen()) {
                autoOpenDatabase();
            }
        } catch (Throwable error) {
            showStartupError(error);
        }
        new Handler(Looper.getMainLooper()).postDelayed(this::checkForUpdates, 1800);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if(appUpdates!=null)appUpdates.resume();
        refreshPeerActivity();
        try {
            if (ValaniumService.isSigningOut()) return;
            if (!ValaniumService.core().isOpen()) { autoOpenDatabase(); return; }
            LocalSecretStore secrets = new LocalSecretStore(this);
            long elapsed = backgroundedAt < 0 ? Long.MAX_VALUE
                    : Math.max(0L, SystemClock.elapsedRealtime() - backgroundedAt);
            if (secrets.locked() && elapsed >= secrets.lockSeconds() * 1000L) {
                foregroundAuthorized = false;
                warmCoreUnlock = true;
                askForUnlock();
                return;
            }
            if (secrets.appPassword() && elapsed >= Math.max(1, secrets.lockSeconds()) * 1000L) {
                foregroundAuthorized = false;
                askForAppPassword(true);
                return;
            }
            authorizeForeground();
        } catch (Throwable error) {
            showStartupError(error);
        }
    }

    @Override
    protected void onStop() {
        if (sheet != null) sheet.dismiss();
        if (callUi != null) callUi.suspend();
        if (pairingUi != null) pairingUi.releaseDiscovery();
        if (pairingUi != null) pairingUi.stop();
        if (pickingMessages) finishPicking();
        if (selectionMode != null) selectionMode.finish();
        if(appUpdates!=null)appUpdates.pause();
        stopTyping();
        ui.removeCallbacks(presencePulse);
        ui.removeCallbacks(checkVisibleReads);
        ui.removeCallbacks(activityExpiry);
        peerTypingUntil.clear();
        for(Runnable timeout:callProbeTimeouts.values())ui.removeCallbacks(timeout);callProbeTimeouts.clear();
        backgroundedAt = SystemClock.elapsedRealtime();
        foregroundAuthorized = false;
        stopRecording(false);
        stopVoicePlayback();
        stopLocalPolling();
        Events.unsubscribe(this);
        if(!BackgroundDelivery.persistent(this)&&!CallAudioService.active()){
            ValaniumService.stop(this);
            if(ValaniumService.core().isOpen())ValaniumService.core().submit(Commands.disconnect());
        }
        super.onStop();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
            int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if(requestCode==CallUi.PERMISSION){callUi.permission(grantResults.length>0&&grantResults[0]==PackageManager.PERMISSION_GRANTED);return;}
        if (requestCode == MICROPHONE_PERMISSION_REQUEST) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startRecording();
            } else {
                toast(getString(R.string.voice_permission_needed));
            }
            return;
        }
        if (requestCode != NOTIFICATION_PERMISSION_REQUEST) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED
                && ValaniumService.core().isOpen()) {
            stopLocalPolling();
            startEventDelivery();
        } else if (ValaniumService.core().isOpen()) {
            startLocalPolling();
            showBanner(getString(R.string.notifications_disabled_title),
                    getString(R.string.notifications_disabled_hint), this::openNotificationSettings);
        }
    }

    private void openNotificationSettings() {
        Intent settings = new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, getPackageName());
        startActivity(settings);
    }

    private void configureWindow() {
        Window window = getWindow();
        window.setStatusBarColor(Color.TRANSPARENT);
        // The app draws behind the navigation bar on every version; a coloured or
        // contrast-scrimmed bar shows up as a dark block on 3-button phones.
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) window.setDecorFitsSystemWindows(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setNavigationBarContrastEnforced(false);
            window.setStatusBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // Before API 30 the IME only reaches window insets with adjustResize plus
            // a layout-fullscreen decor; adjustNothing left the composer under the keyboard.
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        // Не запрашиваем InsetsController до появления DecorView: Android 17 в
        // таком случае выбрасывает NPE внутри PhoneWindow ещё до setContentView().
    }

    private void configureInsets() {
        View root = findViewById(R.id.app_root);
        if (root instanceof ViewGroup) ((ViewGroup) root).setClipChildren(false);
        FrameLayout windowContent = findViewById(android.R.id.content);
        if (windowContent != null) {
            statusBarPanel = new View(this);
            windowContent.addView(statusBarPanel,
                    new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0));
        }
        root.addOnLayoutChangeListener((view, left, top, right, bottom,
                oldLeft, oldTop, oldRight, oldBottom) -> layoutTopBars());
        root.setOnApplyWindowInsetsListener((view, windowInsets) -> {
            int top;
            int navigation;
            int keyboardInset;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Insets bars = windowInsets.getInsets(WindowInsets.Type.systemBars());
                Insets ime = windowInsets.getInsets(WindowInsets.Type.ime());
                top = bars.top;
                navigation = bars.bottom;
                keyboardInset = ime.bottom;
            } else {
                // With adjustResize the legacy bottom inset is max(navigation bar, keyboard).
                top = windowInsets.getSystemWindowInsetTop();
                navigation = windowInsets.getStableInsetBottom();
                int bottom = windowInsets.getSystemWindowInsetBottom();
                keyboardInset = bottom > navigation + dp(40) ? bottom : 0;
            }
            boolean keyboard = keyboardInset > 0;
            // Content runs under the floating navigation island; only the keyboard pushes it up.
            systemTopInset = top;
            if (callBanner != null) {
                FrameLayout.LayoutParams strip = (FrameLayout.LayoutParams) callBanner.getLayoutParams();
                if (strip.topMargin != top) { strip.topMargin = top; callBanner.setLayoutParams(strip); }
            }
            view.setPadding(dp(16), top + (callBanner == null ? 0 : dp(CALL_BANNER_DP)), dp(16), keyboardInset);
            // The conversation has no island, so its composer must clear the gesture/3-button bar itself.
            screenConversation.setPadding(screenConversation.getPaddingLeft(), screenConversation.getPaddingTop(),
                    screenConversation.getPaddingRight(), keyboard ? dp(6) : navigation + dp(6));
            FrameLayout.LayoutParams island = (FrameLayout.LayoutParams) tabBar.getLayoutParams();
            int islandBottom = navigation + dp(10);
            if (island.bottomMargin != islandBottom) {
                island.bottomMargin = islandBottom;
                tabBar.setLayoutParams(island);
            }
            layoutChatWallpaper();
            layoutStatusBarPanel(view, top);
            view.post(this::layoutTopBars);
            if (keyboard && screenConversation.getVisibility() == View.VISIBLE) {
                ui.post(() -> scrollToLatest(false));
            }
            return windowInsets;
        });
        root.requestApplyInsets();
    }

    private static final int CALL_BANNER_DP = 44;
    private View callBanner;
    private int systemTopInset;

    /** A minimized call lives in a strip under the status bar; the app moves down to make room. */
    private void showCallBanner(View banner) {
        FrameLayout windowContent = findViewById(android.R.id.content);
        if (callBanner != null && callBanner != banner && callBanner.getParent() != null) {
            ((ViewGroup) callBanner.getParent()).removeView(callBanner);
        }
        callBanner = banner;
        if (banner != null && banner.getParent() == null && windowContent != null) {
            FrameLayout.LayoutParams strip = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(CALL_BANNER_DP));
            strip.topMargin = systemTopInset;
            windowContent.addView(banner, strip);
            if (motionEnabled()) { banner.setAlpha(0f); banner.setTranslationY(-dp(12)); banner.animate().alpha(1f).translationY(0).setDuration(180).start(); }
        }
        View root = findViewById(R.id.app_root);
        if (root != null) root.requestApplyInsets();
    }

    private void layoutStatusBarPanel(View root, int statusBarHeight) {
        if (statusBarPanel == null) return;
        ViewGroup.LayoutParams params = statusBarPanel.getLayoutParams();
        // Панель добавлена прямо в android.R.id.content, вне внутренних полей
        // app_root, поэтому MATCH_PARENT действительно равен ширине дисплея.
        params.width = ViewGroup.LayoutParams.MATCH_PARENT;
        params.height = statusBarHeight;
        statusBarPanel.setLayoutParams(params);
        statusBarPanel.setBackgroundColor(systemTopColor());
    }

    /**
     * Верхняя панель принадлежит окну, а не карточке экрана: растягиваем её
     * поверх общих полей контента и разрешаем родителям рисовать за границами.
     * Так все разделы остаются выровнены по 16 dp, но шапка касается обоих
     * краёв и визуально продолжается системной строкой состояния.
     */
    private void layoutTopBars() {
        View root = findViewById(R.id.app_root);
        if (root == null || root.getWidth() == 0) return;
        layoutTopBars(root, root, root.getWidth());
    }

    private void layoutTopBars(View view, View root, int windowWidth) {
        // The header may extend sideways beyond the screen's content inset,
        // but a sibling scrolling viewport must never extend over that header.
        if (view instanceof ScrollView && view.getId() != R.id.profile_scroll && findTopBar(view) == null) {
            ScrollView viewport = (ScrollView) view;
            viewport.setClipChildren(true);
            viewport.setClipToPadding(true);
            if (viewport.getWidth() > 0 && viewport.getHeight() > 0) {
                android.graphics.Rect bounds = new android.graphics.Rect(
                        0, 0, viewport.getWidth(), viewport.getHeight());
                if (!bounds.equals(viewport.getClipBounds())) viewport.setClipBounds(bounds);
            }
        }
        if ("valanium_top_bar".equals(view.getTag())) {
            ViewGroup.LayoutParams params = view.getLayoutParams();
            if (params.width != windowWidth) {
                params.width = windowWidth;
                view.setLayoutParams(params);
            }
            view.setTranslationX(-root.getPaddingLeft());
            for (android.view.ViewParent parent = view.getParent(); parent instanceof ViewGroup;
                    parent = parent.getParent()) {
                ViewGroup group = (ViewGroup) parent;
                group.setClipChildren(false);
                group.setClipToPadding(false);
                if (group == root) break;
            }
            applyTopBarBackground(view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                layoutTopBars(group.getChildAt(i), root, windowWidth);
            }
        }
    }

    private void applyTopBarBackground(View view) {
        view.setBackgroundColor(topBarColor());
        view.setElevation(1f);
    }

    private int topBarColor() { return themeBackground(); }

    private int systemTopColor() {
        return containsTopBar(currentScreen) ? topBarColor() : themeBackground();
    }

    private boolean containsTopBar(View view) {
        return findTopBar(view) != null;
    }

    private View findTopBar(View view) {
        if (view == null) return null;
        if ("valanium_top_bar".equals(view.getTag())) return view;
        if (!(view instanceof ViewGroup)) return null;
        ViewGroup group = (ViewGroup) view;
        for (int i = 0; i < group.getChildCount(); i++) {
            View found = findTopBar(group.getChildAt(i));
            if (found != null) return found;
        }
        return null;
    }

    private void updateSystemTopSurface() {
        int color = systemTopColor();
        getWindow().setStatusBarColor(color);
        if (statusBarPanel != null) statusBarPanel.setBackgroundColor(color);
    }

    /** Первый экран остаётся чисто клиентской композицией: логика регистрации не меняется. */
    private void configureEntryExperience() {
        // Width-based resource selection also adapts to split screen and tablet rotation.
        for (int id : new int[]{R.id.entry_content, R.id.recover_content}) {
            View content = findViewById(id);
            View parent = (View) content.getParent();
            parent.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, or, ob) -> {
                int available = view.getWidth() - view.getPaddingLeft() - view.getPaddingRight();
                int width = Math.min(dp(560), available);
                if (width > 0 && content.getLayoutParams().width != width) {
                    FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) content.getLayoutParams();
                    params.width = width; params.gravity = Gravity.CENTER_HORIZONTAL;
                    content.setLayoutParams(params);
                }
            });
        }
        Switch torOnly = findViewById(R.id.entry_tor_only);
        findViewById(R.id.entry_tor_row).setOnClickListener(v -> torOnly.setChecked(!torOnly.isChecked()));
        screenMigrate.setBackgroundResource(R.drawable.entry_surface);
        screenMigrate.setPadding(dp(24), dp(28), dp(24), dp(24));
    }

    /*
      Снимки экрана и список недавних приложений.

      FLAG_SECURE закрывает три дыры сразу: снимок экрана системой, превью окна
      в списке недавних (его рисует система и хранит на диске) и чтение экрана
      другими приложениями, у которых есть на это право. Для мессенджера это
      не мелочь: переписка расшифрована ровно на экране и больше нигде.

      Включено по умолчанию — в отличие от биометрии, которую навязывать нельзя,
      этот флаг ничего не требует от человека и мешает только ему самому, когда
      он захочет сделать снимок. Поэтому же он остаётся выключаемым: запрет,
      который нельзя снять, люди обходят фотографией другого телефона, и мы
      получаем неудобство без защиты.

      Настройка читается напрямую из SharedPreferences, а не из
      `appearancePreferences`: применяется она в onCreate, до того как поле
      будет заполнено.
    */
    private static final String SCREEN_PRIVACY_KEY = "screen_privacy";

    private boolean screenPrivacyEnabled() {
        return getSharedPreferences("appearance", MODE_PRIVATE)
                .getBoolean(SCREEN_PRIVACY_KEY, true);
    }

    private void applyScreenPrivacy(boolean enabled) {
        if (enabled) {
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        } else {
            getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    private void configurePreferences() {
        SharedPreferences preferences = getSharedPreferences("appearance", MODE_PRIVATE);
        appearancePreferences = preferences;
        // Migrate the former implicit Auto default once; keep an explicit Relay choice.
        if (!preferences.getBoolean("onion_default_v1", false)) {
            String previous = preferences.getString(TRANSPORT_KEY, "auto");
            SharedPreferences.Editor migration = preferences.edit().putBoolean("onion_default_v1", true);
            if ("auto".equals(previous)) migration.putString(TRANSPORT_KEY, "onion");
            migration.apply();
        }
        if ("multihop".equals(preferences.getString(TRANSPORT_KEY, "onion"))) {
            preferences.edit().putString(TRANSPORT_KEY, "basic").remove(HOP_KEY).apply();
            migratedMultiHop = true;
        }
        if (!preferences.getBoolean("friendly_visual_v1", false)) {
            SharedPreferences.Editor visual = preferences.edit();
            if (!preferences.contains("accent_color")
                    || preferences.getInt("accent_color", LEGACY_VIOLET) == LEGACY_VIOLET) {
                visual.putInt("accent_color", MESSENGER_BLUE);
            }
            if (!preferences.contains("dividers")) visual.putString("dividers", "soft");
            visual.putBoolean("friendly_visual_v1", true).apply();
        }
        int savedTextSize = preferences.contains("message_text_size")
                ? preferences.getInt("message_text_size", 14)
                : (preferences.getBoolean("large_text", false) ? 18 : 14);
        int savedWidth = preferences.getInt("message_width", 76);
        messageTextSize.setProgress(Math.max(0, Math.min(8, savedTextSize - 12)));
        messageWidth.setProgress(Math.max(0, Math.min(34, savedWidth - 58)));
        interfaceScale.setProgress(Math.max(0, Math.min(30, preferences.getInt("interface_scale", 100) - 85)));
        compactMessages.setChecked(preferences.getBoolean("compact_messages", false));
        messageTextSize.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                preferences.edit().putInt("message_text_size", progress + 12).apply();
                applyPreferencePreview();
                // Превью обновляется на каждом шаге; историю перечитываем один раз
                // после отпускания ползунка, чтобы не засыпать ядро командами.
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) { reloadHistory(); }
        });
        messageWidth.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                preferences.edit().putInt("message_width", progress + 58).apply();
                applyPreferencePreview();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) { reloadHistory(); }
        });
        compactMessages.setOnCheckedChangeListener((button, checked) -> {
            preferences.edit().putBoolean("compact_messages", checked).apply();
            applyPreferencePreview();
            reloadHistory();
        });
        interfaceScale.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                preferences.edit().putInt("interface_scale", progress + 85).apply();
                interfaceScaleValue.setText((progress + 85) + "%");
                applyInterfaceScale(findViewById(R.id.app_root), (progress + 85) / 100f);
                applyPreferencePreview();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) { reloadHistory(); }
        });
        findViewById(R.id.accent_white).setOnClickListener(v -> setAccent(Color.rgb(244,244,244)));
        findViewById(R.id.accent_blue).setOnClickListener(v -> setAccent(MESSENGER_BLUE));
        findViewById(R.id.accent_violet).setOnClickListener(v -> setAccent(FRIENDLY_VIOLET));
        findViewById(R.id.accent_green).setOnClickListener(v -> setAccent(Color.rgb(103,212,163)));
        findViewById(R.id.accent_coral).setOnClickListener(v -> setAccent(Color.rgb(237,134,116)));
        findViewById(R.id.dividers_full).setOnClickListener(v -> setDividers("full"));
        findViewById(R.id.dividers_soft).setOnClickListener(v -> setDividers("soft"));
        findViewById(R.id.dividers_none).setOnClickListener(v -> setDividers("none"));
        cornerRadius.setProgress(Math.max(0, Math.min(16, preferences.getInt("corner_radius", 16) - 8)));
        bubbleRadius.setProgress(Math.max(0, Math.min(22, preferences.getInt("bubble_radius", 24) - 6)));
        squareAvatars.setChecked(preferences.getBoolean("square_avatars", false));
        // Имя id не случайно отличается от ключа настройки: `screen_privacy`
        // уже занят экраном приватности, и findViewById возвращал по нему
        // ScrollView. Приложение падало на старте — см. Switch ниже.
        Switch screenPrivacy = findViewById(R.id.hide_from_screenshots);
        screenPrivacy.setChecked(preferences.getBoolean(SCREEN_PRIVACY_KEY, true));

        cornerRadius.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                preferences.edit().putInt("corner_radius", progress + 8).apply();
                applyPreferencePreview();
                applyDividers();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        bubbleRadius.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                preferences.edit().putInt("bubble_radius", progress + 6).apply();
                applyPreferencePreview();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) { reloadHistory(); }
        });
        screenPrivacy.setOnCheckedChangeListener((button, checked) -> {
            if (!checked && button.isPressed()) {
                // Сначала возвращаем безопасное положение переключателя. После
                // подтверждения setChecked(false) придёт без физического тапа
                // и применит выбор без повторного диалога.
                button.setChecked(true);
                new AlertDialog.Builder(this)
                        .setTitle(R.string.screen_privacy_disable_title)
                        .setMessage(R.string.screen_privacy_disable_message)
                        .setPositiveButton(R.string.screen_privacy_disable_action,
                                (dialog, which) -> button.setChecked(false))
                        .setNegativeButton(R.string.cancel, null)
                        .show();
                return;
            }
            preferences.edit().putBoolean(SCREEN_PRIVACY_KEY, checked).apply();
            applyScreenPrivacy(checked);
        });
        squareAvatars.setOnCheckedChangeListener((button, checked) -> {
            preferences.edit().putBoolean("square_avatars", checked).apply();
            renderPeers();
            if (currentPeer != null) updateConversationHeader(currentPeer);
        });

        findViewById(R.id.theme_dark).setOnClickListener(v -> setTheme("dark"));
        findViewById(R.id.theme_black).setOnClickListener(v -> setTheme("black"));
        findViewById(R.id.theme_light).setOnClickListener(v -> setTheme("light"));
        findViewById(R.id.settings_reset).setOnClickListener(v -> resetAppearance());
        wireWallpaper();

        applyInterfaceScale(findViewById(R.id.app_root), (interfaceScale.getProgress() + 85) / 100f);
        applyTheme();
        applyDividers();
        applyAccent();
        applyPreferencePreview();
        applyWallpaper();
        installPressFeedback(findViewById(R.id.app_root));
        android.widget.AbsListView.OnScrollListener blurInvalidator =
                new android.widget.AbsListView.OnScrollListener() {
                    @Override public void onScrollStateChanged(android.widget.AbsListView view, int state) {}
                    @Override public void onScroll(android.widget.AbsListView view, int first,
                            int visible, int total) {
                        if (tabBar != null) tabBar.onSourceScrolled();
                    }
                };
        contactList.setOnScrollListener(blurInvalidator);
        requestList.setOnScrollListener(blurInvalidator);
        // Settings/profile use nested ScrollViews rather than ListViews.
        // Refresh the glass backdrop when any of them moves as well.
        findViewById(R.id.app_root).getViewTreeObserver().addOnScrollChangedListener(() -> {
            if (tabBar != null && tabBar.getVisibility() == View.VISIBLE) tabBar.onSourceScrolled();
        });

        // Догрузка старого — по приближении к верху, а не по достижению.
        messagesList.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(android.widget.AbsListView view, int state) {}

            @Override public void onScroll(android.widget.AbsListView view, int first,
                    int visible, int total) {
                updateScrollToBottom(first, visible, total);
                scheduleVisibleReads();
                if (!messagePagingEnabled || currentPeer == null || first > 3) return;
                String conversation = conversations.get(currentPeer);
                if (conversation != null) loadOlder(conversation);
            }
        });
    }

    private boolean debuggable() {
        return (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    /** Debug-only: `am start --es dev_server ws://127.0.0.1:8787/ws` points QA builds at a local server. */
    private void rememberDebugServer() {
        if (!debuggable() || getIntent() == null) return;
        String url = getIntent().getStringExtra("dev_server");
        if (url == null) return;
        getSharedPreferences("appearance", MODE_PRIVATE).edit().putString("dev_server", url).apply();
    }

    private String serverUrl() {
        SharedPreferences preferences = appearancePreferences == null
                ? getSharedPreferences("appearance", MODE_PRIVATE) : appearancePreferences;
        if (debuggable()) {
            String dev = preferences.getString("dev_server", "");
            if (!dev.isEmpty()) return dev;
        }
        return routeUrl(preferences.getString(TRANSPORT_KEY, "onion"));
    }

    static String routeUrl(String mode) {
        if ("multihop".equals(mode)) return SERVER_BASIC_URL;
        if ("onion".equals(mode)) return SERVER_ONION_URL;
        if ("basic".equals(mode)) return SERVER_BASIC_URL;
        return SERVER_AUTO_URL;
    }

    private void connectSelectedRoute() {
        if (debuggable() && !appearancePreferences.getString("dev_server", "").isEmpty()) {
            submit(Commands.connect(serverUrl()));
            return;
        }
        if ("onion".equals(appearancePreferences.getString(TRANSPORT_KEY, "onion"))) {
            prewarmTor();
        } else {
            submit(Commands.connect(serverUrl()));
        }
    }

    private void configureTransport() {
        RoutingView routes = findViewById(R.id.transport_mode);
        routes.attachPath(findViewById(R.id.route_path));
        routes.setMode(appearancePreferences.getString(TRANSPORT_KEY, "onion"));
        routes.setOnModeChangedListener(mode -> {
            if (mode.equals(appearancePreferences.getString(TRANSPORT_KEY, "onion"))) return;
            appearancePreferences.edit().putString(TRANSPORT_KEY, mode).apply();
            showHopCard();
            renderConnectionOverview();
            // Выбрали Onion — начинаем строить цепь немедленно, параллельно с
            // попыткой подключиться. Иначе первая попытка упрётся в неготовый Tor.
            if (!myDeviceHex.isEmpty()) {
                submit(Commands.disconnect());
                setStatus(getString(R.string.transport_switching));
                ui.postDelayed(this::connectSelectedRoute, 250);
            } else if ("onion".equals(mode)) {
                prewarmTor();
            }
        });
        configureHopPicker();
        prewarmTor();
    }

    private void renderTorCircuit() {
        TextView state = findViewById(R.id.tor_circuit_state);
        LinearLayout host = findViewById(R.id.tor_circuit_nodes);
        host.removeAllViews();
        if (!"onion".equals(appearancePreferences.getString(TRANSPORT_KEY, "onion"))) {
            state.setText(R.string.tor_circuit_unused);
            host.addView(torCircuitNode("—", getString(R.string.transport_onion_title),
                    getString(R.string.tor_node_waiting_detail)));
            return;
        }
        try {
            String raw = Core.torCircuit();
            if (raw == null || "null".equals(raw)) {
                state.setText(R.string.tor_circuit_waiting);
                host.addView(torCircuitNode("…", getString(R.string.tor_node_device),
                        getString(R.string.tor_node_waiting_detail)));
                return;
            }
            JSONObject circuit = new JSONObject(raw);
            JSONArray hops = circuit.optJSONArray("hops");
            state.setText(circuit.optBoolean("active")
                    ? R.string.tor_circuit_active : R.string.tor_circuit_inactive);
            host.addView(torCircuitNode("0", getString(R.string.tor_node_device), Build.MODEL));
            if (hops != null) for (int i = 0; i < Math.min(8, hops.length()); i++) {
                addTorConnector(host);
                host.addView(torCircuitNode(String.valueOf(i + 1),
                        i == 0 ? getString(R.string.tor_node_guard)
                                : getString(R.string.tor_node_relay, i + 1),
                        getString(R.string.node_address_hidden)));
            }
            addTorConnector(host);
            host.addView(torCircuitNode(String.valueOf((hops == null ? 0 : Math.min(8, hops.length())) + 1),
                    getString(R.string.tor_node_destination),
                    getString(R.string.node_address_hidden)));
        } catch (Throwable error) {
            state.setText(R.string.tor_circuit_unavailable);
            host.addView(torCircuitNode("!", getString(R.string.tor_node_device),
                    getString(R.string.tor_node_waiting_detail)));
        }
    }

    private View torCircuitNode(String marker, String titleText, String detailText) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView badge = new TextView(this);
        badge.setText(marker);
        badge.setGravity(Gravity.CENTER);
        badge.setTextColor(Color.WHITE);
        badge.setTextSize(12);
        GradientDrawable badgeBackground = new GradientDrawable();
        badgeBackground.setShape(GradientDrawable.OVAL);
        badgeBackground.setColor(Color.argb(44, Color.red(accentColor()),
                Color.green(accentColor()), Color.blue(accentColor())));
        badgeBackground.setStroke(dp(1), accentColor());
        badge.setBackground(badgeBackground);
        row.addView(badge, new LinearLayout.LayoutParams(dp(34), dp(34)));

        LinearLayout copy = new LinearLayout(this);
        copy.setOrientation(LinearLayout.VERTICAL);
        copy.setPadding(dp(12), dp(10), dp(12), dp(10));
        copy.setBackgroundResource(R.drawable.panel_glass);
        LinearLayout.LayoutParams copyParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
        copyParams.leftMargin = dp(10);
        row.addView(copy, copyParams);

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(themeText());
        title.setTextSize(13);
        copy.addView(title);
        TextView detail = new TextView(this);
        detail.setText(detailText);
        detail.setTextColor(mutedText());
        detail.setTextSize(10.5f);
        detail.setTypeface(android.graphics.Typeface.MONOSPACE);
        detail.setTextIsSelectable(true);
        LinearLayout.LayoutParams detailParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        detailParams.topMargin = dp(3);
        copy.addView(detail, detailParams);
        row.setContentDescription(titleText + ". " + detailText);
        return row;
    }

    private void addTorConnector(LinearLayout host) {
        View connector = new View(this);
        connector.setBackgroundColor(Color.argb(110, Color.red(accentColor()),
                Color.green(accentColor()), Color.blue(accentColor())));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(2), dp(14));
        params.leftMargin = dp(16);
        host.addView(connector, params);
    }

    /** Показывает роли маршрута, не раскрывая публично адреса инфраструктуры. */
    private void renderConnectionOverview() {
        TextView state = findViewById(R.id.connection_state);
        if (state == null || appearancePreferences == null) return;
        String mode = appearancePreferences.getString(TRANSPORT_KEY, "onion");
        ((RoutingView) findViewById(R.id.transport_mode)).setMode(mode);
        String route;
        String privacy;
        if ("basic".equals(mode)) {
            route = getString(R.string.transport_basic_title);
            privacy = getString(R.string.route_basic_privacy);
        } else if ("multihop".equals(mode)) {
            String hop = appearancePreferences.getString(HOP_KEY, "");
            int index = -1;
            for (int i = 0; i < HOP_NODES.length; i++) if (HOP_NODES[i].equals(hop)) index = i;
            route = index < 0 ? getString(R.string.route_multihop_auto_summary)
                    : getString(R.string.route_multihop_node_summary,
                            Character.toUpperCase(hop.charAt(0)) + hop.substring(1));
            privacy = getString(R.string.route_multihop_privacy);
        } else if ("onion".equals(mode)) {
            route = getString(R.string.transport_onion_title);
            privacy = getString(R.string.route_onion_privacy);
        } else {
            route = getString(R.string.transport_auto_title);
            privacy = getString(R.string.route_auto_privacy);
        }
        state.setText(statusText.isEmpty() ? getString(R.string.status_connecting) : statusText);
        ((TextView) findViewById(R.id.connection_route_summary)).setText(
                getString(R.string.connection_device_route, Build.MODEL, route));
        ((TextView) findViewById(R.id.connection_route_privacy)).setText(privacy);
        ((TextView) findViewById(R.id.connection_destination)).setText(
                R.string.connection_addresses_hidden);
        StringBuilder infrastructure = new StringBuilder(getString(R.string.infrastructure_relay, "hop1"));
        infrastructure.append('\n').append(getString(R.string.infrastructure_relay, "hop3"));
        infrastructure.append('\n').append(getString(R.string.infrastructure_main));
        ((TextView) findViewById(R.id.connection_nodes)).setText(infrastructure);
        View dot = findViewById(R.id.connection_status_dot);
        int color = getString(R.string.status_online).equals(statusText)
                ? getColor(R.color.valanium_green)
                : getString(R.string.status_reconnecting).equals(statusText)
                        ? getColor(R.color.valanium_danger) : Color.rgb(224, 178, 92);
        dot.setBackgroundTintList(ColorStateList.valueOf(color));
    }

    /** Строится ли цепь прямо сейчас. Второй запуск не нужен и вреден. */
    private volatile boolean torWarming;

    /**
     * Фоновый прогрев цепи Tor.
     *
     * Замерено: первая цепь строится около минуты, последующие — секунды. Если
     * начинать это по нажатию, человек минуту смотрит в неработающее
     * приложение, а минута молчания читается как поломка.
     *
     * Греем только при выбранном Onion. Держать Tor поднятым на обычных
     * маршрутах значило бы тратить батарею и трафик на то, чем человек не
     * пользуется, и оставлять след там, где его не просили; Auto держит Tor
     * запасным вариантом, а не основным.
     *
     * Неудача молчит: человек не просил этого прямо сейчас, а попытка
     * подключиться через Onion скажет прямо.
     */
    private void prewarmTor() {
        if (torWarming) return;
        if (!"onion".equals(appearancePreferences.getString(TRANSPORT_KEY, "onion"))) return;
        torWarming = true;
        // Состояние Tor — рядом с базой, а не в общем кэше: среди него
        // guards.json, то есть список входных узлов этого человека.
        File dir = new File(getFilesDir(), "tor");
        // Говорим вслух: минута молчания читается как зависшее приложение, и
        // человек уходит раньше, чем оно заработает.
        runOnUiThread(() -> setStatus(getString(R.string.tor_building)));
        new Thread(() -> {
            String socks = "";
            try {
                socks = Core.startTor(dir.getAbsolutePath());
            } catch (Throwable ignored) {
                // Ниже это неотличимо от пустого ответа, и отличать незачем:
                // снаружи всё выглядит как «Tor недоступен».
            }
            final boolean ready = socks != null && !socks.isEmpty();
            torWarming = false;
            runOnUiThread(() -> {
                if (!"onion".equals(appearancePreferences.getString(TRANSPORT_KEY, "onion"))) return;
                if (ready && !myDeviceHex.isEmpty() && foregroundAuthorized) {
                    submit(Commands.connect(SERVER_ONION_URL));
                }
                if (!getString(R.string.status_online).equals(statusText)) {
                    setStatus(getString(ready ? R.string.tor_ready : R.string.tor_failed));
                }
            });
        }, "valanium-tor").start();
    }

    private void configureHopPicker() {
        int[] ids = { R.id.hop_auto, R.id.hop_alpha, R.id.hop_beta, R.id.hop_gamma };
        String[] values = { "", HOP_NODES[0], HOP_NODES[1], HOP_NODES[2] };
        for (int i = 0; i < ids.length; i++) {
            final String value = values[i];
            findViewById(ids[i]).setOnClickListener(v -> chooseHop(value));
        }
        showHopCard();
    }

    /**
     * Выбор второго узла виден только в Multi-hop.
     *
     * В остальных режимах второго узла нет вовсе, и показывать переключатель
     * значило бы обещать настройку, которая ни на что не влияет.
     */
    private void showHopCard() {
        View card = findViewById(R.id.hop_card);
        if (card == null) return;
        boolean multihop = "multihop".equals(appearancePreferences.getString(TRANSPORT_KEY, "onion"));
        card.setVisibility(multihop ? View.VISIBLE : View.GONE);
        if (multihop) markChosenHop();
    }

    private void markChosenHop() {
        String hop = appearancePreferences.getString(HOP_KEY, "");
        int[] ids = { R.id.hop_auto, R.id.hop_alpha, R.id.hop_beta, R.id.hop_gamma };
        String[] values = { "", HOP_NODES[0], HOP_NODES[1], HOP_NODES[2] };
        for (int i = 0; i < ids.length; i++) {
            findViewById(ids[i]).setAlpha(values[i].equals(hop) ? 1f : 0.55f);
        }
    }

    private void chooseHop(String node) {
        if (node.equals(appearancePreferences.getString(HOP_KEY, ""))) return;
        appearancePreferences.edit().putString(HOP_KEY, node).apply();
        markChosenHop();
        renderConnectionOverview();
        toast(node.isEmpty() ? getString(R.string.hop_switched_auto)
                : getString(R.string.hop_switched, node));
        if (myDeviceHex.isEmpty()) return;
        submit(Commands.disconnect());
        setStatus(getString(R.string.transport_switching));
        ui.postDelayed(this::connectSelectedRoute, 250);
    }

    // --- тема ------------------------------------------------------------------

    private String themeName() {
        return appearancePreferences == null ? "dark" : appearancePreferences.getString("theme", "dark");
    }

    private int themeButtonId() {
        switch (themeName()) {
            case "black": return R.id.theme_black;
            case "light": return R.id.theme_light;
            default: return R.id.theme_dark;
        }
    }

    private int themeBackground() {
        switch (themeName()) {
            case "black": return Color.rgb(0, 0, 0);
            case "light": return Color.WHITE;
            default: return Color.rgb(7, 7, 8);
        }
    }

    private GradientDrawable pill(int fill, int edge) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(999));
        if (edge != 0) shape.setStroke(1, edge);
        return shape;
    }

    private void styleMessenger() {
        boolean light = "light".equals(themeName());
        int surface = light ? 0xfff3f4f6 : 0xff141416;
        int line = light ? 0x14000000 : 0x26ffffff;
        tabBar.setBackground(pill(light ? 0xeefafafa : 0xd8121214, light ? 0x22000000 : 0x50ffffff));
        findViewById(R.id.open_settings).setBackground(pill(surface, line));
        findViewById(R.id.search_bar).setBackground(pill(surface, line));
        findViewById(R.id.peer_tools).setBackground(pill(surface, 0));
        findViewById(R.id.thread_divider).setBackgroundColor(line);
        findViewById(R.id.composer_row).setBackground(pill(
                light ? 0xfff6f7f9 : 0xff1a1a1e, line));
        recordingBar.setBackground(pill(light ? 0xfff6f7f9 : 0xff1a1a1e,line));
        recordingTime.setTextColor(themeText());
        ((ImageView)findViewById(R.id.recording_cancel)).setImageTintList(ColorStateList.valueOf(0xffec5263));
        ImageView finish = findViewById(R.id.recording_stop);
        finish.setBackground(pill(accentColor(),0));
        finish.setImageTintList(ColorStateList.valueOf(outgoingText()));
        if (recordingWave!=null) recordingWave.setColor(themeText());
        composer.setTextColor(themeText());
        composer.setHintTextColor(dimText());
        boolean composing = findViewById(R.id.send).getVisibility() == View.VISIBLE;
        styleComposer(composing);
        ((ImageView) findViewById(R.id.entry_route_icon)).setImageTintList(ColorStateList.valueOf(themeText()));
        newPeer.setTextColor(themeText());
        newPeer.setHintTextColor(dimText());
        findViewById(R.id.call_peer).setPadding(dp(13), dp(13), dp(13), dp(13));
        for (int id : new int[]{R.id.chat_logo, R.id.open_settings, R.id.open_chat,
                R.id.settings_back, R.id.profile_back, R.id.entry_logo,
                R.id.recover_back, R.id.security_back, R.id.privacy_back, R.id.privacy_section_back,
                R.id.connection_back, R.id.protection_back, R.id.appearance_back, R.id.chat_settings_back,
                R.id.data_back, R.id.admin_back,
                R.id.search_icon, R.id.chat_lock, R.id.chat_back, R.id.record_voice,
                R.id.call_peer, R.id.verify_peer, R.id.peer_lock, R.id.scroll_to_bottom}) {
            ImageView image = findViewById(id);
            image.setImageTintList(ColorStateList.valueOf(
                    id == R.id.search_icon || id == R.id.chat_lock || id == R.id.peer_lock ? dimText() : themeText()));
        }
    }

    private int themePanel() {
        switch (themeName()) {
            case "black": return Color.rgb(7, 7, 7);
            case "light": return Color.rgb(255, 255, 255);
            default: return Color.rgb(23, 23, 27);
        }
    }

    /** Фон входящего пузыря: он не акцентный и обязан читаться на фоне панели. */
    private int themeIncomingBubble() {
        switch (themeName()) {
            case "black": return Color.rgb(16, 16, 16);
            case "light": return Color.rgb(242, 242, 244);
            default: return Color.rgb(31, 31, 35);
        }
    }

    private int mutedText() {
        return "light".equals(themeName()) ? Color.rgb(82, 84, 94) : getColor(R.color.valanium_muted);
    }

    private int dimText() {
        return "light".equals(themeName()) ? Color.rgb(103, 105, 114) : getColor(R.color.valanium_dim);
    }

    private int themeText() {
        return "light".equals(themeName()) ? Color.rgb(16, 16, 16) : Color.rgb(245, 245, 243);
    }

    private void setTheme(String name) {
        appearancePreferences.edit().putString("theme", name).apply();
        applyTheme();
        renderWallpaperGrid();
        applyDividers();
        applyAccent();
        reloadHistory();
    }

    private void applyTheme() {
        super.setTheme("light".equals(themeName())?R.style.Valanium_Theme_Light:R.style.Valanium_Theme);
        int background = themeBackground();
        View root = findViewById(R.id.app_root);
        root.setBackgroundColor(background);
        // Верхняя панель начинается сразу под системными значками; одинаковый
        // цвет убирает видимый шов и превращает их в одну полноширинную шапку.
        updateSystemTopSurface();
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        boolean lightBars = "light".equals(themeName());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.view.WindowInsetsController controller =
                    getWindow().getInsetsController();
            if (controller != null) {
                int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(lightBars ? mask : 0, mask);
            }
        } else {
            View decor = getWindow().getDecorView();
            int flags = decor.getSystemUiVisibility()
                    & ~(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
            if (lightBars) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            decor.setSystemUiVisibility(flags);
        }
        ThemeSurfaces.apply(root, accentColor(), "light".equals(themeName()));
        applyThemeText(findViewById(R.id.app_root));
        layoutTopBars();
    }

    /**
     * Перекрашивает основной текст под тему.
     *
     * Трогаются только надписи, которые в тёмной теме были белыми: приглушённые
     * и мелкие подписи читаются на обоих фонах, и их перекраска убила бы
     * иерархию. Исходный цвет запоминается тегом — иначе после первого же
     * переключения отличить «был белым» от «стал чёрным» было бы нечем.
     */
    private void applyThemeText(View view) {
        // Message bubbles and their previews pick colours from the bubble itself.
        if (Boolean.TRUE.equals(view.getTag(R.id.self_colored_tag))
                || view == profileAvatar || view == peerAvatar || view.getId() == R.id.nav_unread) return;
        if (view instanceof TextView) {
            TextView label = (TextView) view;
            Object stored = label.getTag(R.id.base_text_color_tag);
            int original;
            if (stored instanceof Integer) {
                original = (Integer) stored;
            } else {
                original = label.getCurrentTextColor();
                label.setTag(R.id.base_text_color_tag, original);
            }
            if (original == Color.rgb(245, 245, 243) || original == Color.WHITE || original == getColor(R.color.valanium_white)) {
                label.setTextColor(themeText());
            }
            if (original == getColor(R.color.valanium_dim) || original == getColor(R.color.valanium_muted)) {
                label.setTextColor("light".equals(themeName()) ? Color.rgb(91, 83, 105) : original);
            }
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) applyThemeText(group.getChildAt(i));
        }
    }

    private void resetAppearance() {
        // Reset visual choices only; transport and security are separate settings.
        SharedPreferences.Editor reset = appearancePreferences.edit();
        for (String key : new String[]{"theme", "accent_color", "message_text_size", "large_text",
                "message_width", "interface_scale", "corner_radius", "bubble_radius",
                "compact_messages", "square_avatars", "wallpaper", "wallpaper_intensity", "dividers"}) {
            reset.remove(key);
        }
        reset.apply();
        messageTextSize.setProgress(2);
        messageWidth.setProgress(18);
        interfaceScale.setProgress(15);
        cornerRadius.setProgress(8);
        bubbleRadius.setProgress(18);
        compactMessages.setChecked(false);
        squareAvatars.setChecked(false);
        applyInterfaceScale(findViewById(R.id.app_root), 1f);
        applyTheme();
        applyAccent();
        applyDividers();
        applyPreferencePreview();
        applyWallpaper();
        renderPeers();
        reloadHistory();
        toast(getString(R.string.settings_reset_done));
    }

    // --- обои переписки ----------------------------------------------------------

    /**
     * Узоры обоев.
     *
     * Рисуются на устройстве цветом темы, а не картинками: файл обоев пришлось
     * бы где-то хранить и как-то переносить, а узор из двух градиентов весит
     * ноль и меняет цвет вместе с акцентом.
     */
    private static final String[][] WALLPAPERS = {
            {"none", "wallpaper_none"},
            {"aurora", "wallpaper_aurora"},
            {"mesh", "wallpaper_mesh"},
            {"grid", "wallpaper_grid"},
            {"dots", "wallpaper_dots"},
            {"rays", "wallpaper_rays"},
    };

    private String wallpaperName() {
        return appearancePreferences == null ? "none"
                : appearancePreferences.getString("wallpaper", "none");
    }

    private int wallpaperIntensity() {
        return appearancePreferences == null ? 45
                : appearancePreferences.getInt("wallpaper_intensity", 45);
    }

    private void wireWallpaper() {
        LinearLayout grid=findViewById(R.id.wallpaper_grid);
        LinearLayout actions=new LinearLayout(this);actions.setOrientation(LinearLayout.HORIZONTAL);
        customWallpaperSelect=new Button(this,null,0,R.style.Valanium_Button_Dark_Small);customWallpaperSelect.setText(I18n.t("Свое фото"));
        customWallpaperSelect.setOnClickListener(v->{
            if(customWallpaperBitmap==null){chooseSystemImage(WALLPAPER_PICK_REQUEST);return;}
            appearancePreferences.edit().putString("wallpaper","custom").apply();applyWallpaper();
        });
        Button upload=new Button(this,null,0,R.style.Valanium_Button_Dark_Small);upload.setText(I18n.t("Загрузить фото"));
        upload.setOnClickListener(v->chooseSystemImage(WALLPAPER_PICK_REQUEST));
        customWallpaperRemove=new Button(this,null,0,R.style.Valanium_Button_Dark_Small);customWallpaperRemove.setText(I18n.t("Удалить фото"));
        customWallpaperRemove.setOnClickListener(v->{
            if(customWallpaperFile().exists()&&!customWallpaperFile().delete()){toast(I18n.t("Не удалось загрузить обои"));return;}
            customWallpaperBitmap=null;
            if("custom".equals(wallpaperName()))appearancePreferences.edit().putString("wallpaper","none").apply();
            applyWallpaper();
        });
        Button[] wallpaperButtons={customWallpaperSelect,upload,customWallpaperRemove};
        for(int i=0;i<wallpaperButtons.length;i++){
            Button button=wallpaperButtons[i];
            button.setTextSize(12);button.setAllCaps(false);button.setPadding(dp(6),dp(2),dp(6),dp(2));
            LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(0,dp(44),1);
            if(i>0)params.setMarginStart(dp(6));
            actions.addView(button,params);
        }
        LinearLayout.LayoutParams actionsParams=new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,LinearLayout.LayoutParams.WRAP_CONTENT);
        actionsParams.topMargin=dp(10);actions.setLayoutParams(actionsParams);
        LinearLayout parent=(LinearLayout)grid.getParent();parent.addView(actions,parent.indexOfChild(grid)+1);
        if(customWallpaperFile().isFile())new Thread(()->{
            Bitmap image=BitmapFactory.decodeFile(customWallpaperFile().getAbsolutePath());
            runOnUiThread(()->{customWallpaperBitmap=image;applyWallpaper();});
        },"valanium-wallpaper-load").start();
        SeekBar intensity = findViewById(R.id.wallpaper_intensity);
        intensity.setProgress(wallpaperIntensity());
        intensity.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                appearancePreferences.edit().putInt("wallpaper_intensity", progress).apply();
                ((TextView) findViewById(R.id.wallpaper_intensity_value)).setText(progress + "%");
                applyWallpaper();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {}
        });
        ((TextView) findViewById(R.id.wallpaper_intensity_value))
                .setText(wallpaperIntensity() + "%");
        renderWallpaperGrid();
    }

    /** Образцы обоев: выбор глазами, а не по названию. */
    private void renderWallpaperGrid() {
        LinearLayout host = findViewById(R.id.wallpaper_grid);
        if (host == null) return;
        host.removeAllViews();
        String current = wallpaperName();
        for (String[] spec : WALLPAPERS) {
            final String key = spec[0];
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams cellParams = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (host.getChildCount() > 0) cellParams.leftMargin = dp(6);
            cell.setLayoutParams(cellParams);

            View sample = new View(this);
            sample.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(40)));
            GradientDrawable frame = new GradientDrawable();
            frame.setColor(themeBackground());
            frame.setCornerRadius(dp(9));
            frame.setStroke(dp(key.equals(current) ? 2 : 1),
                    key.equals(current) ? accentColor() : getColor(R.color.valanium_line));
            // Образцу нужен свой масштаб: пятно радиусом в экран внутри клетки
            // в палец шириной выглядит просто заливкой.
            Drawable pattern = wallpaperPattern(key, dp(64));
            sample.setBackground(pattern == null ? frame
                    : new LayerDrawable(new Drawable[]{frame, pattern}));
            sample.setClipToOutline(true);
            cell.addView(sample);

            TextView label = new TextView(this);
            label.setText(getString(getResources().getIdentifier(
                    spec[1], "string", getPackageName())));
            label.setTextColor(key.equals(current) ? themeText() : mutedText());
            label.setTextSize(9);
            label.setGravity(Gravity.CENTER);
            label.setPadding(0, dp(4), 0, 0);
            cell.addView(label);

            cell.setOnClickListener(v -> {
                appearancePreferences.edit().putString("wallpaper", key).apply();
                applyWallpaper();
            });
            host.addView(cell);
        }
    }

    /** Кладёт обои под ленту сообщений. */
    private void applyWallpaper() {
        android.widget.FrameLayout root=findViewById(R.id.app_root);
        if(chatWallpaperLayer==null&&root!=null){
            chatWallpaperLayer=new View(this);chatWallpaperLayer.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            root.addView(chatWallpaperLayer,0,new android.widget.FrameLayout.LayoutParams(-1,-1));
            chatWallpaperLayer.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
                v.setTranslationX(-l);v.setTranslationY(-t);
            });
            root.setClipToPadding(false);
            root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->layoutChatWallpaper());
        }
        View host = chatWallpaperLayer;
        View messages=findViewById(R.id.messages_scroll);
        if(messages!=null)messages.setBackground(null);
        View conversation=findViewById(R.id.screen_conversation);
        if(conversation!=null)conversation.setBackground(null);
        if (host != null) {
            Drawable pattern = wallpaperPattern(wallpaperName(),
                    getResources().getDisplayMetrics().widthPixels);
            if (pattern != null) {
                pattern.setAlpha(Math.round(wallpaperIntensity() * 255 / 100f));
            }
            host.setBackground(pattern);
            host.setVisibility(currentScreen==screenConversation?View.VISIBLE:View.GONE);
            root.post(this::layoutChatWallpaper);
        }
        renderWallpaperGrid();
        if(customWallpaperSelect!=null){
            customWallpaperSelect.setVisibility(customWallpaperBitmap==null?View.GONE:View.VISIBLE);
            customWallpaperSelect.setSelected("custom".equals(wallpaperName()));
            customWallpaperRemove.setVisibility(customWallpaperBitmap==null?View.GONE:View.VISIBLE);
        }
    }

    private void layoutChatWallpaper(){
        View root=findViewById(R.id.app_root);
        if(chatWallpaperLayer==null||root==null||root.getWidth()==0)return;
        ViewGroup.LayoutParams params=chatWallpaperLayer.getLayoutParams();
        if(params.width!=root.getWidth()||params.height!=root.getHeight()){
            params.width=root.getWidth();params.height=root.getHeight();chatWallpaperLayer.setLayoutParams(params);
        }
        chatWallpaperLayer.setTranslationX(-chatWallpaperLayer.getLeft());
        chatWallpaperLayer.setTranslationY(-chatWallpaperLayer.getTop());
    }

    private File customWallpaperFile(){return new File(getFilesDir(),"chat-wallpaper.jpg");}

    private void saveCustomWallpaper(Bitmap image) throws IOException {
        android.util.AtomicFile file=new android.util.AtomicFile(customWallpaperFile());
        java.io.FileOutputStream output=file.startWrite();
        try {
            if(!image.compress(Bitmap.CompressFormat.JPEG,85,output))throw new IOException("Wallpaper encoding failed");
            file.finishWrite(output);
        } catch(Exception error){file.failWrite(output);throw new IOException(error);}
        runOnUiThread(()->{
            customWallpaperBitmap=image;
            appearancePreferences.edit().putString("wallpaper","custom").apply();applyWallpaper();
        });
    }

    /**
     * Узор без учёта насыщенности; {@code null} — обоев нет.
     *
     * `base` — ширина, от которой считается размер пятен: у ленты это экран, у
     * образца в настройках — сама клетка.
     */
    private Drawable wallpaperPattern(String name, int base) {
        int accent = accentColor();
        switch (name) {
            case "custom":
                return customWallpaperBitmap==null?null:new AvatarDrawable(customWallpaperBitmap,0);
            case "aurora":
                return new LayerDrawable(new Drawable[]{
                        glow(accent, base, 0.12f, 0f, 0.40f, 1.5f),
                        glow(accent, base, 0.88f, 1f, 0.26f, 1.4f),
                        glow(accent, base, 1f, 0f, 0.18f, 1.5f),
                        glow(accent, base, 0f, 1f, 0.18f, 1.5f),
                });
            case "mesh":
                return new LayerDrawable(new Drawable[]{
                        glow(accent, base, 0.22f, 0.28f, 0.34f, 0.9f),
                        glow(accent, base, 0.78f, 0.72f, 0.24f, 0.85f),
                        glow(accent, base, 0.55f, 0.12f, 0.18f, 0.75f),
                        glow(accent, base, 0f, 1f, 0.14f, 1.6f),
                        glow(accent, base, 1f, 0f, 0.14f, 1.6f),
                });
            case "grid":
            case "dots":
            case "rays":
                return tile(accent, name);
            default:
                return null;
        }
    }

    /** Мягкое пятно света: круговой градиент от цвета темы в прозрачность. */
    private GradientDrawable glow(int accent, int base, float x, float y, float strength,
            float radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(GradientDrawable.RECTANGLE);
        shape.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        shape.setGradientCenter(x, y);
        shape.setGradientRadius(base * radius);
        shape.setColors(new int[]{
                Color.argb(Math.round(255 * strength), Color.red(accent), Color.green(accent),
                        Color.blue(accent)),
                Color.TRANSPARENT,
        });
        return shape;
    }

    /**
     * Повторяющийся узор.
     *
     * Клетка рисуется один раз и размножается системой — иначе на длинной ленте
     * пришлось бы держать картинку во весь экран.
     */
    private Drawable tile(int accent, String kind) {
        int step = dp("dots".equals(kind) ? 22 : "grid".equals(kind) ? 34 : 30);
        Bitmap bitmap = Bitmap.createBitmap(step, step, Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
        android.graphics.Paint paint = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.argb("dots".equals(kind) ? 86 : 56, Color.red(accent),
                Color.green(accent), Color.blue(accent)));

        if ("grid".equals(kind)) {
            paint.setStrokeWidth(dp(1));
            canvas.drawLine(0, 0, step, 0, paint);
            canvas.drawLine(0, 0, 0, step, paint);
        } else if ("dots".equals(kind)) {
            canvas.drawCircle(step / 2f, step / 2f, dp(1.4f), paint);
        } else {
            // Полосы наискось: клетка квадратная, поэтому узор сходится краями
            // сам, без подгонки.
            paint.setStrokeWidth(dp(8));
            canvas.drawLine(-step, step, step, -step, paint);
            canvas.drawLine(0, step * 2f, step * 2f, 0, paint);
        }
        BitmapDrawable drawable = new BitmapDrawable(getResources(), bitmap);
        drawable.setTileModeXY(android.graphics.Shader.TileMode.REPEAT,
                android.graphics.Shader.TileMode.REPEAT);
        return drawable;
    }

    private int cornerRadiusDp() {
        return cornerRadius == null ? 24 : cornerRadius.getProgress() + 8;
    }

    private int bubbleRadiusDp() {
        return bubbleRadius == null ? 24 : bubbleRadius.getProgress() + 6;
    }

    private void applyInterfaceScale(View view, float scale) {
        if (view instanceof TextView) {
            TextView text = (TextView) view;
            Object stored = text.getTag(R.id.base_text_size_tag);
            float base = stored instanceof Float ? (Float) stored : text.getTextSize() / getResources().getDisplayMetrics().scaledDensity;
            if (!(stored instanceof Float)) text.setTag(R.id.base_text_size_tag, base);
            text.setTextSize(base * scale);
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) applyInterfaceScale(group.getChildAt(i), scale);
        }
    }

    private int accentColor() {
        return appearancePreferences == null ? MESSENGER_BLUE
                : appearancePreferences.getInt("accent_color", MESSENGER_BLUE);
    }

    private void setAccent(int color) {
        appearancePreferences.edit().putInt("accent_color", color).apply();
        applyTheme();
        renderWallpaperGrid();
        applyDividers();
        applyAccent();
        applyPreferencePreview();
        renderPeers();
        reloadHistory();
    }

    private void applyAccent() {
        int accent = accentColor();
        ((RoutingView) findViewById(R.id.transport_mode)).setPalette(accentForLabel(), themeText(), mutedText());
        Switch privateRegistration = findViewById(R.id.entry_tor_only);
        privateRegistration.setThumbTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{accent, Color.LTGRAY}));
        privateRegistration.setTrackTintList(new ColorStateList(
                new int[][]{new int[]{android.R.attr.state_checked}, new int[]{}},
                new int[]{(accent & 0x00ffffff) | 0x66000000, Color.DKGRAY}));
        styleMessenger();
        if (currentScreen != null) updateTabBar(currentScreen);
        if (chatListAdapter != null) chatListAdapter.notifyDataSetChanged();
        if (requestListAdapter != null) requestListAdapter.notifyDataSetChanged();
        showList(requestList.getVisibility() == View.VISIBLE ? LIST_REQUESTS : LIST_CHATS);
        int text = outgoingText();
        for (int id : new int[]{R.id.migrate, R.id.entry_submit,
                R.id.recover_submit}) {
            Button button = findViewById(id);
            button.setBackgroundTintList(ColorStateList.valueOf(accent));
            button.setTextColor(text);
        }
        applyPreferencePreview();
        for (int id : new int[]{R.id.profile_edit, R.id.profile_share, R.id.privacy_maximize}) {
            Button button = findViewById(id);
            button.setBackgroundTintList(null);
            button.setBackground(pill((accent & 0x00ffffff) | 0x24000000, 0));
            button.setTextColor(accentForLabel());
        }
        Drawable copy = getDrawable(R.drawable.ic_copy).mutate();
        copy.setBounds(0, 0, dp(16), dp(16));
        copy.setTint(mutedText());
        profileChatCode.setCompoundDrawablesRelative(null, null, copy, null);
        android.widget.ImageButton upload = findViewById(R.id.avatar_upload);
        upload.setBackground(new android.graphics.drawable.InsetDrawable(pill(accent, themePanel()), dp(6)));
        upload.setPadding(dp(15), dp(15), dp(15), dp(15));
        upload.setImageTintList(ColorStateList.valueOf(text));
        messageTextSize.setProgressTintList(ColorStateList.valueOf(accent));
        messageWidth.setProgressTintList(ColorStateList.valueOf(accent));
        interfaceScale.setProgressTintList(ColorStateList.valueOf(accent));
        cornerRadius.setProgressTintList(ColorStateList.valueOf(accent));
        bubbleRadius.setProgressTintList(ColorStateList.valueOf(accent));
        // Сегменты подсвечены акцентом — их надо перекрасить вместе с ним.
        highlightSegment(themeButtonId(), R.id.theme_dark, R.id.theme_black, R.id.theme_light);
        String dividers = appearancePreferences.getString("dividers", "soft");
        highlightSegment("soft".equals(dividers) ? R.id.dividers_soft
                        : "none".equals(dividers) ? R.id.dividers_none : R.id.dividers_full,
                R.id.dividers_full, R.id.dividers_soft, R.id.dividers_none);
    }

    private void setDividers(String mode) {
        appearancePreferences.edit().putString("dividers", mode).apply();
        applyDividers();
        highlightSegment("soft".equals(mode) ? R.id.dividers_soft
                : "none".equals(mode) ? R.id.dividers_none : R.id.dividers_full,
                R.id.dividers_full, R.id.dividers_soft, R.id.dividers_none);
    }

    private int dividerColor() {
        String mode = appearancePreferences.getString("dividers", "soft");
        return "none".equals(mode) ? Color.TRANSPARENT
                : "soft".equals(mode) ? ("light".equals(themeName()) ? 0x10000000 : 0x1cffffff)
                : ("light".equals(themeName()) ? 0x50000000 : 0x52ffffff);
    }

    private void applyDividers() {
        applyPanelStyle(findViewById(R.id.app_root), dividerColor());
    }

    private void applyPanelStyle(View view, int line) {
        if (view == tabBar || view == screenChat || view == screenCalls
                || view == screenConversation) return;
        // Полоса записи красная по смыслу, а не по теме: перекрасить её общим
        // стилем панелей значило бы потерять единственный сигнал «идёт запись».
        // Панель — та, у которой фон нарисован фигурой. Строка настроек одета в
        // отклик на нажатие (RippleDrawable), и раньше она попадала под ту же
        // гребёнку: каждая строка получала рамку со скруглением и превращалась
        // в отдельную карточку, а отклик на нажатие пропадал.
        if (view.getClass() == View.class && view.getLayoutParams() != null
                && view.getLayoutParams().height == dp(1) && view.getBackground() instanceof android.graphics.drawable.ColorDrawable) {
            view.setBackgroundColor(line);
        }
        if (view instanceof LinearLayout && view.getBackground() instanceof GradientDrawable
                && !"valanium_top_bar".equals(view.getTag())) {
            GradientDrawable panel = new GradientDrawable();
            panel.setColor("light".equals(themeName()) ? 0xfff5f5f7 : themePanel());
            panel.setCornerRadius(dp(cornerRadiusDp()));
            panel.setStroke(1, line);
            if ("settings_group".equals(view.getTag())) view.setClipToOutline(true);
            view.setBackground(panel);
            view.setElevation(0f);
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) applyPanelStyle(group.getChildAt(i), line);
        }
    }

    private int messageTextSp() {
        return messageTextSize.getProgress() + 12;
    }

    private int messageWidthPercent() {
        return messageWidth.getProgress() + 58;
    }

    private void applyPreferencePreview() {
        int textSize = messageTextSp();
        int width = messageWidthPercent();
        messageTextValue.setText(textSize + " sp");
        messageWidthValue.setText(width + "%");
        float scale = (interfaceScale.getProgress() + 85) / 100f;
        settingsPreviewIn.setTextSize(textSize * scale);
        settingsPreviewOut.setTextSize(textSize * scale);
        int horizontal = compactMessages.isChecked() ? 9 : 12;
        int vertical = compactMessages.isChecked() ? 6 : 8;
        settingsPreviewIn.setPadding(dp(horizontal), dp(vertical), dp(horizontal), dp(vertical));
        settingsPreviewOut.setPadding(dp(horizontal), dp(vertical), dp(horizontal), dp(vertical));
        int maxWidth = Math.max(dp(180), getResources().getDisplayMetrics().widthPixels * width / 100 - dp(32));
        settingsPreviewIn.setMaxWidth(maxWidth);
        settingsPreviewOut.setMaxWidth(maxWidth);
        cornerRadiusValue.setText(cornerRadiusDp() + " dp");
        bubbleRadiusValue.setText(bubbleRadiusDp() + " dp");
        settingsPreviewIn.setBackground(bubbleBackground(false));
        settingsPreviewOut.setBackground(bubbleBackground(true));
        settingsPreviewIn.setTextColor(themeText());
        settingsPreviewOut.setTextColor(
                outgoingText());
    }

    private int outgoingText() {
        return Color.luminance(accentColor()) > .18 ? Color.rgb(12, 12, 14) : Color.WHITE;
    }

    private int outgoingMeta() {
        return outgoingText() == Color.WHITE ? 0xfaffffff : 0xd0000000;
    }

    private GradientDrawable bubbleBackground(boolean outgoing) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(outgoing ? accentColor() : themeIncomingBubble());
        background.setCornerRadius(dp(bubbleRadiusDp()));
        if (!outgoing && "full".equals(appearancePreferences.getString("dividers", "soft"))) {
            background.setStroke(1, dimText());
        }
        return background;
    }

    private void reloadHistory() {
        if (currentPeer == null) return;
        String conversation = conversations.get(currentPeer);
        if (TextUtils.isEmpty(conversation)) return;
        // Оформление сменилось: собранные пузыри устарели целиком. Без сброса
        // новый размер текста и скругления достались бы только новым сообщениям.
        pages.remove(conversation);
        messageListAdapter.submit(java.util.Collections.emptyList());
        loadOlder(conversation);
    }

    private void showCallPreview() {
        if(currentPeer==null||!currentPeer.matches("[a-f0-9]{64}")){toast(I18n.t("Откройте личный диалог для звонка"));return;}
        callUi.start(currentPeer);
    }

    private void chooseAvatar() {
        if (!profilesSupported) {
            toast(I18n.t("Сервер ещё не обновлён для аватаров"));
            return;
        }
        chooseSystemImage(AVATAR_PICK_REQUEST);
    }

    /** Аватар открывается как фото; пустой аватар остаётся быстрым входом в выбор. */
    private void showOwnAvatarOrChoose() {
        Profile own = profiles.get(myDeviceHex);
        if (own == null || own.avatarBase64.isEmpty()) {
            chooseAvatar();
            return;
        }
        showBase64Photo(own.avatarBase64);
    }

    private void showPeerAvatarOrCard(String device) {
        Profile profile = profiles.get(device);
        if (profile == null || profile.avatarBase64.isEmpty()) {
            showPeerCard(device);
            return;
        }
        showBase64Photo(profile.avatarBase64);
    }

    private void showBase64Photo(String base64) {
        try {
            byte[] bytes = Base64.decode(base64, Base64.NO_WRAP);
            Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bitmap == null) throw new IllegalArgumentException("image decode failed");
            new PhotoViewer(this, bitmap).show();
        } catch (RuntimeException error) {
            toast(I18n.t("Не удалось открыть изображение"));
        }
    }

    private void chooseSystemImage(int requestCode) {
        if(Build.VERSION.SDK_INT>=33){
            try{startActivityForResult(new Intent(android.provider.MediaStore.ACTION_PICK_IMAGES).setType("image/*"),requestCode);return;}
            catch(android.content.ActivityNotFoundException ignored){}
        }
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"),requestCode);
    }

    private void choosePhoto() {
        if (currentPeer == null) return;
        chooseSystemImage(PHOTO_PICK_REQUEST);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PairingUi.SCAN) { pairingUi.result(resultCode, data); return; }
        if(requestCode==AppUpdates.INSTALL_PERMISSION_REQUEST){
            if(appUpdates!=null && getPackageManager().canRequestPackageInstalls())appUpdates.install();
            return;
        }
        if (requestCode == VERIFICATION_IMAGE_REQUEST) {
            String peer = verificationImagePeer;
            verificationImagePeer = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null && peer != null) {
                readVerificationImage(peer, data.getData());
            }
            return;
        }
        if (requestCode == UNLOCK_REQUEST && afterUnlock != null) {
            Runnable resume = afterUnlock;
            afterUnlock = null;
            if (resultCode == RESULT_OK) resume.run();
            return;
        }
        if (requestCode == UNLOCK_REQUEST) {
            Integer wanted = pendingLock;
            pendingLock = null;
            if (resultCode != RESULT_OK) {
                // Отказались — ничего не меняем. При запуске остаёмся на
                // заставке с кнопкой: человек мог промахнуться, а не передумать.
                if (wanted != null) refreshAppLock();
                return;
            }
            if (wanted != null) {
                // Настройки: доводим до конца то, ради чего спрашивали.
                LocalSecretStore secrets = new LocalSecretStore(this);
                if (wanted == 0) {
                    releaseLock(secrets);
                } else {
                    setLockDelay(secrets, wanted);
                }
                refreshAppLock();
                return;
            }
            findViewById(R.id.boot_unlock).setVisibility(View.GONE);
            ((TextView) findViewById(R.id.boot_status)).setText(R.string.boot_status);
            if (warmCoreUnlock && ValaniumService.core().isOpen()) {
                warmCoreUnlock = false;
                authorizeForeground();
                return;
            }
            warmCoreUnlock = false;
            autoOpenDatabase();
            return;
        }
        if ((requestCode != AVATAR_PICK_REQUEST && requestCode != PHOTO_PICK_REQUEST && requestCode != WALLPAPER_PICK_REQUEST)
                || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        final boolean avatar = requestCode == AVATAR_PICK_REQUEST;
        // Декодирование — в фоне: большой снимок иначе подвешивает интерфейс.
        new Thread(() -> {
            try {
                BitmapFactory.Options options=new BitmapFactory.Options();options.inJustDecodeBounds=true;
                try(InputStream input=getContentResolver().openInputStream(data.getData())){BitmapFactory.decodeStream(input,null,options);}
                if(options.outWidth<=0||options.outHeight<=0)throw new IOException("Invalid image dimensions");
                options.inSampleSize=1;
                while(options.outWidth/options.inSampleSize>2048||options.outHeight/options.inSampleSize>2048)options.inSampleSize*=2;
                options.inJustDecodeBounds=false;
                Bitmap decoded;
                try(InputStream input=getContentResolver().openInputStream(data.getData())){decoded=BitmapFactory.decodeStream(input,null,options);}
                if(decoded==null)throw new IOException("image decode failed");
                android.graphics.Matrix orientation=new android.graphics.Matrix();
                try(InputStream input=getContentResolver().openInputStream(data.getData())){
                    int value=new android.media.ExifInterface(input).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION,1);
                    switch(value){case 2:orientation.setScale(-1,1);break;case 3:orientation.setRotate(180);break;case 4:orientation.setScale(1,-1);break;case 5:orientation.setRotate(90);orientation.postScale(-1,1);break;case 6:orientation.setRotate(90);break;case 7:orientation.setRotate(270);orientation.postScale(-1,1);break;case 8:orientation.setRotate(270);break;}
                }catch(IOException ignored){}
                final Bitmap source=Bitmap.createBitmap(decoded,0,0,decoded.getWidth(),decoded.getHeight(),orientation,true);
                if(source!=decoded)decoded.recycle();
                if(requestCode==WALLPAPER_PICK_REQUEST)saveCustomWallpaper(source);
                else runOnUiThread(() -> openEditor(source, avatar));
            } catch (Exception error) {
                runOnUiThread(() -> toast(I18n.t("Не удалось прочитать изображение")));
            }
        }, avatar ? "valanium-avatar" : "valanium-photo").start();
    }

    /**
     * Правка снимка перед отправкой.
     *
     * У аватара кадр заперт квадратом: он всё равно показывается в круге, и
     * обрезать его вслепую — значит промахиваться.
     */
    private void openEditor(Bitmap source, boolean avatar) {
        openEditor(source, avatar, currentPeer);
    }

    private void openEditor(Bitmap source, boolean avatar, String recipient) {
        int limit = avatar ? 80_000 : 700_000;
        new PhotoEditor(this, source, avatar ? 1f : 0f, limit, avatar?384:1600, (base64, width, height) -> {
            if (avatar) {
                avatarEditGeneration++;
                submit(Commands.profileSet("image/jpeg", base64));
                toast(I18n.t("Аватар загружается…"));
                return;
            }
            if (recipient == null) return;
            String body = encodeContent("image", logicalId(), null, base64);
            submit(Commands.send(recipient, body));
            if (recipient.equals(currentPeer)) addBubble(body, true);
        }).show();
    }

    // --- локальный ключ и автоматический вход ---------------------------------

    private void autoOpenDatabase() {
        if (databaseOpening) return;
        databaseOpening = true;
        new Thread(() -> {
            File db = databaseFile();
            LocalSecretStore secrets = new LocalSecretStore(this);
            try {
                String secret = secrets.load();
                if (secret == null && db.exists()) {
                    runOnUiThread(() -> { databaseOpening = false; show(screenMigrate); });
                    return;
                }
                if (secret == null) {
                    secret = LocalSecretStore.randomSecret();
                    secrets.save(secret);
                }
                boolean opened = ValaniumService.core().open(db.getAbsolutePath(), secret);
                runOnUiThread(() -> { databaseOpening = false; finishOpen(opened); });
            } catch (LocalSecretStore.PasswordRequired required) {
                runOnUiThread(() -> { databaseOpening = false; askForAppPassword(false); });
            } catch (android.security.keystore.UserNotAuthenticatedException locked) {
                // Замок включён, и система не отдала ключ: подтверждение
                // просрочено или его ещё не было. Это не ошибка — это ровно то,
                // ради чего замок включали.
                runOnUiThread(() -> { databaseOpening = false; askForUnlock(); });
            } catch (Throwable error) {
                runOnUiThread(() -> { databaseOpening = false; showStartupError(error); });
            }
        }, "valanium-auto-open").start();
    }

    // --- замок приложения ------------------------------------------------------

    /** Код ответа системного запроса подтверждения. */
    private static final int UNLOCK_REQUEST = 4711;

    /**
     * Что сделать, когда человек подтвердит, что это он.
     *
     * Подтверждение спрашивается в двух разных случаях, и путать их нельзя:
     * при запуске оно нужно, чтобы открыть базу, а в настройках — чтобы
     * перезавести ключ под новую задержку. Раньше здесь всегда открывалась
     * база, поэтому включение замка требовало двух попыток: первая только
     * спрашивала пароль, а сделать то, ради чего спрашивала, забывала.
     *
     * null — подтверждение для открытия базы. Иначе задержка в секундах,
     * 0 — снять замок.
     */
    private Integer pendingLock;

    /**
     * Просит систему подтвердить, что телефон в руках владельца.
     *
     * Своего окна ввода у нас нет и быть не должно: пароль устройства
     * приложению знать незачем, его проверяет система, а нам достаётся только
     * ответ «да» или «нет».
     */
    private void askForUnlock() {
        show(screenBoot);
        TextView status = findViewById(R.id.boot_status);
        status.setText(R.string.unlock_needed);
        View unlock = findViewById(R.id.boot_unlock);
        unlock.setVisibility(View.VISIBLE);
        unlock.setOnClickListener(v -> requestUnlock());
        requestUnlock();
    }

    private void requestUnlock() {
        android.app.KeyguardManager keyguard = getSystemService(android.app.KeyguardManager.class);
        if (keyguard == null) return;
        Intent confirm = keyguard.createConfirmDeviceCredentialIntent(
                getString(R.string.app_name), getString(R.string.unlock_prompt));
        if (confirm == null) {
            // Блокировку экрана сняли уже после включения замка. Ключ от этого
            // не восстановится — честнее сказать прямо, чем крутить заставку.
            showFatal(getString(R.string.app_lock_needs_credential));
            return;
        }
        startActivityForResult(confirm, UNLOCK_REQUEST);
    }

    /** Переключатель и выбор задержки в настройках. */
    private void wireAppLock() {
        findViewById(R.id.notification_content_mode).setOnClickListener(view -> {
            String[] labels = {getString(R.string.notification_content_hidden), getString(R.string.notification_content_sender),
                    getString(R.string.notification_content_text), getString(R.string.notification_content_both)};
            android.content.SharedPreferences preferences = getSharedPreferences("notification_privacy", MODE_PRIVATE);
            int current = preferences.getInt("content_mode", 0);
            if (current < 0 || current >= labels.length) current = 0;
            ActionSheet panel = newSheet(getString(R.string.notification_content_mode));
            panel.options(labels, current, which -> preferences.edit().putInt("content_mode", which).apply());
            panel.show();
        });
        LocalSecretStore secrets = new LocalSecretStore(this);
        Switch lock = findViewById(R.id.app_lock);
        View after = findViewById(R.id.app_lock_after);

        lock.setChecked(secrets.locked());
        after.setVisibility(secrets.locked() ? View.VISIBLE : View.GONE);

        markLockChoice(secrets.lockSeconds());

        lock.setOnCheckedChangeListener((button, checked) -> {
            if (checked && !secrets.deviceCredentialAvailable()) {
                // Включить нечем: ключ с требованием подтверждения на телефоне
                // без блокировки экрана не заводится вовсе.
                lock.setChecked(false);
                toast(getString(R.string.app_lock_needs_credential));
                return;
            }
            boolean done = checked ? setLockDelay(secrets, DEFAULT_LOCK_SECONDS)
                    : releaseLock(secrets);
            if (!done) {
                lock.setChecked(!checked);
                return;
            }
            after.setVisibility(checked ? View.VISIBLE : View.GONE);
            markLockChoice(secrets.lockSeconds());
        });

        View.OnClickListener pick = view -> {
            int seconds = view.getId() == R.id.app_lock_30s ? 30
                    : view.getId() == R.id.app_lock_1m ? 60 : 300;
            if (setLockDelay(secrets, seconds)) markLockChoice(seconds);
        };
        findViewById(R.id.app_lock_30s).setOnClickListener(pick);
        findViewById(R.id.app_lock_1m).setOnClickListener(pick);
        findViewById(R.id.app_lock_5m).setOnClickListener(pick);
        wireAppPassword();
    }

    // --- пароль приложения -----------------------------------------------------

    /** Settings action waiting for a system unlock (Keystore key needed to move the secret). */
    private Runnable afterUnlock;
    private AlertDialog appPasswordPrompt;
    private static final int MIN_APP_PASSWORD = 6;

    private void wireAppPassword() {
        findViewById(R.id.app_password_toggle).setOnClickListener(v -> {
            if (new LocalSecretStore(this).appPassword()) {
                passwordDialog(I18n.t("Отключить пароль приложения"), false, null, (current, ignored) ->
                        runSecretTask(() -> new LocalSecretStore(this).disableAppPassword(current),
                                I18n.t("Пароль приложения отключён")));
            } else {
                passwordDialog(I18n.t("Новый пароль приложения"), true, null, (password, ignored) -> enableAppPassword(password));
            }
        });
        findViewById(R.id.app_password_change).setOnClickListener(v ->
                passwordDialog(I18n.t("Текущий пароль"), false, null, (current, ignored) ->
                        passwordDialog(I18n.t("Новый пароль приложения"), true, null, (next, unused) ->
                                runSecretTask(() -> new LocalSecretStore(this).changeAppPassword(current, next),
                                        I18n.t("Пароль изменён")))));
        refreshAppPassword();
    }

    private void enableAppPassword(String password) {
        new Thread(() -> {
            try {
                new LocalSecretStore(this).enableAppPassword(password, DEFAULT_LOCK_SECONDS);
                runOnUiThread(() -> { refreshAppPassword(); toast(I18n.t("Пароль приложения установлен")); });
            } catch (android.security.keystore.UserNotAuthenticatedException expired) {
                // The system lock guards the secret: confirm once, then finish the move.
                runOnUiThread(() -> { afterUnlock = () -> enableAppPassword(password); requestUnlock(); });
            } catch (Exception failed) {
                runOnUiThread(() -> toast(I18n.t("Не удалось установить пароль приложения")));
            }
        }, "valanium-app-password").start();
    }

    private interface SecretTask { void run() throws Exception; }

    /** Argon2id takes a moment: never on the main thread. */
    private void runSecretTask(SecretTask task, String success) {
        new Thread(() -> {
            try {
                task.run();
                runOnUiThread(() -> { refreshAppPassword(); toast(success); });
            } catch (LocalSecretStore.WrongPassword wrong) {
                runOnUiThread(() -> toast(I18n.t("Неверный пароль")));
            } catch (Exception failed) {
                runOnUiThread(() -> toast(I18n.t("Не удалось изменить пароль приложения")));
            }
        }, "valanium-app-password").start();
    }

    private void refreshAppPassword() {
        boolean on = new LocalSecretStore(this).appPassword();
        ((Button) findViewById(R.id.app_password_toggle)).setText(on ? R.string.app_password_off : R.string.app_password_set);
        ((TextView) findViewById(R.id.app_password_state)).setText(on ? R.string.app_password_on : R.string.app_password_hint);
        findViewById(R.id.app_password_change).setVisibility(on ? View.VISIBLE : View.GONE);
        // One protection at a time: with the app password the Keystore no longer holds the secret.
        findViewById(R.id.app_lock).setEnabled(!on);
        if (on) findViewById(R.id.app_lock_after).setVisibility(View.GONE);
        refreshAppLock();
    }

    private interface PasswordResult { void accept(String password, String unused); }

    /** One field, or two to confirm a new password. The window is FLAG_SECURE. */
    private void passwordDialog(String title, boolean confirm, String error, PasswordResult result) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        EditText first = passwordField(I18n.t("Пароль"));
        box.addView(first);
        EditText second = confirm ? passwordField(I18n.t("Повторите пароль")) : null;
        if (second != null) box.addView(second);
        TextView message = new TextView(this);
        message.setTextColor(Color.rgb(237, 134, 116));
        message.setText(error == null ? "" : error);
        message.setPadding(0, dp(6), 0, 0);
        box.addView(message);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(title).setView(box)
                .setPositiveButton(I18n.t("Готово"), null).setNegativeButton(I18n.t("Отмена"), null).create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String value = first.getText().toString();
            if (confirm && value.length() < MIN_APP_PASSWORD) {
                message.setText(I18n.t("Не короче 6 символов"));
                return;
            }
            if (second != null && !value.equals(second.getText().toString())) {
                message.setText(I18n.t("Пароли не совпадают"));
                return;
            }
            first.setText("");
            if (second != null) second.setText("");
            dialog.dismiss();
            result.accept(value, null);
        }));
        dialog.show();
        if (dialog.getWindow() != null) dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
    }

    private EditText passwordField(String hint) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setSingleLine(true);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        field.setTextColor(themeText());
        field.setHintTextColor(dimText());
        return field;
    }

    /** Boot or return from background with the app password: nothing is shown until it opens. */
    private void askForAppPassword(boolean warm) {
        show(screenBoot);
        ((TextView) findViewById(R.id.boot_status)).setText(I18n.t("Введите пароль приложения"));
        View unlock = findViewById(R.id.boot_unlock);
        unlock.setVisibility(View.VISIBLE);
        unlock.setOnClickListener(v -> promptAppPassword(warm, null));
        promptAppPassword(warm, null);
    }

    private void promptAppPassword(boolean warm, String error) {
        if (appPasswordPrompt != null && appPasswordPrompt.isShowing()) return;
        EditText input = passwordField(I18n.t("Пароль приложения"));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(input);
        if (error != null) {
            TextView message = new TextView(this);
            message.setTextColor(Color.rgb(237, 134, 116));
            message.setText(error);
            message.setPadding(0, dp(6), 0, 0);
            box.addView(message);
        }
        appPasswordPrompt = new AlertDialog.Builder(this).setTitle(I18n.t("Valanium заблокирован"))
                .setView(box).setCancelable(false)
                .setPositiveButton(I18n.t("Открыть"), (d, w) -> {
                    String password = input.getText().toString();
                    input.setText("");
                    ((TextView) findViewById(R.id.boot_status)).setText(I18n.t("Проверяем пароль…"));
                    new Thread(() -> openWithAppPassword(password, warm), "valanium-app-password").start();
                }).create();
        appPasswordPrompt.show();
        if (appPasswordPrompt.getWindow() != null) {
            appPasswordPrompt.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    private void openWithAppPassword(String password, boolean warm) {
        try {
            String secret = new LocalSecretStore(this).loadWithPassword(password);
            if (warm && ValaniumService.core().isOpen()) {
                runOnUiThread(() -> { leaveAppPasswordScreen(); authorizeForeground(); });
                return;
            }
            boolean opened = ValaniumService.core().open(databaseFile().getAbsolutePath(), secret);
            runOnUiThread(() -> { leaveAppPasswordScreen(); finishOpen(opened); });
        } catch (LocalSecretStore.WrongPassword wrong) {
            runOnUiThread(() -> {
                ((TextView) findViewById(R.id.boot_status)).setText(I18n.t("Введите пароль приложения"));
                promptAppPassword(warm, I18n.t("Неверный пароль"));
            });
        }
    }

    private void leaveAppPasswordScreen() {
        findViewById(R.id.boot_unlock).setVisibility(View.GONE);
        ((TextView) findViewById(R.id.boot_status)).setText(R.string.boot_status);
    }

    /** Задержка по умолчанию при включении замка. */
    private static final int DEFAULT_LOCK_SECONDS = 30;

    /**
     * Перезаводит ключ под новую задержку.
     *
     * Секрет для этого нужно прочитать, а читается он тем самым ключом, который
     * система отдаёт только после подтверждения. Поэтому «подтверждение
     * просрочено» здесь — обычный ход событий, а не сбой: спрашиваем заново.
     */
    private boolean setLockDelay(LocalSecretStore secrets, int seconds) {
        try {
            secrets.enableLock(seconds);
            return true;
        } catch (android.security.keystore.UserNotAuthenticatedException expired) {
            // Ключ под задержкой выдаётся только после свежего подтверждения —
            // а свежим оно бывает лишь несколько десятков секунд. Спрашиваем и
            // возвращаемся сюда же: см. pendingLock.
            pendingLock = seconds;
            requestUnlock();
            return false;
        } catch (Throwable error) {
            toast(getString(R.string.app_lock_failed));
            return false;
        }
    }

    private boolean releaseLock(LocalSecretStore secrets) {
        try {
            secrets.disableLock();
            return true;
        } catch (android.security.keystore.UserNotAuthenticatedException expired) {
            pendingLock = 0;
            requestUnlock();
            return false;
        } catch (Throwable error) {
            toast(getString(R.string.app_lock_failed));
            return false;
        }
    }

    /** Приводит переключатель к тому, что на самом деле лежит в хранилище. */
    private void refreshAppLock() {
        LocalSecretStore secrets = new LocalSecretStore(this);
        Switch lock = findViewById(R.id.app_lock);
        if (lock == null) return;
        boolean locked = secrets.locked();
        if (lock.isChecked() != locked) {
            // Слушатель здесь не нужен: состояние уже изменено в хранилище,
            // и повторный заход только спросил бы пароль второй раз.
            lock.setOnCheckedChangeListener(null);
            lock.setChecked(locked);
            wireAppLock();
        }
        findViewById(R.id.app_lock_after).setVisibility(locked ? View.VISIBLE : View.GONE);
        markLockChoice(secrets.lockSeconds());
    }

    /** Показывает выбранную задержку: без этого три кнопки выглядят одинаково. */
    private void markLockChoice(int seconds) {
        int[] ids = { R.id.app_lock_30s, R.id.app_lock_1m, R.id.app_lock_5m };
        int[] values = { 30, 60, 300 };
        for (int i = 0; i < ids.length; i++) {
            findViewById(ids[i]).setAlpha(values[i] == seconds ? 1f : 0.45f);
        }
    }

    private void migrateLegacyDatabase() {
        String secret = migrationPassword.getText().toString();
        if (secret.isEmpty()) return;
        findViewById(R.id.migrate).setEnabled(false);

        new Thread(() -> {
            File db = databaseFile();
            boolean verified = ValaniumService.core()
                    .verifyDatabaseKey(db.getAbsolutePath(), secret);
            if (!verified) {
                runOnUiThread(() -> {
                    findViewById(R.id.migrate).setEnabled(true);
                    toast(getString(R.string.wrong_password));
                });
                return;
            }
            try {
                new LocalSecretStore(this).save(secret);
                boolean opened = ValaniumService.core().open(db.getAbsolutePath(), secret);
                runOnUiThread(() -> finishOpen(opened));
            } catch (Throwable error) {
                runOnUiThread(() -> showStartupError(error));
            }
        }, "valanium-migrate").start();
    }

    private void confirmResetLegacyDatabase() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.reset_database_title)
                .setMessage(R.string.reset_database_confirmation)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.reset_database_action,
                        (dialog, which) -> resetLegacyDatabase())
                .show();
    }

    private void resetLegacyDatabase() {
        findViewById(R.id.reset_legacy).setEnabled(false);
        new Thread(() -> {
            try {
                archiveLegacyDatabase();
                String secret = LocalSecretStore.randomSecret();
                new LocalSecretStore(this).save(secret);
                boolean opened = ValaniumService.core()
                        .open(databaseFile().getAbsolutePath(), secret);
                runOnUiThread(() -> finishOpen(opened));
            } catch (Throwable error) {
                runOnUiThread(() -> {
                    findViewById(R.id.reset_legacy).setEnabled(true);
                    showFatal(getString(R.string.reset_database_error));
                });
            }
        }, "valanium-reset").start();
    }

    private void archiveLegacyDatabase() throws IOException {
        File db = databaseFile();
        File backup = new File(getFilesDir(),
                "legacy-backups/" + System.currentTimeMillis());
        if (!backup.mkdirs() && !backup.isDirectory()) {
            throw new IOException("cannot create backup directory");
        }
        File[] files = {
                db,
                new File(db.getAbsolutePath() + "-wal"),
                new File(db.getAbsolutePath() + "-shm")
        };
        for (File source : files) {
            if (source.exists() && !source.renameTo(new File(backup, source.getName()))) {
                throw new IOException("cannot archive " + source.getName());
            }
        }
    }

    private void finishOpen(boolean opened) {
        if (!opened) {
            showFatal(getString(R.string.database_error));
            return;
        }
        migrationPassword.setText("");
        authorizeForeground();
    }

    private void authorizeForeground() {
        foregroundAuthorized = true;
        renewPresence();
        scheduleVisibleReads();
        backgroundedAt = -1L;
        Events.subscribe(this);
        startEventDelivery();
        BackgroundDelivery.schedule(this);
        submit(Commands.status());
        submit("{\"type\":\"call_state\"}");
        submit(Commands.conversations());
        ValaniumService.watchNetwork(this);
        submit(Commands.probeConnection());
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS},
                    NOTIFICATION_PERMISSION_REQUEST);
        }
    }

    /** Message delivery does not require notification permission. Android still
     * exposes an ongoing FGS in its task manager when drawer notifications are denied. */
    private void startEventDelivery() {
        if (ValaniumService.isSigningOut()) return;
        if (!BackgroundDelivery.persistent(this)) {
            startLocalPolling();
            return;
        }
        stopLocalPolling();
        try {
            ValaniumService.start(this);
        } catch (RuntimeException error) {
            startLocalPolling();
            toast(getString(R.string.background_limited));
        }
    }

    private synchronized void startLocalPolling() {
        if (ValaniumService.isSigningOut() || localPolling || !ValaniumService.core().isOpen()) return;
        localPolling = true;
        localPoller = new Thread(() -> {
            while (localPolling) {
                String event = ValaniumService.core().poll(500);
                if (event != null) Events.publish(event);
            }
        }, "valanium-activity-poll");
        localPoller.start();
    }

    private void stopLocalPolling() {
        Thread poller;
        synchronized (this) {
            localPolling = false;
            poller = localPoller;
            localPoller = null;
        }
        if (poller != null && poller != Thread.currentThread()) {
            try {
                poller.join(700);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private File databaseFile() {
        return new File(getFilesDir(), getSharedPreferences("account_session", MODE_PRIVATE)
                .getString("database", "valanium.db"));
    }

    private void configureAccountActions() {
        findViewById(R.id.account_background).setOnClickListener(v->{
                String[] modes={"persistent","periodic","foreground"};
                String[] labels={I18n.t("Постоянно с уведомлением"),I18n.t("Периодически, около 15 минут"),I18n.t("Только при открытом приложении")};
                int selected=java.util.Arrays.asList(modes).indexOf(BackgroundDelivery.mode(this));
                ActionSheet panel = newSheet(I18n.t("Фоновая доставка"));
                panel.options(labels, selected, which -> {
                    appearancePreferences.edit().putString("background_delivery", modes[which]).apply();
                    BackgroundDelivery.schedule(this);
                    if ("persistent".equals(modes[which]) && ValaniumService.core().isOpen()) startEventDelivery();
                });
                panel.show();
        });
        findViewById(R.id.account_diagnostics).setOnClickListener(v->{diagnosticsRequested=true;submit("{\"type\":\"diagnostics\"}");});
        findViewById(R.id.account_share).setOnClickListener(v -> {
            if (ownChatCode.isEmpty()) {
                toast(I18n.t("Код профиля пока недоступен. Проверьте подключение."));
                return;
            }
            Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, I18n.t("Мой код Valanium: ") + ownChatCode);
            startActivity(Intent.createChooser(share, I18n.t("Поделиться профилем")));
        });
        findViewById(R.id.account_reconnect).setOnClickListener(v -> {
            if (myDeviceHex.isEmpty()) return;
            submit(Commands.disconnect());
            ui.postDelayed(this::connectSelectedRoute, 250);
            toast(I18n.t("Переподключаемся…"));
        });
        findViewById(R.id.account_updates).setOnClickListener(v -> checkForUpdates(true));
        findViewById(R.id.account_logout).setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle(I18n.t("Выйти из аккаунта?"))
                .setMessage(I18n.t("Аккаунт на сервере не удалится. Для повторного входа нужна фраза восстановления или настроенные данные входа. Прежняя зашифрованная база останется на телефоне, но история не переносится в новую сессию автоматически."))
                .setNeutralButton(I18n.t("Восстановление"), (dialog, which) -> open(screenSecurity))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(I18n.t("Выйти"), (dialog, which) -> logoutAccount())
                .show());
    }

    private void logoutAccount() {
        peerTypingUntil.clear();peerOnlineUntil.clear();
        if (ValaniumService.isSigningOut()) return;
        foregroundAuthorized = false;
        stopRecording(false);
        stopVoicePlayback();
        stopLocalPolling();
        Events.unsubscribe(this);
        show(screenBoot);
        ValaniumService.stopForLogout(this, () -> {
            boolean saved = getSharedPreferences("account_session", MODE_PRIVATE).edit()
                    .putString("database", "session-" + java.util.UUID.randomUUID() + ".db").commit();
            if (!saved) toast(I18n.t("Не удалось сохранить выход. Прежний аккаунт сохранён."));
            android.app.NotificationManager notifications = getSystemService(android.app.NotificationManager.class);
            if (notifications != null) notifications.cancelAll();
            startActivity(new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            finish();
        });
    }

    // --- действия --------------------------------------------------------------

    private void register() {
        if (pairingUi != null) pairingUi.stop();
        registrationPending = true;
        entrySubmit.setEnabled(false);
        entrySubmit.setText(R.string.connecting);
        final boolean torOnly = ((Switch) findViewById(R.id.entry_tor_only)).isChecked();
        if (!torOnly) {
            appearancePreferences.edit().putString(TRANSPORT_KEY, "auto").apply();
            ((RoutingView) findViewById(R.id.transport_mode)).setMode("auto");
            submit(Commands.register(SERVER_AUTO_URL, null));
            return;
        }
        appearancePreferences.edit().putString(TRANSPORT_KEY, "onion").apply();
        ((RoutingView) findViewById(R.id.transport_mode)).setMode("onion");
        new Thread(() -> {
            String address;
            try { address = Core.startTor(new File(getFilesDir(), "tor").getAbsolutePath()); }
            catch (Throwable error) { address = ""; }
            final boolean ready = address != null && !address.isEmpty();
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (ready && foregroundAuthorized) {
                    submit(Commands.register(SERVER_ONION_URL, null));
                } else {
                    registrationPending = false;
                    entrySubmit.setEnabled(true);
                    entrySubmit.setText(R.string.register);
                    toast(I18n.t("Tor не готов. Регистрация не отправлена; прямого подключения не было."));
                }
            });
        }, "valanium-private-register").start();
    }

    private void checkForUpdates() {
        checkForUpdates(false);
    }

    private AppUpdates appUpdates;
    private void checkForUpdates(boolean manual) {
        if(appUpdates==null)appUpdates=new AppUpdates(this);
        appUpdates.check(manual);
    }

    /**
     * Версия сборки — из манифеста, а не второй копией в коде.
     *
     * Единственный её источник — `versionName` в build.gradle.kts: копия здесь
     * уже расходилась с собранным APK, и проверка обновлений сравнивала номер
     * релиза не с тем, что стоит у человека.
     */
    private String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException impossible) {
            // Собственный пакет всегда на месте; ноль просто не даст предложить
            // обновление на основании мусора.
            return "0.0.0";
        }
    }

    private static int compareVersions(String left, String right) {
        String[] a = left.split("\\.");
        String[] b = right.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int av = i < a.length ? Integer.parseInt(a[i]) : 0;
            int bv = i < b.length ? Integer.parseInt(b[i]) : 0;
            if (av != bv) return Integer.compare(av, bv);
        }
        return 0;
    }

    private void openNewChat() {
        String raw = newPeer.getText().toString().trim();
        if (raw.isEmpty()) {
            showList(LIST_CHATS);
            newPeer.requestFocus();
            ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                    .showSoftInput(newPeer, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            return;
        }
        String chatCode = raw.toUpperCase(Locale.ROOT);
        if (chatCode.matches("OBS-[A-HJ-NP-Z2-9]{5}-[A-HJ-NP-Z2-9]{5}")) {
            if (!profilesSupported) {
                toast(I18n.t("Сервер ещё не обновлён для кодов чата"));
                return;
            }
            pendingChatCode = chatCode;
            submit(Commands.profileGet(chatCode));
            return;
        }
        String peer = raw.toLowerCase(Locale.ROOT);
        if (!peer.matches("[0-9a-f]{64}")) {
            toast(getString(R.string.bad_device));
            return;
        }
        if (peer.equals(myDeviceHex)) {
            toast(getString(R.string.own_device));
            return;
        }
        newPeer.setText("");
        conversations.putIfAbsent(peer, null);
        renderPeers();
        selectPeer(peer);
    }

    private void send() {
        composer.requestFocus();
        String text = composer.getText().toString().trim();
        if (text.isEmpty() || currentPeer == null) return;
        composer.setText("");
        String body = replyId == null
                ? encodeContent("text", logicalId(), text, null)
                : encodeReply("text", logicalId(), text, replyId, replyText);
        setReply(null, null);
        submit(Commands.send(currentPeer, body));
        addBubble(body, true);
    }

    /**
     * Сообщает собеседнику, что мы набираем текст.
     *
     * Сигнал редкий намеренно: каждый — отдельный шифрованный конверт. Слать его
     * на каждую букву значило бы утроить трафик и без пользы вращать храповик
     * MLS. Раз в четыре секунды достаточно, чтобы надпись не гасла.
     */
    private long typingSentAt;
    private String typingRecipient;
    private final Runnable typingTimeout = this::stopTyping;

    private void stopTyping() {
        ui.removeCallbacks(typingTimeout);
        if (typingRecipient != null && deliveryOnline && permits("typing", typingRecipient)) {
            submit(Commands.typing(typingRecipient, false));
        }
        typingRecipient = null;
        typingSentAt = 0;
    }

    private final Runnable presencePulse = this::renewPresence;

    private void renewPresence() {
        ui.removeCallbacks(presencePulse);
        if (!foregroundAuthorized || !deliveryOnline || privacy == null) return;
        submit(Commands.announcePresence());
        ui.postDelayed(presencePulse, 60_000);
    }

    /**
     * Поле под верхней полосой работает и поиском, и добавлением.
     *
     * Пока набирают — отсеивает уже открытые переписки. По «Go» или кнопке «+»
     * разбирает набранное: код чата и адрес устройства
     * открывают переписку.
     */
    private void wireSearch() {
        newPeer.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
                String next = s.toString().trim().toLowerCase(Locale.ROOT);
                if (next.equals(listFilter)) return;
                listFilter = next;
                if (!next.isEmpty()) showList(LIST_CHATS);
                renderPeers();
            }
        });
        newPeer.setOnEditorActionListener((view, actionId, event) -> {
            openNewChat();
            return true;
        });
    }

    private void styleComposer(boolean composing) {
        ImageView attach = findViewById(R.id.attach_photo);
        ImageView send = findViewById(R.id.send);
        send.setVisibility(composing ? View.VISIBLE : View.GONE);
        recordVoice.setVisibility(composing ? View.GONE : View.VISIBLE);
        int contrast = outgoingText();
        attach.setBackground(composing ? null : pill(accentColor(), 0));
        attach.setImageTintList(ColorStateList.valueOf(composing ? themeText() : contrast));
        send.setBackground(pill(accentColor(), 0));
        send.setImageTintList(ColorStateList.valueOf(contrast));
    }

    private void wireTyping() {
        composer.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {
                TextView calculation = findViewById(R.id.composer_calculation);
                String suggestion = Calculator.suggestion(s.toString());
                calculation.setText(suggestion);
                calculation.setVisibility(suggestion.isEmpty() ? View.GONE : View.VISIBLE);
                boolean hasText = s.toString().trim().length() > 0;
                if (hasText != (findViewById(R.id.send).getVisibility() == View.VISIBLE)) {
                    styleComposer(hasText);
                    View action = findViewById(hasText ? R.id.send : R.id.record_voice);
                    if (motionEnabled()) {
                        action.setAlpha(.5f);
                        action.animate().alpha(1f).setDuration(120).start();
                    }
                }
                if (!hasText || currentPeer == null || !deliveryOnline || !foregroundAuthorized
                        || currentScreen != screenConversation || !permits("typing", currentPeer)) {
                    stopTyping();
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                if (!currentPeer.equals(typingRecipient) || now - typingSentAt >= 3000) {
                    typingSentAt = now;
                    typingRecipient = currentPeer;
                    submit(Commands.typing(currentPeer, true));
                }
                ui.removeCallbacks(typingTimeout);
                ui.postDelayed(typingTimeout, 4200);
            }
        });
        findViewById(R.id.send).setVisibility(View.GONE);
        recordVoice.setVisibility(View.VISIBLE);
    }

    private static String logicalId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /** Тело сообщения с цитатой. Формат общий с ПК-клиентом. */
    private static String encodeReply(String type, String id, String text, String replyId, String replyText) {
        try {
            JSONObject reply = new JSONObject().put("id", replyId).put("text", replyText);
            JSONObject value = new JSONObject().put("v", 1).put("type", type).put("id", id).put("reply", reply);
            if (text != null) value.put("text", text);
            return CONTENT_PREFIX + value;
        } catch (Exception ignored) {
            // Не смогли собрать цитату — отправляем обычным сообщением, а не
            // роняем отправку целиком.
            return encodeContent(type, id, text, null);
        }
    }

    private static String encodeContent(String type, String id, String text, String data) {
        try {
            JSONObject value = new JSONObject().put("v", 1).put("type", type).put("id", id);
            if (text != null) value.put("text", text);
            if (data != null) value.put("mime", "image/jpeg").put("data", data);
            return CONTENT_PREFIX + value;
        } catch (Exception ignored) { return text == null ? "" : text; }
    }

    private static JSONObject parseContent(String body) {
        try {
            if (body != null && body.startsWith(CONTENT_PREFIX)) return new JSONObject(body.substring(CONTENT_PREFIX.length()));
        } catch (Exception ignored) {}
        try { return new JSONObject().put("type", "text").put("text", body == null ? "" : body); }
        catch (Exception impossible) { return new JSONObject(); }
    }

    private final Runnable checkVisibleReads = this::markVisibleRead;

    private void scheduleVisibleReads() {
        ui.removeCallbacks(checkVisibleReads);
        if (foregroundAuthorized && currentScreen == screenConversation) {
            ui.postDelayed(checkVisibleReads, 180);
        }
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && messagesList != null) scheduleVisibleReads();
    }

    private void markVisibleRead() {
        if (!foregroundAuthorized || !hasWindowFocus() || !deliveryOnline || currentPeer == null
                || currentScreen != screenConversation || messageListAdapter == null
                || !messagesList.isShown() || !permits("read_receipts", currentPeer)) return;
        Set<String> ids = new HashSet<>();
        int last = Math.min(messagesList.getLastVisiblePosition(), messageListAdapter.getCount() - 1);
        for (int i = Math.max(0, messagesList.getFirstVisiblePosition()); i <= last; i++) {
            TimelineItem item = messageListAdapter.getItem(i);
            if (!item.separator && !item.outgoing && item.callKind == null && !TextUtils.isEmpty(item.id)) {
                ids.add(item.id);
            }
        }
        sendRead(currentPeer, ids);
    }

    private void sendRead(String peer, Set<String> ids) {
        if (peer == null || ids.isEmpty()) return;
        try {
            Set<String> fresh = new HashSet<>(ids);
            fresh.removeAll(sentReadIds);
            if (fresh.isEmpty()) return;
            sentReadIds.addAll(fresh);
            JSONObject value = new JSONObject().put("v", 1).put("type", "read").put("ids", new JSONArray(fresh));
            submit(Commands.send(peer, CONTENT_PREFIX + value));
        } catch (Exception ignored) {}
    }

    private void applyRead(JSONArray ids) {
        if (ids == null) return;
        for (int i = 0; i < ids.length(); i++) readIds.add(ids.optString(i));
        if (messageListAdapter != null) messageListAdapter.notifyDataSetChanged();
    }

    private void confirmVerification(String peer, String proof) {
        if (peer == null || !peer.equals(currentPeer)) return;
        try { submit(new JSONObject().put("type", "verification_confirm")
                .put("peer_device", peer).put("proof", proof).toString()); }
        catch (Exception ignored) { toast(I18n.t("Не удалось сверить код")); }
    }

    private void showVerification(JSONObject event) {
        String peer = event.optString("peer_device");
        if (!peer.equals(currentPeer)) return;
        if (verificationDialog != null) verificationDialog.dismiss();
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(20), dp(8), dp(20), dp(8));
        TextView explanation = new TextView(this);
        explanation.setText((event.optBoolean("verified") ? I18n.t("✓ Устройство проверено") : I18n.t("Устройство ещё не проверено"))
                + I18n.t("\n\nСверьте QR или код лично либо по другому доверенному каналу. Смена ключа потребует новой проверки."));
        content.addView(explanation);
        try {
            com.google.zxing.common.BitMatrix matrix = VerificationQr.encode(event.optString("qr_payload"));
            int size = matrix.getWidth();
            int[] pixels = new int[size * size];
            for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) pixels[y * size + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
            Bitmap bitmap = Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888);
            ImageView image = new ImageView(this);
            image.setImageBitmap(bitmap);
            image.setContentDescription(I18n.t("QR для проверки пары устройств"));
            image.setAdjustViewBounds(true);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            content.addView(image, new LinearLayout.LayoutParams(-1, dp(250)));
        } catch (Exception ignored) { /* Numeric verification remains available. */ }
        TextView code = new TextView(this);
        code.setText(event.optString("safety_number"));
        code.setTextColor(themeText());
        code.setTextIsSelectable(true);
        code.setTextSize(18);
        code.setGravity(Gravity.CENTER);
        code.setTypeface(android.graphics.Typeface.MONOSPACE);
        code.setPadding(0, dp(12), 0, dp(12));
        content.addView(code);
        TextView epoch = new TextView(this);
        epoch.setTextColor(mutedText());
        epoch.setText(I18n.t("Код текущей эпохи ") + event.optLong("epoch") + ":\n" + event.optString("epoch_code"));
        epoch.setTextIsSelectable(true);
        epoch.setGravity(Gravity.CENTER);
        content.addView(epoch);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(content);
        verificationDialog = new AlertDialog.Builder(this).setTitle(I18n.t("Проверка ключей")).setView(scroll)
                .setPositiveButton(I18n.t("Ввести код"), (dialog, which) -> {
                    EditText input = new EditText(this);
                    input.setHint(I18n.t("Код с устройства собеседника"));
                    input.setTextColor(themeText());
                    input.setHintTextColor(mutedText());
                    input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
                    new AlertDialog.Builder(this).setTitle(I18n.t("Сверка кода")).setView(input)
                            .setPositiveButton(I18n.t("Сверить"), (d, w) -> confirmVerification(peer, input.getText().toString()))
                            .setNegativeButton(I18n.t("Отмена"), null).show();
                })
                .setNeutralButton(I18n.t("QR из изображения"), (dialog, which) -> {
                    verificationImagePeer = peer;
                    Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                            .addCategory(Intent.CATEGORY_OPENABLE);
                    startActivityForResult(pick, VERIFICATION_IMAGE_REQUEST);
                }).setNegativeButton(I18n.t("Закрыть"), null).create();
        verificationDialog.show();
    }

    private void readVerificationImage(String peer, android.net.Uri uri) {
        new Thread(() -> {
            try {
                BitmapFactory.Options options = new BitmapFactory.Options();
                options.inJustDecodeBounds = true;
                try (InputStream input = getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(input, null, options); }
                if (options.outWidth <= 0 || options.outHeight <= 0) throw new IOException("Invalid image");
                options.inSampleSize = 1;
                while (options.outWidth / options.inSampleSize > 2048 || options.outHeight / options.inSampleSize > 2048) options.inSampleSize *= 2;
                options.inJustDecodeBounds = false;
                Bitmap bitmap;
                try (InputStream input = getContentResolver().openInputStream(uri)) { bitmap = BitmapFactory.decodeStream(input, null, options); }
                if (bitmap == null) throw new IOException("Invalid image");
                int width = bitmap.getWidth(), height = bitmap.getHeight();
                int[] pixels = new int[width * height];
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
                bitmap.recycle();
                String proof = VerificationQr.decode(pixels, width, height);
                runOnUiThread(() -> confirmVerification(peer, proof));
            } catch (Exception error) { runOnUiThread(() -> toast(I18n.t("Не найден QR проверки Valanium. Можно сверить числовой код."))); }
        }, "valanium-verify-image").start();
    }

    private void submit(String command) {
        if (!foregroundAuthorized || ValaniumService.isSigningOut()) return;
        if (!ValaniumService.core().submit(command)) {
            toast(getString(R.string.core_busy));
        }
    }

    // --- события ядра ----------------------------------------------------------

    @Override
    public void onEvent(JSONObject event) {
        if (!foregroundAuthorized) return;
        switch (event.optString("type")) {
            case "lan_status":
                if (pairingUi != null) pairingUi.lanState(event.optString("state"));
                break;
            case "lan_changed":
                String syncedChat = event.optString("conversation");
                if (!syncedChat.isEmpty()) {
                    String syncedPeer = peerOf(syncedChat);
                    if (syncedPeer != null) previews.remove(syncedPeer);
                    ui.removeCallbacks(refreshLinkedChats);
                    ui.postDelayed(refreshLinkedChats, 180);
                    pages.remove(syncedChat);
                    if (syncedChat.equals(conversations.get(currentPeer)) && currentScreen == screenConversation) {
                        ui.removeCallbacks(refreshLinkedPage);
                        ui.postDelayed(refreshLinkedPage, 120);
                    }
                }
                break;
            case "pairing":
            case "pairing_found":
                if (pairingUi != null && foregroundAuthorized) pairingUi.event(event);
                break;
            case "devices_revoked":
                toast(getString(R.string.revoke_devices_done, event.optInt("count")));
                break;
            case "status":
                onStatus(event);
                break;
            case "registered":
                if (registrationPending) {
                    registrationPending = false;
                    seedBackupPending = true;
                    submit(Commands.recoveryCode());
                }
                setMyDevice(event.optString("device"));
                invite.setText("");
                // The sign-up screen was waiting to *receive* an account; now this device is a source.
                if (pairingUi != null) { pairingUi.stop(); pairingUi.status(true); }
                break;
            case "authenticated":
                deliveryOnline = true;
                renewPresence();
                scheduleVisibleReads();
                if (messageListAdapter != null) messageListAdapter.notifyDataSetChanged();
                admin = event.optBoolean("admin");
                findViewById(R.id.admin_group).setVisibility(admin ? View.VISIBLE : View.GONE);
                if (currentScreen == screenBoot || currentScreen == screenEntry || currentScreen == screenRecover) {
                    show(screenChat);
                }
                setStatus(getString(R.string.status_online));
                submit(Commands.conversations());
                submit(Commands.privacyGet());
                submit(Commands.directoryList());
                submit(Commands.accessGet());
                break;
            case "connected":
                profilesSupported = event.optBoolean("profiles");
                decorSupported = event.optBoolean("decor");
                findViewById(R.id.profile_decor).setVisibility(decorSupported ? View.VISIBLE : View.GONE);
                setStatus(getString(R.string.status_connecting));
                break;
            case "disconnected":
                deliveryOnline = false;
                ui.removeCallbacks(presencePulse);
                peerOnlineUntil.clear();
                peerTypingUntil.clear();
                refreshPeerActivity();
                stopTyping();
                if (messageListAdapter != null) messageListAdapter.notifyDataSetChanged();
                setStatus(getString(R.string.status_reconnecting));
                break;
            case "service_unavailable":
                startLocalPolling();
                toast(getString(R.string.background_limited));
                break;
            case "conversations":
                onConversations(event.optJSONArray("items"));
                break;
            case "conversation_started":
                String startedPeer = event.optString("peer_device");
                String startedConversation = event.optString("conversation");
                conversations.put(startedPeer, startedConversation);
                ChatPage pending = pages.remove(pendingPageKey(startedPeer));
                if (pending != null) {
                    ChatPage established = pages.get(startedConversation);
                    if (established == null) {
                        pages.put(startedConversation, pending);
                    } else {
                        java.util.Set<String> known = new java.util.HashSet<>();
                        for (TimelineItem item : established.timeline) {
                            if (!item.separator && item.id != null && !item.id.isEmpty()) known.add(item.id);
                        }
                        for (TimelineItem item : pending.timeline) {
                            if (item.separator || item.id == null || item.id.isEmpty() || !known.contains(item.id)) {
                                established.timeline.add(item);
                            }
                        }
                        normalizeSeparators(established.timeline);
                        regroupTimeline(established.timeline);
                    }
                    if (startedPeer.equals(currentPeer)) paintConversation(startedConversation);
                }
                renderPeers();
                break;
            case "message":
                onMessage(event);
                break;
            case "call_history":
                onCallHistory(event);
                break;
            case "history":
                onHistory(event);
                break;
            case "privacy_maximized":
            case "privacy":
                String previousPresence = privacy == null ? "" : privacy.optString("presence");
                privacy = event.optJSONObject("privacy");
                if (privacy != null && !previousPresence.equals(privacy.optString("presence"))) renewPresence();
                scheduleVisibleReads();
                if (screenPrivacySection.getVisibility() == View.VISIBLE) renderPrivacy();
                if (maximumPrivacyPending && "privacy_maximized".equals(event.optString("type"))) {
                    maximumPrivacyPending = false;
                    findViewById(R.id.privacy_maximize).setEnabled(true);
                    appearancePreferences.edit().putString(TRANSPORT_KEY, "onion")
                            .putBoolean("onion_default_v1", true).apply();
                    ((RoutingView) findViewById(R.id.transport_mode)).setMode("onion");
                    connectSelectedRoute();
                    toast(I18n.t("Профиль сохранён. Подключаемся через Onion; серверные ограничения обновятся при подключении."));
                }
                break;
            case "directory":
                directory.clear();
                JSONArray entries = event.optJSONArray("entries");
                if (entries != null) {
                    for (int i = 0; i < entries.length(); i++) {
                        JSONObject entry = entries.optJSONObject(i);
                        if (entry != null) directory.put(entry.optString("device"), entry);
                    }
                }
                renderRequests();
                renderPeers();
                if (currentPeer != null) updateConversationHeader(currentPeer);
                break;
            case "access":
                access = event;
                break;
            case "call_status":
                if(callUi!=null)callUi.event(event);
                String callPeer=event.optString("peer_device");
                noteCall(callPeer,event.optString("status"));
                Runnable oldCheck=callProbeTimeouts.remove(callPeer);if(oldCheck!=null)ui.removeCallbacks(oldCheck);
                if ("checking".equals(event.optString("status"))) {
                    toast(I18n.t("Проверяем поддержку звонков по защищённому каналу…"));
                    Runnable timeout=()->{callProbeTimeouts.remove(callPeer);toast(I18n.t("Нет ответа на проверку звонка. Проверьте сеть, версию приложения и разрешение звонков у собеседника."));};
                    callProbeTimeouts.put(callPeer,timeout);ui.postDelayed(timeout,95000);
                } else if ("media_unavailable".equals(event.optString("status"))) toast(I18n.t("Защищённая сигнализация работает. Передача звука ещё не доступна."));
                break;
            case "peer_typing":
                String typingPeer = event.optString("peer_device");
                if (event.optBoolean("active")) peerTypingUntil.put(typingPeer, android.os.SystemClock.elapsedRealtime()+8000);
                else peerTypingUntil.remove(typingPeer);
                refreshPeerActivity();
                break;
            case "peer_online":
                peerOnlineUntil.put(event.optString("peer_device"), SystemClock.elapsedRealtime()+100_000);
                refreshPeerActivity();
                break;
            case "edited":
                onEdited(event);
                break;
            case "deleted":
                onDeleted(event);
                break;
            case "conversation_cleared":
                onConversationCleared(event);
                break;
            case "fingerprint":
                profileFingerprint.setText(event.optString("fingerprint", "—"));
                break;
            case "profile":
                onProfile(event);
                break;
            case "diagnostics":
                if(diagnosticsRequested){
                    diagnosticsRequested=false;JSONObject report=event.optJSONObject("report");StringBuilder text=new StringBuilder();
                    String[][] stages={{"connection","Подключение"},{"authentication","Авторизация"},{"queue","Очередь"},{"acknowledgement","Подтверждение сервера"}};
                    for(String[] stage:stages){JSONObject values=report==null?null:report.optJSONObject(stage[0]);if(values!=null)text.append(I18n.t(stage[1])).append(": ").append(values.optLong("last_ms")).append(" ms · p50 ").append(values.optLong("p50_ms")).append(" · p95 ").append(values.optLong("p95_ms")).append('\n');}
                    ActionSheet diagnostics = newSheet(getString(R.string.diagnostics_action));
                    diagnostics.explanation(text.length() == 0 ? I18n.t("Замеров пока нет") : text.toString().trim());
                    diagnostics.show();
                }
                break;
            case "admin":
                onAdminReport(event);
                break;
            case "delivery":
                deliveryStates.put(deliveryKey(event.optString("conversation"), event.optString("id")), event.optString("state"));
                if ("failed".equals(event.optString("state")) && event.optString("conversation").isEmpty()) {
                    deliveryStates.put(deliveryKey(conversations.get(currentPeer), event.optString("id")), "failed");
                }
                if (messageListAdapter != null) messageListAdapter.notifyDataSetChanged();
                break;
            case "verification":
                showVerification(event);
                break;
            case "verification_checked":
                if (!event.optString("peer_device").equals(currentPeer)) break;
                toast(event.optBoolean("verified") ? I18n.t("Ключи совпали. Устройство проверено.") : I18n.t("Коды не совпадают. Проверка не пройдена."));
                submit(Commands.verify(currentPeer));
                break;
            case "recovery_code":
                // Ядро отдаёт обе записи одного ключа. Показываем слова: их
                // читают глазами, а строку из 55 символов переписывают по
                // одному знаку и ошибаются.
                if (seedBackupPending) {
                    seedBackupPending = false;
                    new AlertDialog.Builder(this).setTitle(I18n.t("Сохраните сид-фразу"))
                            .setMessage(I18n.t("24 слова нужны для восстановления аккаунта. Покажите их, когда сможете записать в надёжном месте."))
                            .setPositiveButton(I18n.t("Показать 24 слова"), (dialog, which) -> {
                                open(screenSecurity);
                                showRecoveryCode(event.optString("words"));
                            }).setNegativeButton(I18n.t("Позже в настройках"), null).show();
                } else showRecoveryCode(event.optString("words"));
                break;
            case "failed":
                onFailed(event);
                break;
            default:
                break;
        }
    }

    private void onStatus(JSONObject event) {
        if (pairingUi != null) pairingUi.status(event.optBoolean("has_identity"));
        if (!event.optBoolean("has_identity")) {
            show(screenEntry);
            entrySubmit.setEnabled(true);
            entrySubmit.setText(R.string.register);
            return;
        }
        setMyDevice(event.optString("device"));
        myIdentityHex = event.optString("identity");
        // Local unlock is sufficient for local UI; network authentication may take time.
        if (currentScreen == screenBoot || currentScreen == screenEntry) show(screenChat);
        ((TextView) findViewById(R.id.my_identity)).setText(shortHex(myIdentityHex));
        submit(Commands.fingerprint(myIdentityHex));
        submit(Commands.conversations());
        setStatus(getString(R.string.status_connecting));
        connectSelectedRoute();
    }

    private void onFailed(JSONObject event) {
        if(event.optString("code").startsWith("call_")&&callUi!=null)callUi.error();
        if ("pairing".equals(event.optString("code")) && pairingUi != null) { pairingUi.fail(); return; }
        String code = event.optString("code");
        if("call_probe_pending".equals(code)){toast(I18n.t("Проверка звонка уже идёт. Дождитесь ответа или завершения ожидания."));return;}
        if("call_no_conversation".equals(code)){toast(I18n.t("Сначала начните личную переписку с этим человеком."));return;}
        if ("privacy_preset".equals(code)) {
            maximumPrivacyPending = false;
            findViewById(R.id.privacy_maximize).setEnabled(true);
        }
        if ("anonymous_delivery_waiting".equals(code)) {
            toast(I18n.coreMessage(code, event.optString("message")));
            return;
        }
        // Transport failures must allow retry too, not only invalid names/invites.
        if (screenEntry.getVisibility() == View.VISIBLE) {
            registrationPending = false;
            entrySubmit.setEnabled(true);
            entrySubmit.setText(R.string.register);
        }

        // Отказы восстановления показываются на своём экране, а не тостом: там
        // человек только что нажал кнопку и ждёт ответа именно на неё.
        String recovery = recoveryError(code);
        if (recovery != null && screenRecover.getVisibility() == View.VISIBLE) {
            recoverError.setText(recovery);
            resetRecoverButton();
            return;
        }

        if ("entry_required".equals(code) || "invite_invalid".equals(code)
                || "handle_taken".equals(code) || "bad_handle".equals(code)) {
            show(screenEntry);
            entrySubmit.setEnabled(true);
            entrySubmit.setText(R.string.register);
        }
        toast(code + ": " + I18n.coreMessage(code, event.optString("message")));
    }

    private final Runnable refreshLinkedChats = () -> {
        if (foregroundAuthorized) submit(Commands.conversations());
    };
    private final Runnable refreshLinkedPage = () -> {
        String chat = conversations.get(currentPeer);
        if (foregroundAuthorized && currentScreen == screenConversation && !TextUtils.isEmpty(chat)) loadOlder(chat);
    };

    private void onConversations(JSONArray items) {
        if (items == null) return;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null) {
                String peer = item.optString("peer_device");
                String conversation = item.optString("conversation");
                conversations.put(peer, conversation);
                if (profilesSupported) submit(Commands.profileGet(item.optString("peer_device")));
                String latest = item.isNull("last_body") ? "" : item.optString("last_body", "");
                if (!latest.isEmpty() && !"read".equals(parseContent(latest).optString("type"))) {
                    ConversationPreview before = previews.get(peer);
                    long at = normalizeTimestamp(item.optLong("last_at"));
                    if (before == null || before.timestamp <= at) updatePreview(peer, latest, item.optBoolean("last_outgoing"), at, false);
                }
                if (!conversation.isEmpty() && !previews.containsKey(peer) && !(peer.equals(currentPeer) && currentScreen == screenConversation)
                        && previewRequests.add(conversation)) {
                    // Последней записью может быть служебная отметка read.
                    // Берём небольшой хвост и выбираем первое настоящее сообщение.
                    submit(Commands.history(conversation, 8, null));
                }
            }
        }
        renderPeers();
        if (currentPeer != null && screenConversation.getVisibility() == View.VISIBLE) {
            refreshHistory(conversations.get(currentPeer));
        }
    }

    private void refreshHistory(String conversation) {
        if (TextUtils.isEmpty(conversation) || !page(conversation).loaded
                || !refreshRequests.add(conversation)) return;
        submit(Commands.history(conversation, HISTORY_PAGE, null));
        submit(Commands.callHistory(conversation));
    }

    private void onMessage(JSONObject event) {
        String conversation = event.optString("conversation");
        String peer = peerOf(conversation);
        if (peer == null) {
            // У человека с несколькими устройствами sender_device — лишь один
            // канал нити. Если завести по нему строку, собеседник на мгновение
            // раздвоится. Ядро уже знает соответствие нити личности: просим
            // канонический список и берём сообщение из сохранённой истории.
            submit(Commands.conversations());
            return;
        }
        String body = event.optString("body");
        JSONObject content = parseContent(body);
        if ("read".equals(content.optString("type"))) {
            applyRead(content.optJSONArray("ids"));
            return;
        }
        boolean opened = peer.equals(currentPeer)
                && screenConversation.getVisibility() == View.VISIBLE;
        updatePreview(peer, body, false, event.optLong("server_ts"), !opened);
        renderPeers();
        if (opened) {
            addBubble(body, false, normalizeTimestamp(event.optLong("server_ts")));
            scheduleVisibleReads();
        }
    }

    private void onHistory(JSONObject event) {
        String conversation = event.optString("conversation");
        if (TextUtils.isEmpty(conversation)) return;
        JSONArray items = event.optJSONArray("messages");
        if (items != null) for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null || !item.optBoolean("outgoing")) continue;
            String id = parseContent(item.optString("body")).optString("id");
            if (!id.isEmpty()) deliveryStates.put(deliveryKey(conversation, id), item.optString("delivery", "unknown"));
        }

        if (previewRequests.remove(conversation)) {
            String peer = peerOf(conversation);
            if (peer != null) {
                ConversationPreview preview = previewFromHistory(items);
                if (preview != null) previews.put(peer, preview);
                renderPeers();
            }
            return;
        }

        if (refreshRequests.remove(conversation)) {
            mergeRecentHistory(conversation, items);
            return;
        }

        ChatPage entry = page(conversation);
        entry.loading = false;
        entry.loaded = true;
        entry.hasMore = event.optBoolean("has_more");
        if (items != null && items.length() > 0) {
            JSONObject last = items.optJSONObject(items.length() - 1);
            if (last != null) entry.oldest = last.optString("cursor");
        }
        if (items == null) return;

        // Отметки о прочтении разбираем до сборки пузырей: иначе галочки на уже
        // построенных сообщениях останутся одинарными до следующего события.
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            JSONObject content = parseContent(item.optString("body"));
            if ("read".equals(content.optString("type"))) {
                applyRead(content.optJSONArray("ids"));
                if (item.optBoolean("outgoing")) {
                    JSONArray ids = content.optJSONArray("ids");
                    if (ids != null) for (int j = 0; j < ids.length(); j++) sentReadIds.add(ids.optString(j));
                }
            }
        }

        // Ядро отдаёт новейшие первыми — на экране порядок обратный.
        List<TimelineItem> fresh = new ArrayList<>();
        String freshDay = null;
        for (int i = items.length() - 1; i >= 0; i--) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            JSONObject content = parseContent(item.optString("body"));
            if ("read".equals(content.optString("type"))) continue;
            long timestamp = normalizeTimestamp(item.optLong("created_at"));
            if (timestamp <= 0) timestamp = System.currentTimeMillis();
            String day = dateKey(timestamp);
            if (!day.equals(freshDay)) {
                fresh.add(TimelineItem.separator(timestamp));
                freshDay = day;
            }
            boolean outgoing = item.optBoolean("outgoing");
            String id = content.optString("id");
            fresh.add(TimelineItem.message(item.optString("body"), outgoing, timestamp, id));
        }
        // A freshly started conversation inherits the optimistic page, so its first
        // history page can repeat messages already shown; keep the cached copy.
        Set<String> cached = new HashSet<>();
        for (TimelineItem item : entry.timeline) {
            if (!item.separator && item.id != null && !item.id.isEmpty()) cached.add(item.id);
        }
        if (!cached.isEmpty()) {
            fresh.removeIf(item -> !item.separator && item.id != null && cached.contains(item.id));
            boolean onlySeparators = true;
            for (TimelineItem item : fresh) if (!item.separator) { onlySeparators = false; break; }
            if (onlySeparators) fresh.clear();
        }
        // Страница всегда старше того, что уже лежит в кэше.
        boolean initialPage = entry.timeline.isEmpty();
        if (!fresh.isEmpty() && !entry.timeline.isEmpty() && freshDay != null) {
            TimelineItem first = entry.timeline.get(0);
            if (first.separator && freshDay.equals(dateKey(first.timestamp))) {
                entry.timeline.remove(0);
            }
        }
        entry.timeline.addAll(0, fresh);
        regroupTimeline(entry.timeline);

        // Ответ мог опоздать: пока он шёл, человек успел уйти в другую беседу.
        if (!conversation.equals(conversations.get(currentPeer))) return;

        if (initialPage) {
            entry.firstVisible = -1;
            paintConversation(conversation);
        } else {
            // Догрузка вверх: якорь остаётся той же строкой, а не тем же пикселем
            // огромного ScrollView. Это устойчиво при фото разной высоты.
            final int firstVisible = messagesList.getFirstVisiblePosition();
            final View anchor = messagesList.getChildAt(0);
            final int top = anchor == null ? 0 : anchor.getTop();
            int previousCount = messageListAdapter.getCount();
            messagePagingEnabled = false;
            submitTimeline(entry);
            final int delta = messageListAdapter.getCount() - previousCount;
            messagesList.post(() -> {
                messagesList.setSelectionFromTop(firstVisible + delta, top);
                messagePagingEnabled = true;
            });
        }
        scheduleVisibleReads();
    }

    private void onProfile(JSONObject event) {
        Profile profile = new Profile(
                event.optString("device"),
                event.optString("chat_code"),
                event.optString("avatar_mime", ""),
                event.optString("avatar_base64", ""));
        profile.displayName = optText(event, "display_name");
        profile.emblem = optText(event, "emblem");
        profile.color = optText(event, "color");
        profiles.put(profile.device, profile);
        if (profile.device.equals(myDeviceHex)) {
            normalizeOwnAvatar(profile);
            ownChatCode = profile.chatCode;
            myEmblem = optText(event, "emblem");
            myColor = optText(event, "color");
            myChatCode.setText(profile.chatCode);
            if (currentScreen == screenSettings) renderSettingsSummary();
            renderOwnProfile();
        }
        if (profile.chatCode.equals(pendingChatCode)) {
            pendingChatCode = null;
            newPeer.setText("");
            if (profile.device.equals(myDeviceHex)) {
                toast(getString(R.string.own_device));
            } else {
                conversations.putIfAbsent(profile.device, null);
                renderPeers();
                selectPeer(profile.device);
            }
        }
        if (profile.device.equals(currentPeer)) updateConversationHeader(profile.device);
        renderPeers();
    }

    private void normalizeOwnAvatar(Profile profile){
        if(avatarThumbnailPending||profile.avatarBase64.isEmpty()||!profile.avatarMime.startsWith("image/"))return;
        avatarThumbnailPending=true;
        final long generation=avatarEditGeneration;
        new Thread(()->{
            try{
                byte[] bytes=Base64.decode(profile.avatarBase64,Base64.NO_WRAP);
                BitmapFactory.Options options=new BitmapFactory.Options();options.inJustDecodeBounds=true;BitmapFactory.decodeByteArray(bytes,0,bytes.length,options);
                if(Math.max(options.outWidth,options.outHeight)<=384)return;
                options.inSampleSize=1;while(Math.max(options.outWidth,options.outHeight)/options.inSampleSize>768)options.inSampleSize*=2;
                options.inJustDecodeBounds=false;Bitmap source=BitmapFactory.decodeByteArray(bytes,0,bytes.length,options);if(source==null)return;
                float scale=Math.min(1f,384f/Math.max(source.getWidth(),source.getHeight()));
                Bitmap small=Bitmap.createScaledBitmap(source,Math.max(1,Math.round(source.getWidth()*scale)),Math.max(1,Math.round(source.getHeight()*scale)),true);
                java.io.ByteArrayOutputStream output=new java.io.ByteArrayOutputStream();small.compress(Bitmap.CompressFormat.JPEG,80,output);
                String data=Base64.encodeToString(output.toByteArray(),Base64.NO_WRAP);if(small!=source)small.recycle();source.recycle();
                runOnUiThread(()->{Profile current=profiles.get(myDeviceHex);if(foregroundAuthorized&&generation==avatarEditGeneration&&current!=null&&current.avatarBase64.equals(profile.avatarBase64)&&myDeviceHex.equals(profile.device))submit(Commands.profileSet("image/jpeg",data));});
            }catch(Exception ignored){}finally{runOnUiThread(()->avatarThumbnailPending=false);}
        },"valanium-avatar-thumbnail").start();
    }

    // --- отрисовка -------------------------------------------------------------

    /** Подключает системные виртуализированные списки без AndroidX. */
    private void configureVirtualLists() {
        chatListAdapter = new VirtualListAdapter<>(new VirtualListAdapter.Renderer<ChatListItem>() {
            @Override public int viewTypeCount() { return 5; }
            @Override public int viewType(ChatListItem item, int position) { return item.kind; }

            @Override public View render(ChatListItem item, int position, View recycled,
                    ViewGroup parent) {
                switch (item.kind) {
                    case CHAT_ROW_NOTICE:
                        return listNotice(item.text);
                    case CHAT_ROW_EMPTY:
                        return emptyState(R.drawable.ic_messenger_chats, getString(R.string.chats_none_title),
                                getString(R.string.chats_none_hint));
                    case CHAT_ROW_ACTION:
                        Button action = recycled instanceof Button ? (Button) recycled : new Button(MainActivity.this);
                        action.setText(item.text);
                        action.setTextSize(15);
                        action.setAllCaps(false);
                        action.setMinimumHeight(dp(52));
                        action.setTextColor(item.action == 1
                                ? (Color.luminance(accentColor()) > .4 ? Color.rgb(16, 16, 16) : Color.WHITE)
                                : themeText());
                        if (item.action == 1) {
                            GradientDrawable primary = new GradientDrawable();
                            primary.setColor(accentColor());
                            primary.setCornerRadius(dp(26));
                            action.setBackground(primary);
                            action.setOnClickListener(v -> {
                                newPeer.requestFocus();
                                ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                                        .showSoftInput(newPeer,
                                                android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
                            });
                        } else {
                            action.setBackgroundColor(Color.TRANSPARENT);
                            action.setOnClickListener(v -> findViewById(R.id.account_share).performClick());
                        }
                        return action;
                    default:
                        return conversationRow(item.peer, recycled, false);
                }
            }
        });
        contactList.setAdapter(chatListAdapter);
        callListAdapter = new VirtualListAdapter<>(new VirtualListAdapter.Renderer<String>() {
            @Override public int viewTypeCount() { return 2; }
            @Override public int viewType(String peer, int position) { return peer.isEmpty() ? 0 : 1; }
            @Override public View render(String peer, int position, View recycled, ViewGroup parent) {
                return peer.isEmpty()
                        ? emptyState(R.drawable.ic_messenger_phone, getString(R.string.tab_calls),
                                getString(R.string.no_calls_hint))
                        : conversationRow(peer, recycled, true);
            }
        });
        ((ListView) findViewById(R.id.call_list)).setAdapter(callListAdapter);

        requestListAdapter = new VirtualListAdapter<>(new VirtualListAdapter.Renderer<RequestListItem>() {
            @Override public int viewTypeCount() { return 2; }
            @Override public int viewType(RequestListItem item, int position) {
                return item.device == null ? 1 : 0;
            }

            @Override public View render(RequestListItem item, int position, View recycled,
                    ViewGroup parent) {
                return item.device == null
                        ? emptyState(R.drawable.ic_shield, getString(R.string.requests_none),
                                getString(R.string.requests_none_hint))
                        : requestCard(item.device, item.entry);
            }
        });
        requestList.setAdapter(requestListAdapter);

        messageListAdapter = new VirtualListAdapter<>(new VirtualListAdapter.Renderer<TimelineItem>() {
            @Override public int viewTypeCount() { return 2; }
            @Override public int viewType(TimelineItem item, int position) {
                return item.separator ? 0 : 1;
            }

            @Override public View render(TimelineItem item, int position, View recycled,
                    ViewGroup parent) {
                if (item.callKind != null) return callSeparator(item, recycled);
                if (item.separator) return dateSeparator(item.timestamp, recycled);
                return messageRow(item, recycled);
            }
        });
        messagesList.setAdapter(messageListAdapter);
    }

    /** ListView переиспользует оболочку строки, сложный пузырь создаётся только для видимой области. */
    private View messageRow(TimelineItem item, View recycled) {
        boolean created = !(recycled instanceof FrameLayout);
        FrameLayout row = created ? new FrameLayout(this) : (FrameLayout) recycled;
        row.removeAllViews();
        row.setPadding(0, 0, 0, dp(item.bottomMarginDp));
        View bubble = buildBubble(item.body, item.outgoing, currentPeer, item.timestamp);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        SwipeMessageLayout swipe = new SwipeMessageLayout(this, bubble,
                messageActions(item.body, item.outgoing, currentPeer), accentColor(), item.outgoing);
        swipe.setLayoutParams(params);
        row.addView(swipe);
        String messageId = parseContent(item.body).optString("id");
        if (pickingMessages && !messageId.isEmpty()) {
            boolean picked = selectedItems.contains(messageId);
            swipe.reserveSelectionSpace();
            swipe.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            int accent = accentColor();
            if (picked) {
                GradientDrawable highlight = new GradientDrawable();
                highlight.setColor((accent & 0x00ffffff) | 0x22000000);
                highlight.setCornerRadius(dp(18));
                View selection = new View(this);
                selection.setBackground(highlight);
                row.addView(selection, 0, new FrameLayout.LayoutParams(-1, -1));
            }
            ImageView check = new ImageView(this);
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(picked ? accent : Color.TRANSPARENT);
            if (picked) {
                check.setImageResource(R.drawable.ic_single_tick);
                check.setImageTintList(ColorStateList.valueOf(outgoingText()));
                check.setPadding(dp(4), dp(4), dp(4), dp(4));
            } else {
                circle.setStroke(Math.max(1, dp(3) / 2), dimText());
            }
            check.setBackground(circle);
            FrameLayout.LayoutParams mark = new FrameLayout.LayoutParams(dp(21), dp(21),
                    Gravity.START | Gravity.CENTER_VERTICAL);
            mark.setMarginStart(dp(6));
            row.addView(check, mark);
            View tap = new View(this);
            tap.setSelected(picked);
            tap.setFocusable(true);
            tap.setContentDescription(parseContent(item.body).optString("text", I18n.t("Сообщение")));
            tap.setOnClickListener(v -> toggleSelection(messageId, false));
            row.addView(tap, new FrameLayout.LayoutParams(-1, -1));
        }
        if (created && motionEnabled()) {
            row.setAlpha(0f);
            row.setTranslationY(dp(8));
            row.post(() -> row.animate().alpha(1f).translationY(0f).setDuration(230)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator()).start());
        }
        return row;
    }

    private static final class ChatRowHolder {
        final TextView avatar;
        final TextView title;
        final TextView subtitle;
        final TextView time;
        final TextView badge;

        ChatRowHolder(TextView avatar, TextView title, TextView subtitle,
                TextView time, TextView badge) {
            this.avatar = avatar;
            this.title = title;
            this.subtitle = subtitle;
            this.time = time;
            this.badge = badge;
        }
    }

    /** Переиспользуемая строка диалога: при прокрутке меняются данные, не дерево View. */
    private View conversationRow(String peer, View recycled, boolean call) {
        LinearLayout row;
        ChatRowHolder holder;
        if (recycled instanceof LinearLayout && recycled.getTag() instanceof ChatRowHolder) {
            row = (LinearLayout) recycled;
            holder = (ChatRowHolder) recycled.getTag();
        } else {
            row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(9), 0, dp(9));
            row.setLayoutParams(new android.widget.AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView avatar = new TextView(this);
            avatar.setGravity(Gravity.CENTER);
            avatar.setTextColor(Color.WHITE);
            avatar.setTextSize(19);
            avatar.setTypeface(getResources().getFont(R.font.inter_medium));
            avatar.setLayoutParams(new LinearLayout.LayoutParams(dp(58), dp(58)));

            LinearLayout copy = new LinearLayout(this);
            copy.setOrientation(LinearLayout.VERTICAL);
            copy.setPadding(dp(12), 0, dp(10), 0);
            copy.setLayoutParams(new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            TextView title = new TextView(this);
            title.setTextColor(Color.WHITE);
            title.setTextSize(18);
            title.setTypeface(getResources().getFont(R.font.inter_medium));
            title.setLetterSpacing(-.018f);
            title.setMaxLines(1);
            title.setEllipsize(TextUtils.TruncateAt.END);
            TextView subtitle = new TextView(this);
            subtitle.setTextColor(mutedText());
            subtitle.setTextSize(14);
            subtitle.setTypeface(getResources().getFont(R.font.inter_regular));
            subtitle.setCompoundDrawablePadding(dp(4));
            subtitle.setMaxLines(1);
            subtitle.setEllipsize(TextUtils.TruncateAt.END);
            copy.addView(title);
            copy.addView(subtitle);

            LinearLayout meta = new LinearLayout(this);
            meta.setOrientation(LinearLayout.VERTICAL);
            meta.setGravity(Gravity.END);
            TextView time = new TextView(this);
            time.setTextColor(dimText());
            time.setTextSize(12);
            time.setGravity(Gravity.END);
            TextView badge = new TextView(this);
            badge.setTextColor(Color.rgb(5, 5, 5));
            badge.setTextSize(11);
            badge.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams badgeParams = new LinearLayout.LayoutParams(dp(24), dp(22));
            badgeParams.topMargin = dp(3);
            badgeParams.gravity = Gravity.END;
            badge.setLayoutParams(badgeParams);
            time.setSingleLine(true);
            meta.addView(time, new LinearLayout.LayoutParams(-2, -2));
            meta.addView(badge);

            row.addView(avatar);
            row.addView(copy);
            row.addView(meta);
            holder = new ChatRowHolder(avatar, title, subtitle, time, badge);
            row.setTag(holder);
        }

        Profile profile = profiles.get(peer);
        ConversationPreview preview = previews.get(peer);
        applyAvatar(holder.avatar, profile, initials(displayName(peer)), peer);
        holder.title.setText((selectedItems.contains(peer) && selectingChats ? "✓ " : "")
                + (pinnedChats().contains(peer) ? "📌 " : "") + nameWithEmblem(peer));
        holder.title.setTextColor(themeText());
        holder.time.setTextColor(dimText());
        row.setBackground(selectingChats && selectedItems.contains(peer)
                ? pill(blend(accentColor(), themeBackground(), .22f), 0) : null);
        holder.subtitle.setTextColor(dimText());
        if (call) {
            holder.time.setVisibility(View.GONE);
            holder.subtitle.setText(R.string.call_action);
            holder.badge.setBackground(pill("light".equals(themeName()) ? 0xfff0f1f5 : 0xff1e1e23, 0));
            holder.badge.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(36)));
            Drawable phone = getDrawable(R.drawable.ic_messenger_phone).mutate();
            phone.setTint(themeText());
            phone.setBounds(0, 0, dp(16), dp(16));
            holder.badge.setCompoundDrawables(null, phone, null, null);
            holder.badge.setGravity(Gravity.CENTER_HORIZONTAL);
            holder.badge.setPadding(0, dp(10), 0, 0);
            holder.badge.setIncludeFontPadding(false);
            row.setOnClickListener(v -> {
                ActionSheet panel = newSheet(displayName(peer));
                panel.action(getString(R.string.call_action), R.drawable.ic_messenger_phone, () -> callUi.start(peer));
                panel.action(getString(R.string.profile), R.drawable.ic_messenger_person, () -> showPeerCard(peer));
                panel.show();
            });
            return row;
        }
        long now = SystemClock.elapsedRealtime();
        boolean typing = peerTypingUntil.getOrDefault(peer, 0L) > now;
        boolean online = peerOnlineUntil.getOrDefault(peer, 0L) > now;
        holder.subtitle.setText(typing ? getString(R.string.typing) : previewText(preview));
        if (typing) holder.subtitle.setTextColor(accentColor());
        holder.time.setTextColor(online ? getColor(R.color.valanium_green) : dimText());
        int media = typing || preview == null ? 0 : preview.call ? R.drawable.ic_messenger_phone
                : getString(R.string.preview_image).equals(preview.text)
                ? R.drawable.ic_messenger_photo : getString(R.string.preview_voice).equals(preview.text)
                ? R.drawable.ic_messenger_audio : 0;
        android.graphics.drawable.Drawable icon = media == 0 ? null : getDrawable(media);
        if (icon != null) {
            icon.mutate().setTint(dimText());
            icon.setBounds(0, 0, dp(14), dp(14));
        }
        holder.subtitle.setCompoundDrawablesRelative(icon, null, null, null);
        holder.time.setText((online ? "●  " : "") + previewTime(preview));
        if (preview != null && preview.unread > 0) {
            holder.badge.setVisibility(View.VISIBLE);
            holder.badge.setText(preview.unread > 99 ? "99+" : String.valueOf(preview.unread));
            holder.badge.setTextColor(themeText());
            holder.badge.setBackground(pill("light".equals(themeName()) ? 0xffe6e7ea : 0xff2c2c30, 0));
            ViewGroup.LayoutParams raw = holder.badge.getLayoutParams();
            raw.width = Math.max(dp(22), dp(12 + holder.badge.getText().length() * 7));
            holder.badge.setLayoutParams(raw);
        } else {
            holder.badge.setVisibility(View.INVISIBLE);
        }
        row.setOnClickListener(v -> {
            if (selectionMode != null && selectingChats) toggleSelection(peer, true);
            else selectPeer(peer);
        });
        row.setOnLongClickListener(v -> { toggleSelection(peer, true); return true; });
        return row;
    }

    /**
     * Переключение экранов с проявлением.
     *
     * Анимируется только появление: уходящий экран прячется сразу. Иначе два
     * полноэкранных слоя на мгновение накладываются, и сквозь верхний видно
     * нижний — панели полупрозрачные.
     */
    /**
     * Три корневых экрана островка.
     *
     * Это именно переключение, а не переход вглубь: путь назад обрывается, и
     * «назад» с любой вкладки закрывает приложение, а не гоняет по кругу.
     */
    private void switchTab(View screen) {
        if (pickingMessages) finishPicking();
        if (selectionMode != null) selectionMode.finish();
        getWindow().getDecorView().performHapticFeedback(
                android.view.HapticFeedbackConstants.CLOCK_TICK);
        if (screen == currentScreen) {
            scrollScreenToTop(screen);
            return;
        }

        history.clear();
        navDirection = screen == screenChat ? -1 : 1;
        show(screen);
    }

    private void mergeRecentHistory(String conversation, JSONArray items) {
        if (items == null) return;
        ChatPage entry = page(conversation);
        Set<String> known = new HashSet<>();
        for (TimelineItem old : entry.timeline) {
            if (!old.separator) known.add(TextUtils.isEmpty(old.id)
                    ? old.body + "@" + old.timestamp : old.id);
        }
        boolean changed = false;
        for (int i = items.length() - 1; i >= 0; i--) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String body = item.optString("body");
            JSONObject content = parseContent(body);
            if ("read".equals(content.optString("type"))) {
                applyRead(content.optJSONArray("ids"));
                continue;
            }
            String id = content.optString("id");
            long timestamp = normalizeTimestamp(item.optLong("created_at"));
            String key = TextUtils.isEmpty(id) ? body + "@" + timestamp : id;
            if (!known.add(key)) continue;
            boolean outgoing = item.optBoolean("outgoing");
            entry.timeline.add(TimelineItem.message(body, outgoing, timestamp, id));
            changed = true;
        }
        if (!changed) return;
        entry.timeline.removeIf(item -> item.separator);
        entry.timeline.sort((a, b) -> Long.compare(a.timestamp, b.timestamp));
        String day = null;
        for (int i = 0; i < entry.timeline.size(); i++) {
            TimelineItem item = entry.timeline.get(i);
            String next = dateKey(item.timestamp);
            if (!next.equals(day)) {
                entry.timeline.add(i++, TimelineItem.separator(item.timestamp));
                day = next;
            }
        }
        regroupTimeline(entry.timeline);
        if (conversation.equals(conversations.get(currentPeer))
                && screenConversation.getVisibility() == View.VISIBLE) {
            boolean atLatest = messagesList.getLastVisiblePosition()
                    >= messageListAdapter.getCount() - 2;
            submitTimeline(entry);
            if (atLatest) messagesList.post(() -> scrollToLatest(false));
            scheduleVisibleReads();
        }
    }

    /** Повторное нажатие активной вкладки возвращает её к началу. */
    private boolean scrollScreenToTop(View view) {
        if (view == null || view.getVisibility() != View.VISIBLE) return false;
        if (view instanceof ScrollView) {
            ScrollView scroll = (ScrollView) view;
            if (motionEnabled()) scroll.smoothScrollTo(0, 0); else scroll.scrollTo(0, 0);
            return true;
        }
        if (view instanceof android.widget.AbsListView) {
            android.widget.AbsListView list = (android.widget.AbsListView) view;
            if (motionEnabled()) list.smoothScrollToPosition(0); else list.setSelection(0);
            return true;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (scrollScreenToTop(group.getChildAt(i))) return true;
            }
        }
        return false;
    }

    /**
     * Островок виден только на корневых экранах.
     *
     * В переписке и в глубоких разделах он бы закрывал строку ввода и нижние
     * строки списка, а пользы там от него нет.
     */
    private void updateTabBar(View screen) {
        int selected = screen == screenChat ? 0 : screen == screenCalls ? 1 : screen == screenProfile ? 2 : -1;
        if (selected < 0) {
            tabBar.setVisibility(View.GONE);
            return;
        }
        if (screen == screenCalls) renderCallContacts();
        tabBar.setSource(screen);
        tabBar.select(selected, "light".equals(themeName()));
        tabBar.setVisibility(View.VISIBLE);
        int index = 0;
        for (int[] tab : new int[][]{
                {R.id.nav_chats, R.id.nav_chats_icon, R.id.nav_chats_label},
                {R.id.nav_calls, R.id.nav_calls_icon, R.id.nav_calls_label},
                {R.id.nav_profile, R.id.nav_profile_icon, R.id.nav_profile_label},
        }) {
            boolean active = index++ == selected;
            findViewById(tab[0]).setSelected(active);
            int color = active ? themeText() : mutedText();
            ((TabGlyph) findViewById(tab[1])).select(active, color, motionEnabled() && tabBar.isShown());
            ((TextView) findViewById(tab[2])).setTextColor(color);
        }
    }

    private void renderCallContacts() {
        List<String> peers = new ArrayList<>();
        for (String peer : conversations.keySet()) {
            JSONObject contact = directory.get(peer);
            if (contact != null && "blocked".equals(contact.optString("standing"))) continue;
            if (peer.matches("[a-f0-9]{64}") && !peer.equals(myDeviceHex)) peers.add(peer);
        }
        peers.sort((a, b) -> Long.compare(lastActivity(b), lastActivity(a)));
        if (peers.isEmpty()) peers.add("");
        callListAdapter.submit(peers);
    }

    /** Уходит вглубь, запоминая, откуда пришли. */
    private void open(View screen) {
        if (currentScreen != null && currentScreen != screen) history.add(currentScreen);
        navDirection = 1;
        show(screen);
    }

    /**
     * Шаг назад.
     *
     * @return {@code false}, если возвращаться некуда — тогда «назад» отдаётся
     *         системе и закрывает приложение, но только на самом верху.
     */
    private boolean goBack() {
        if (history.isEmpty()) return false;
        navDirection = -1;
        show(history.remove(history.size() - 1));
        return true;
    }

    private void renderSettingsSummary() {
        Profile own = profiles.get(myDeviceHex);
        String name = own != null && !own.displayName.isEmpty() ? own.displayName : getString(R.string.my_profile);
        ((TextView) findViewById(R.id.open_profile_row_value)).setText(name);
        TextView avatar = findViewById(R.id.settings_avatar);
        avatar.setTag(R.id.self_colored_tag, Boolean.TRUE);
        applyAvatar(avatar, own, initials(name), myDeviceHex);
        ((TextView) findViewById(R.id.settings_theme)).setText("light".equals(themeName())
                ? R.string.theme_light : "black".equals(themeName()) ? R.string.theme_black : R.string.theme_dark);
        Locale language = I18n.locale(this);
        String display = language.getDisplayLanguage(language);
        ((TextView) findViewById(R.id.settings_language)).setText(
                "auto".equals(appearancePreferences.getString("language", "auto"))
                        ? getString(R.string.language_auto)
                        : display.substring(0, 1).toUpperCase(language) + display.substring(1));
        String mode = appearancePreferences.getString(TRANSPORT_KEY, "onion");
        ((TextView) findViewById(R.id.settings_route)).setText("onion".equals(mode) ? R.string.transport_onion_title
                : "basic".equals(mode) ? R.string.transport_basic_title : "multihop".equals(mode)
                ? R.string.transport_multihop_title : R.string.transport_auto_title);
        ((TextView) findViewById(R.id.settings_version)).setText(appVersion());
    }

    private void show(View screen) {
        if (screen != screenConversation && voiceRecorder != null) stopRecording(false);
        if (screen != screenConversation && typingRecipient != null) stopTyping();
        if (screen == screenSettings) renderSettingsSummary();
        if(screen==screenEntry && callUi!=null)callUi.reset();
        if (screen != currentScreen && sheet != null) sheet.dismiss();
        if (pickingMessages && screen != currentScreen) finishPicking();
        if (selectionMode != null && screen != currentScreen) selectionMode.finish();
        currentScreen = screen;
        if(chatWallpaperLayer!=null)chatWallpaperLayer.setVisibility(screen==screenConversation?View.VISIBLE:View.GONE);
        if (screen == screenConversation) { composer.requestFocus(); scheduleVisibleReads(); }
        else if (getCurrentFocus() == composer || getCurrentFocus() == newPeer) {
            View input = getCurrentFocus();
            ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                    .hideSoftInputFromWindow(input.getWindowToken(), 0);
            input.clearFocus();
        }
        updateSystemTopSurface();
        if (tabBar != null) updateTabBar(screen);
        // Следующий переход снова считается движением вглубь, пока не сказано
        // иначе: «назад» выставляет знак сам.
        int enter = navDirection;
        navDirection = 1;
        // Корневые экраны обрывают путь: возвращаться из них уже некуда.
        if (screen == screenChat || screen == screenEntry || screen == screenBoot
                || screen == screenMigrate) {
            history.clear();
        }
        // Show a back arrow only when there is a previous screen.
        View settingsBack = findViewById(R.id.settings_back);
        if (settingsBack != null) settingsBack.setVisibility(history.isEmpty() ? View.INVISIBLE : View.VISIBLE);
        if (screen == screenProfile) renderOwnProfile();
        View profileBack = findViewById(R.id.profile_back);
        if (profileBack != null) profileBack.setVisibility(
                screen == screenProfile && !history.isEmpty() ? View.VISIBLE : View.INVISIBLE);
        for (View candidate : new View[]{screenBoot, screenMigrate, screenEntry, screenRecover,
                screenChat, screenCalls, screenConversation, screenProfile, screenSettings, screenPrivacy,
                screenPrivacySection, screenAppearance, screenConnection, screenProtection, screenSecurity,
                screenAdmin, screenChatSettings, screenData}) {
            if (candidate == null) continue;
            if (candidate != screen) {
                candidate.animate().cancel();
                candidate.setVisibility(View.GONE);
                continue;
            }
            boolean alreadyShown = candidate.getVisibility() == View.VISIBLE;
            candidate.setVisibility(View.VISIBLE);
            if (alreadyShown) continue;
            // Полноширинная шапка теперь является продолжением status bar и
            // не должна ездить вместе со страницей. Двигается только контент
            // под ней — меньше работы для GPU и нет отстающих краёв.
            if (containsTopBar(candidate)) {
                candidate.animate().cancel();
                candidate.setAlpha(1f);
                candidate.setTranslationX(0f);
                candidate.setTranslationY(0f);
                animateBelowTopBar(candidate, enter, motionEnabled());
                if (motionEnabled()) animateScreenSignature(screen);
                continue;
            }
            if (!motionEnabled()) {
                candidate.setAlpha(1f);
                candidate.setTranslationX(0f);
                candidate.setTranslationY(0f);
                continue;
            }
            animateScreenSignature(screen);
            // Начинаем не с нуля: уходящий экран прячется сразу, и при полной
            // прозрачности входящего между ними мелькает пустота.
            candidate.setAlpha(0.35f);
            candidate.setTranslationY(dp(6));
            candidate.setTranslationX(enter * dp(18));
            candidate.animate()
                    .alpha(1f)
                    .translationX(0f)
                    .translationY(0f)
                    .setDuration(260)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f))
                    .start();
        }
    }

    /** Короткий переход содержимого при неподвижной системной шапке. */
    private void animateBelowTopBar(View screen, int direction, boolean animate) {
        View topBar = findTopBar(screen);
        if (topBar == null || !(topBar.getParent() instanceof ViewGroup)) return;
        ViewGroup host = (ViewGroup) topBar.getParent();
        int topBarIndex = host.indexOfChild(topBar);
        for (int i = topBarIndex + 1; i < host.getChildCount(); i++) {
            View content = host.getChildAt(i);
            content.animate().cancel();
            content.setAlpha(1f);
            content.setTranslationX(0f);
            content.setTranslationY(0f);
            if (!animate || content.getVisibility() != View.VISIBLE) continue;
            content.setAlpha(.72f);
            content.setTranslationX(direction * dp(8));
            content.setTranslationY(dp(3));
            content.animate()
                    .alpha(1f)
                    .translationX(0f)
                    .translationY(0f)
                    .setDuration(190)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.8f))
                    .start();
        }
    }

    /** Один мягкий акцент на входе: бренд или аватар, а не весь экран сразу. */
    private void animateScreenSignature(View screen) {
        View signature = screen == screenProfile ? profileAvatar
                : screen == screenEntry ? findViewById(R.id.entry_logo) : null;
        if (signature == null) return;
        signature.animate().cancel();
        signature.setAlpha(.55f);
        signature.setScaleX(.78f);
        signature.setScaleY(.78f);
        signature.setRotation(-7f);
        signature.animate().alpha(1f).scaleX(1f).scaleY(1f).rotation(0f)
                .setDuration(420)
                .setInterpolator(new android.view.animation.OvershootInterpolator(1.3f))
                .start();
    }

    /**
     * Отклик на нажатие: кнопка слегка проседает.
     *
     * Ставится обходом дерева, а не в стиле: стилей у кнопок несколько, и
     * забыть одну из них было бы легко, а разнобой в отклике заметен сразу.
     * Обработчик именно OnTouchListener, а не stateListAnimator, — последний
     * теряется, когда фон кнопки переустанавливают из кода (а это делает
     * applyAccent).
     */
    private void installPressFeedback(View view) {
        // Scroll containers must never scale or fade under a finger. Leave clicks to their children.
        if (view instanceof android.widget.AbsListView || view instanceof ScrollView
                || view instanceof android.widget.HorizontalScrollView) {
            view.setOverScrollMode(View.OVER_SCROLL_NEVER);
            if (view instanceof android.widget.AbsListView) return;
        }
        boolean textInput = view instanceof ScrollView || view instanceof android.widget.HorizontalScrollView
                || view instanceof EditText || view instanceof Switch
                || view instanceof SeekBar;
        if (!textInput && (view instanceof Button || view instanceof android.widget.ImageButton
                || view.isClickable())) {
            view.setOnTouchListener((target, event) -> {
                if (!motionEnabled()) return false;
                int action = event.getActionMasked();
                if (action == android.view.MotionEvent.ACTION_DOWN) {
                    target.animate().scaleX(.975f).scaleY(.975f).alpha(.86f)
                            .setDuration(80).start();
                } else if (action == android.view.MotionEvent.ACTION_UP
                        || action == android.view.MotionEvent.ACTION_CANCEL) {
                    target.animate().scaleX(1f).scaleY(1f).alpha(1f)
                            .setDuration(150)
                            .setInterpolator(new android.view.animation.OvershootInterpolator(1.2f))
                            .start();
                }
                return false; // клик обрабатывает обычный OnClickListener
            });
        }
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) installPressFeedback(group.getChildAt(i));
        }
    }

    private boolean motionEnabled() {
        return android.animation.ValueAnimator.areAnimatorsEnabled();
    }

    private void showFatal(String message) {
        show(screenBoot);
        ((TextView) findViewById(R.id.boot_status)).setText(message);
    }

    private void showStartupError(Throwable error) {
        String type = error.getClass().getSimpleName();
        showFatal(getString(R.string.startup_error, type));
    }

    private void setMyDevice(String device) {
        myDeviceHex = device;
        myDevice.setText(shortHex(device));
        // Keep the profile placeholder stable offline.
        if (!profiles.containsKey(device)) {
            applyAvatar(profileAvatar, null, initials(getString(R.string.profile_account_title)), device);
        }
    }

    private void copyDevice() {
        if (myDeviceHex.isEmpty()) return;
        copyToClipboard(myDeviceHex, getString(R.string.device_copied));
    }

    /** Переписки, подходящие под строку поиска. */
    private List<String> matchingPeers() {
        List<String> found = new ArrayList<>();
        for (String peer : conversations.keySet()) {
            if (listFilter.isEmpty() || haystack(peer).contains(listFilter)) found.add(peer);
        }
        Set<String> pins = pinnedChats();
        found.sort((a, b) -> {
            int pinned = Boolean.compare(pins.contains(b), pins.contains(a));
            return pinned != 0 ? pinned : Long.compare(lastActivity(b), lastActivity(a));
        });
        return found;
    }

    private long lastActivity(String peer) {
        ConversationPreview preview = previews.get(peer);
        return preview == null ? 0 : preview.timestamp;
    }

    /** A call is conversation activity too: it lifts the chat and shows in its preview. */
    private void noteCall(String peer, String status) {
        String label;
        switch (status) {
            case "incoming": label = "Входящий звонок"; break;
            case "ringing": label = "Исходящий звонок"; break;
            case "timeout": label = "Пропущенный звонок"; break;
            case "declined": label = "Звонок отклонён"; break;
            case "ended": label = "Звонок завершён"; break;
            case "busy": label = getString(R.string.log_busy); break;
            case "failed": label = getString(R.string.log_failed); break;
            default: return;
        }
        if (TextUtils.isEmpty(peer) || !conversations.containsKey(peer)) return;
        ConversationPreview old = previews.get(peer);
        ConversationPreview next = new ConversationPreview(I18n.t(label), false, System.currentTimeMillis());
        next.call = true;
        next.unread = old == null ? 0 : old.unread;
        previews.put(peer, next);
        renderPeers();
    }

    private Set<String> pinnedChats() {
        return new HashSet<>(appearancePreferences.getStringSet("pinned_chats:" + myDeviceHex, java.util.Collections.emptySet()));
    }

    private String haystack(String peer) {
        Profile profile = profiles.get(peer);
        StringBuilder out = new StringBuilder(displayName(peer)).append(' ').append(peer);
        if (profile != null) out.append(' ').append(profile.chatCode);
        return out.toString().toLowerCase(Locale.ROOT);
    }

    private TextView listNotice(String text) {
        TextView notice = new TextView(this);
        notice.setText(text);
        notice.setTextColor(mutedText());
        notice.setTextSize(14);
        notice.setGravity(Gravity.CENTER);
        notice.setPadding(0, dp(80), 0, dp(40));
        return notice;
    }

    /** Единое спокойное пустое состояние для основных списков приложения. */
    private View emptyState(int iconRes, String titleText, String bodyText) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setPadding(dp(22), dp(28), dp(22), dp(26));
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardParams.topMargin = dp(12);
        cardParams.bottomMargin = dp(10);
        card.setLayoutParams(cardParams);

        ImageView icon = new ImageView(this);
        icon.setImageResource(iconRes);
        icon.setImageTintList(ColorStateList.valueOf(accentColor()));
        icon.setAlpha(.9f);
        card.addView(icon, new LinearLayout.LayoutParams(dp(30), dp(30)));

        TextView title = new TextView(this);
        title.setText(titleText);
        title.setTextColor(themeText());
        title.setTextSize(18);
        title.setTypeface(getResources().getFont(R.font.inter_medium));
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        titleParams.topMargin = dp(14);
        card.addView(title, titleParams);

        TextView body = new TextView(this);
        body.setText(bodyText);
        body.setTextColor(mutedText());
        body.setTextSize(14);
        body.setGravity(Gravity.CENTER);
        body.setLineSpacing(0, 1.15f);
        LinearLayout.LayoutParams bodyParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bodyParams.topMargin = dp(7);
        card.addView(body, bodyParams);
        if (motionEnabled()) {
            card.setAlpha(0f);
            card.setTranslationY(dp(12));
            icon.setScaleX(.7f);
            icon.setScaleY(.7f);
            icon.setRotation(-8f);
            card.post(() -> {
                card.animate().alpha(1f).translationY(0f).setDuration(280).start();
                icon.animate().scaleX(1f).scaleY(1f).rotation(0f).setDuration(360)
                        .setInterpolator(new android.view.animation.OvershootInterpolator(1.6f))
                        .start();
            });
        }
        return card;
    }

    private void copyChatCode() {
        if (ownChatCode.isEmpty()) {
            toast(getString(R.string.chat_code_unavailable));
            return;
        }
        copyToClipboard(ownChatCode, getString(R.string.chat_code_copied));
    }

    /**
     * Состояние связи — цветом точки, а не строкой.
     *
     * Слова при этом никуда не деваются: три состояния одним цветом различает
     * не каждый глаз, и человеку должно быть чем проверить себя. Точка
     * подписана для чтения с экрана и отвечает словами по нажатию.
     */
    private void setStatus(String text) {
        statusText = text;
        View dot = findViewById(R.id.status_dot);
        int color = getString(R.string.status_online).equals(text)
                ? getColor(R.color.valanium_green)
                : getString(R.string.status_reconnecting).equals(text)
                        ? getColor(R.color.valanium_danger)
                        : Color.rgb(224, 178, 92);
        dot.setBackgroundTintList(ColorStateList.valueOf(color));
        status.setContentDescription(text);
        ((TextView) findViewById(R.id.status_text)).setText(compactStatus(text));
        renderConnectionOverview();
        // Смена состояния коротко подсвечивается: иначе точку легко не заметить.
        dot.animate().cancel();
        dot.setScaleX(0.6f);
        dot.setScaleY(0.6f);
        dot.animate().scaleX(1f).scaleY(1f).setDuration(220)
                .setInterpolator(new android.view.animation.OvershootInterpolator(2f))
                .start();
    }

    /** Полная причина остаётся по нажатию и для TalkBack, в шапке — короткое состояние. */
    private String compactStatus(String text) {
        if (getString(R.string.status_online).equals(text)) return text;
        if (getString(R.string.status_reconnecting).equals(text)) {
            return getString(R.string.status_short_reconnecting);
        }
        if (getString(R.string.transport_switching).equals(text)) {
            return getString(R.string.status_short_route);
        }
        if (text != null && text.toLowerCase(Locale.ROOT).contains("tor")) {
            return getString(R.string.status_short_tor);
        }
        return getString(R.string.status_short_connecting);
    }

    private void renderPeers() {
        if (currentScreen == screenCalls) renderCallContacts();
        int unread = 0;
        for (String peer : conversations.keySet()) {
            ConversationPreview preview = previews.get(peer);
            if (preview != null) unread += preview.unread;
        }
        TextView badge = findViewById(R.id.nav_unread);
        badge.setText(unread > 99 ? "99+" : Integer.toString(unread));
        badge.setVisibility(unread > 0 ? View.VISIBLE : View.GONE);
        List<ChatListItem> rows = new ArrayList<>();
        if (!listFilter.isEmpty() && matchingPeers().isEmpty()) {
            rows.add(ChatListItem.notice(getString(R.string.nothing_found)));
            chatListAdapter.submit(rows);
            return;
        }
        if (conversations.isEmpty()) {
            rows.add(ChatListItem.empty());
            rows.add(ChatListItem.action(I18n.t("Начать чат"), 1));
            rows.add(ChatListItem.action(I18n.t("Поделиться моим кодом"), 2));
            chatListAdapter.submit(rows);
            return;
        }
        for (String peer : matchingPeers()) {
            rows.add(ChatListItem.peer(peer));
        }
        chatListAdapter.submit(rows);
    }

    private void selectPeer(String peer) {
        stopTyping();
        if (pickingMessages) finishPicking();
        if (selectionMode != null) selectionMode.finish();
        // Позицию покидаемой беседы запоминаем: вернуться в середину переписки
        // и оказаться внизу — это потерянное место чтения.
        String leaving = conversations.get(currentPeer);
        if (TextUtils.isEmpty(leaving) && currentPeer != null) leaving = pendingPageKey(currentPeer);
        if (leaving != null && pages.containsKey(leaving)) {
            ChatPage previous = pages.get(leaving);
            previous.firstVisible = messagesList.getFirstVisiblePosition();
            View anchor = messagesList.getChildAt(0);
            previous.topOffset = anchor == null ? 0 : anchor.getTop();
        }

        currentPeer = peer;
        ConversationPreview preview = previews.get(peer);
        if (preview != null && preview.unread > 0) { preview.unread = 0; renderPeers(); }
        updateConversationHeader(peer);
        open(screenConversation);

        String conversation = conversations.get(peer);
        if (TextUtils.isEmpty(conversation)) {
            ChatPage pending = pages.get(pendingPageKey(peer));
            if (pending == null) {
                messagePagingEnabled = false;
                messageListAdapter.submit(java.util.Collections.emptyList());
            } else {
                paintConversation(pendingPageKey(peer));
            }
        } else {
            ChatPage entry = page(conversation);
            // Уже открывали — показываем мгновенно и в базу не ходим.
            paintConversation(conversation);
            if (!entry.loaded) loadOlder(conversation);
            else refreshHistory(conversation);
        }
        if (profilesSupported && !profiles.containsKey(peer)) submit(Commands.profileGet(peer));
    }

    /** Передаёт модели открытой беседы виртуальному списку. */
    private void paintConversation(String conversation) {
        ChatPage entry = page(conversation);
        messagePagingEnabled = false;
        submitTimeline(entry);
        if (entry.firstVisible < 0) {
            messagesList.post(() -> {
                scrollToLatest(false);
                messagePagingEnabled = true;
                fillMessageViewportIfNeeded(conversation);
            });
        } else {
            final int target = entry.firstVisible;
            final int offset = entry.topOffset;
            messagesList.post(() -> {
                messagesList.setSelectionFromTop(target, offset);
                messagePagingEnabled = true;
            });
        }
    }

    /** Короткая первая страница не должна оставлять сверху пустой экран. */
    private void fillMessageViewportIfNeeded(String conversation) {
        if (conversation.startsWith("pending:")) return;
        ChatPage entry = page(conversation);
        if (!entry.hasMore || entry.loading) return;
        if (messageListAdapter.getCount() <= messagesList.getChildCount() + 1) {
            loadOlder(conversation);
        }
    }

    /** Просит следующую страницу — более старую, чем всё, что уже есть. */
    private void loadOlder(String conversation) {
        ChatPage entry = page(conversation);
        if (entry.loading || !entry.hasMore) return;
        entry.loading = true;
        submit(Commands.history(conversation, HISTORY_PAGE, entry.oldest));
        if (entry.oldest == null) submit(Commands.callHistory(conversation));
    }

    private final Map<String,Runnable> callProbeTimeouts=new java.util.HashMap<>();
    private final Map<String,Long> peerTypingUntil = new java.util.HashMap<>();
    private final Map<String,Long> peerOnlineUntil = new java.util.HashMap<>();
    private final Runnable activityExpiry = this::refreshPeerActivity;
    private void refreshPeerActivity() {
        long now = SystemClock.elapsedRealtime();
        peerTypingUntil.values().removeIf(until -> until <= now);
        peerOnlineUntil.values().removeIf(until -> until <= now);
        ui.removeCallbacks(activityExpiry);
        long next = Long.MAX_VALUE;
        for (long until : peerOnlineUntil.values()) next = Math.min(next, until);
        for (long until : peerTypingUntil.values()) next = Math.min(next, until);
        if (next != Long.MAX_VALUE) ui.postDelayed(activityExpiry, next - now + 1);
        if (chatListAdapter != null) chatListAdapter.notifyDataSetChanged();
        if (currentPeer == null) return;
        boolean typing=peerTypingUntil.getOrDefault(currentPeer,0L)>now;
        boolean online=peerOnlineUntil.getOrDefault(currentPeer,0L)>now;
        TypingIndicator dots=findViewById(R.id.peer_typing_dots);
        dots.setColor(accentColor());dots.setVisibility(typing?View.VISIBLE:View.GONE);
        TextView label=findViewById(R.id.peer_state);
        label.setText(typing ? getString(R.string.typing) : online ? I18n.t("● В сети") : "");
        label.setTextColor(online && !typing && !"light".equals(themeName()) ? getColor(R.color.valanium_green) : mutedText());
        label.setContentDescription(label.getText());

    }

    private void updateConversationHeader(String peer) {
        Profile profile = profiles.get(peer);
        peerName.setText(nameWithEmblem(peer));
        applyAvatar(peerAvatar, profile, initials(displayName(peer)), peer);
        refreshPeerActivity();
    }

    private void editDisplayName(String device, boolean own) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(80)});
        input.setText(own ? (profiles.get(device) == null ? "" : profiles.get(device).displayName)
                : (directory.get(device) == null ? "" : optText(directory.get(device), "display_name")));
        ActionSheet panel = newSheet(getString(own ? R.string.display_name_title : R.string.contact_alias_title));
        panel.explanation(getString(own ? R.string.display_name_hint : R.string.contact_alias_hint));
        panel.input(input);
        panel.action(getString(R.string.profile_save), R.drawable.ic_messenger_check, () -> {
            try {
                JSONObject command = new JSONObject().put("type", own ? "profile_name" : "contact_name")
                        .put("name", input.getText().toString());
                if (!own) command.put("device", device);
                submit(command.toString());
            } catch (JSONException ignored) {}
        });
        panel.show();
    }

    private String displayName(String peer) {
        JSONObject local = directory.get(peer);
        if (local != null && !local.optString("display_name", "").isEmpty() && !local.isNull("display_name")) return local.optString("display_name");
        Profile profile = profiles.get(peer);
        if (profile != null && !profile.displayName.isEmpty()) return profile.displayName;
        return profile != null && !profile.chatCode.isEmpty() ? profile.chatCode : shortHex(peer);
    }

    /** Имя со значком владельца — тем самым, который он выбрал у себя. */
    private String nameWithEmblem(String peer) {
        return displayName(peer);
    }

    private String initials(String value) {
        if (value == null) return "--";
        String clean = value.replace("@", "").trim();
        if (clean.isEmpty()) return "--";
        // Unnamed peers are shown by chat code; "OBS" would give everyone the same letters.
        if (clean.matches("(?i)OBS-[A-Z0-9]{2}.*")) return clean.substring(4, 6).toUpperCase(Locale.ROOT);
        String[] words = clean.split("\\s+");
        if (words.length > 1) {
            return (words[0].substring(0, words[0].offsetByCodePoints(0, 1)) + words[1].substring(0, words[1].offsetByCodePoints(0, 1)))
                    .toUpperCase(Locale.ROOT);
        }
        return clean.substring(0, clean.offsetByCodePoints(0, Math.min(2, clean.codePointCount(0, clean.length())))).toUpperCase(Locale.ROOT);
    }

    private void applyAvatar(TextView view, Profile profile, String fallback) {
        applyAvatar(view, profile, fallback,
                profile != null && !TextUtils.isEmpty(profile.device) ? profile.device : fallback);
    }

    private void applyAvatar(TextView view, Profile profile, String fallback, String seed) {
        view.setTextColor(Color.WHITE);
        int tint = profile == null ? 0 : profileColor(profile.color);
        if (tint != 0 && Color.luminance(tint) > .3) view.setTextColor(0xff141418);
        if (profile == null || profile.avatarBase64.isEmpty()) {
            view.setText(fallback);
            view.setBackground(avatarPlaceholder(tint, seed));
            return;
        }
        try {
            byte[] bytes = Base64.decode(profile.avatarBase64, Base64.NO_WRAP);
            Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            view.setText("");
            view.setBackground(roundedAvatar(bitmap));
        } catch (RuntimeException error) {
            view.setText(fallback);
            view.setBackground(avatarPlaceholder(tint, seed));
        }
    }

    /** Скругление аватара: круг или квадрат со скруглением, как выбрано. */
    private float avatarRadius() {
        boolean square = squareAvatars != null && squareAvatars.isChecked();
        return square ? dp(10) : dp(999);
    }

    private GradientDrawable avatarPlaceholder() {
        return avatarPlaceholder(0);
    }

    /**
     * Подложка аватара, при желании — цветом профиля.
     *
     * Цвет достаётся именно подложке, а не буквам имени: тёмно-синие или
     * фиолетовые буквы на почти чёрном фоне читаются плохо, и половина палитры
     * оказалась бы негодной. Подложка заметна при любом цвете.
     */
    private GradientDrawable avatarPlaceholder(int tint) {
        return avatarPlaceholder(tint, "OB");
    }

    private void updateScrollToBottom(int firstVisible, int visibleCount, int totalCount) {
        boolean show = totalCount > 0 && firstVisible + visibleCount < totalCount - 1;
        if (show == (scrollToBottom.getVisibility() == View.VISIBLE)) return;
        if (show) {
            scrollToBottom.setVisibility(View.VISIBLE);
            scrollToBottom.setAlpha(0f);
            scrollToBottom.setTranslationX(dp(18));
            scrollToBottom.animate().alpha(1f).translationX(0f).setDuration(160).start();
        } else {
            scrollToBottom.animate().alpha(0f).translationX(dp(18)).setDuration(130)
                    .withEndAction(() -> scrollToBottom.setVisibility(View.GONE)).start();
        }
    }

    private void scrollToLatest(boolean smooth) {
        int last = messageListAdapter == null ? -1 : messageListAdapter.getCount() - 1;
        if (last < 0) return;
        if (smooth) messagesList.smoothScrollToPosition(last);
        else messagesList.setSelection(last);
        scrollToBottom.setVisibility(View.GONE);
    }

    private GradientDrawable avatarPlaceholder(int tint, String seed) {
        boolean light = "light".equals(themeName());
        int[][] palette = {
                {Color.rgb(139, 111, 246), Color.rgb(94, 79, 219)},
                {Color.rgb(255, 122, 84), Color.rgb(238, 74, 79)},
                {Color.rgb(255, 185, 82), Color.rgb(255, 132, 61)},
                {Color.rgb(80, 204, 171), Color.rgb(45, 153, 188)},
                {Color.rgb(92, 142, 247), Color.rgb(114, 89, 222)},
                {Color.rgb(230, 94, 177), Color.rgb(154, 81, 210)},
                {Color.rgb(64, 190, 222), Color.rgb(41, 121, 214)},
                {Color.rgb(158, 214, 92), Color.rgb(52, 168, 110)},
        };
        int index = Math.floorMod(seed == null ? 0 : seed.hashCode(), palette.length);
        int start = tint == 0 ? palette[index][0] : blend(tint, Color.WHITE, 0.78f);
        int end = tint == 0 ? palette[index][1] : blend(tint, Color.BLACK, 0.78f);
        GradientDrawable shape = new GradientDrawable();
        shape.setOrientation(GradientDrawable.Orientation.TL_BR);
        shape.setColors(new int[]{start, end});
        shape.setStroke(dp(1), light ? 0x22FFFFFF : 0x26FFFFFF);
        shape.setCornerRadius(avatarRadius());
        return shape;
    }

    /** Смешивает цвета: {@code amount} — доля первого. */
    private static int blend(int color, int onto, float amount) {
        return Color.rgb(
                Math.round(Color.red(color) * amount + Color.red(onto) * (1 - amount)),
                Math.round(Color.green(color) * amount + Color.green(onto) * (1 - amount)),
                Math.round(Color.blue(color) * amount + Color.blue(onto) * (1 - amount)));
    }

    /**
     * Аватар в выбранной форме.
     *
     * BitmapShader, а не обрезка самой картинки: форму меняют переключателем в
     * настройках, и перекодировать все аватары ради этого не нужно.
     */
    private android.graphics.drawable.Drawable roundedAvatar(Bitmap bitmap) {
        if (bitmap == null) throw new IllegalArgumentException("Invalid avatar image");
        return new AvatarDrawable(bitmap, avatarRadius());
    }

    /** Собирает пузырь и кладёт его и в ленту, и в кэш открытой беседы. */
    private void addBubble(String body, boolean outgoing) {
        addBubble(body, outgoing, System.currentTimeMillis());
    }

    private void addBubble(String body, boolean outgoing, long timestamp) {
        JSONObject content = parseContent(body);
        if ("read".equals(content.optString("type"))) {
            applyRead(content.optJSONArray("ids"));
            return;
        }
        long time = timestamp > 0 ? timestamp : System.currentTimeMillis();
        String conversation = conversations.get(currentPeer);
        if (currentPeer != null) {
            String pageKey = TextUtils.isEmpty(conversation)
                    ? pendingPageKey(currentPeer) : conversation;
            ChatPage entry = page(pageKey);
            TimelineItem separator = separatorForAppend(entry.timeline, time);
            if (separator != null) {
                entry.timeline.add(separator);
            }
            entry.timeline.add(TimelineItem.message(body, outgoing, time,
                    content.optString("id")));
            entry.loaded = true;
            regroupTimeline(entry.timeline);
            messagePagingEnabled = false;
            submitTimeline(entry);
        }
        messagesList.post(() -> {
            scrollToLatest(true);
            messagePagingEnabled = true;
        });
        if (outgoing && currentPeer != null) {
            updatePreview(currentPeer, body, true, time, false);
        }
    }

    /**
     * Собирает пузырь, но никуда его не вставляет.
     *
     * Узел хранится вместе с беседой в кэше и переиспользуется при возврате:
     * заново разбирать base64 фотографии на каждое переключение незачем.
     */
    private View buildBubble(String body, boolean outgoing) {
        return buildBubble(body, outgoing, currentPeer);
    }

    private View buildBubble(String body, boolean outgoing, String peer) {
        return buildBubble(body, outgoing, peer, 0);
    }

    private View buildBubble(String body, boolean outgoing, String peer, long timestamp) {
        return buildBubble(body, outgoing, peer, timestamp, false);
    }

    private View buildBubble(String body, boolean outgoing, String peer, long timestamp, boolean revealAttachment) {
        JSONObject content = parseContent(body);
        // Отметка о прочтении — не сообщение: она меняет галочки у уже
        // нарисованных пузырей и своего места в ленте не занимает.
        if ("read".equals(content.optString("type"))) {
            applyRead(content.optJSONArray("ids"));
            return null;
        }
        int maxWidth = Math.max(dp(150), getResources().getDisplayMetrics().widthPixels * messageWidthPercent() / 100);
        LinearLayout bubble = new LinearLayout(this);
        bubble.setOrientation(LinearLayout.VERTICAL);
        String id = content.optString("id");
        if (!id.isEmpty()) bubble.setTag(id);
        int horizontal = compactMessages.isChecked() ? 9 : 12;
        int vertical = compactMessages.isChecked() ? 6 : 8;
        bubble.setPadding(dp(horizontal), dp(vertical), dp(horizontal), dp(vertical));
        TextView messageText = null;
        bubble.setBackground(bubbleBackground(outgoing));
        bubble.setTag(R.id.self_colored_tag, Boolean.TRUE);

        JSONObject reply = content.optJSONObject("reply");
        if (reply != null && !reply.optString("text").isEmpty()) {
            bubble.addView(quoteView(reply.optString("text"), outgoing));
        }

        String rule = contentRule(content.optString("type"));
        if (!revealAttachment && !outgoing && rule != null && !permits(rule, peer)) {
            // Вместо тишины — заглушка: молча выброшенное вложение выглядело бы
            // как потерянное сообщение, и человек не понял бы, что сработала
            // его же настройка. Показать можно — решение остаётся за ним.
            bubble.addView(hiddenAttachment(body, peer, timestamp, bubble), new LinearLayout.LayoutParams(Math.min(maxWidth, dp(232)), -2));
        } else if ("voice".equals(content.optString("type"))) {
            bubble.addView(voiceRow(content, outgoing, maxWidth));
        } else if ("image".equals(content.optString("type"))) {
            try {
                String encoded = content.optString("data");
                String imageKey = content.optString("id");
                if (imageKey.isEmpty()) imageKey = Integer.toHexString(encoded.hashCode());
                Bitmap bitmap = messageThumbnail(imageKey, encoded);
                if (bitmap == null) throw new IllegalArgumentException("bad image");
                ImageView image = new ImageView(this);
                image.setAdjustViewBounds(true);
                image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                image.setImageBitmap(bitmap);
                image.setMaxWidth(maxWidth);
                image.setMaxHeight(dp(420));
                image.setLayoutParams(new LinearLayout.LayoutParams(Math.min(maxWidth, dp(330)), LinearLayout.LayoutParams.WRAP_CONTENT));
                GradientDrawable imageShape = new GradientDrawable();
                imageShape.setColor(Color.TRANSPARENT);
                imageShape.setCornerRadius(dp(Math.max(10, bubbleRadiusDp() - 4)));
                image.setBackground(imageShape);
                image.setClipToOutline(true);
                image.setContentDescription(I18n.t("Открыть изображение"));
                image.setFocusable(true);
                image.setTag(R.id.message_image_tag, bitmap);
                image.setOnClickListener(v -> {
                    try {
                        byte[] fullBytes = Base64.decode(encoded, Base64.NO_WRAP);
                        Bitmap full = BitmapFactory.decodeByteArray(fullBytes, 0, fullBytes.length);
                        Bitmap original = full == null ? bitmap : full;
                        new PhotoViewer(this, original, () -> openEditor(original, false, peer)).show();
                    } catch (RuntimeException error) {
                        new PhotoViewer(this, bitmap, () -> openEditor(bitmap, false, peer)).show();
                    }
                });
                bubble.setPadding(dp(4), dp(4), dp(4), dp(6));
                bubble.addView(image);
            } catch (RuntimeException ignored) {
                TextView failed = new TextView(this); failed.setText(I18n.t("Не удалось открыть фото")); failed.setTextColor(Color.GRAY); bubble.addView(failed);
            }
        } else {
            TextView text = new TextView(this);
            text.setText(content.optString("text", body));
            text.setTypeface(getResources().getFont(R.font.inter_regular));
            text.setTextColor(outgoing
                    ? outgoingText()
                    : themeText());
            text.setTag(R.id.base_text_size_tag, (float) messageTextSp());
            text.setTextSize(messageTextSp() * (interfaceScale.getProgress() + 85) / 100f);
            text.setMaxWidth(maxWidth);
            text.setIncludeFontPadding(false);
            text.setLineSpacing(0, 1.05f);
            // The body must measure independently of the delivery label.
            messageText = text;
            text.setLayoutParams(new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));
            bubble.addView(text);
        }
        if (timestamp > 0 || (outgoing && !id.isEmpty())) {
            TextView delivery = new TextView(this);
            String time = timestamp > 0 ? new SimpleDateFormat("HH:mm", Locale.getDefault())
                    .format(new Date(normalizeTimestamp(timestamp))) : "";
            int color = outgoing ? outgoingMeta() : mutedText();
            delivery.setTextColor(color);
            delivery.setTypeface(getResources().getFont(R.font.inter_regular));
            delivery.setTextSize(10);
            delivery.setMaxWidth(maxWidth);
            delivery.setIncludeFontPadding(false);
            delivery.setTag(R.id.base_text_size_tag, 10f);
            delivery.setText(time);
            if (outgoing && !id.isEmpty()) {
                delivery.setTag("delivery");
                boolean read = readIds.contains(id);
                String state = deliveryStates.get(deliveryKey(conversations.get(peer), id));
                read = read || "read".equals(state);
                String label = DeliveryStatus.label(state, deliveryOnline, read);
                if (read || "delivered".equals(state)) {
                    delivery.setText(time + "  " + (read ? I18n.t("Прочитано") : I18n.t("Доставлено")));
                }
                delivery.setContentDescription((time + " " + label).trim());
                int icon = read ? R.drawable.ic_messenger_check
                        : "delivered".equals(state) ? R.drawable.ic_double_tick
                        : "accepted".equals(state) ? R.drawable.ic_single_tick
                        : state == null || "queued".equals(state) || "sending".equals(state)
                                ? R.drawable.ic_clock : 0;
                if (icon != 0) {
                    Drawable status = getDrawable(icon).mutate();
                    status.setTint(color);
                    int size = dp(11);
                    status.setBounds(0, 0, size, size);
                    delivery.setCompoundDrawablesRelative(null, null, status, null);
                    delivery.setCompoundDrawablePadding(dp(2));
                    delivery.setTooltipText(label);
                } else {
                    // Failures and unknown states must remain visible without a gesture.
                    delivery.setText((time + "  " + label).trim());
                }
            }
            if (messageText != null) {
                bubble.removeView(messageText);
                bubble.addView(new MessageLine(this, messageText, delivery, maxWidth, dp(7)),
                        new LinearLayout.LayoutParams(-2, -2));
            } else {
                LinearLayout.LayoutParams meta = new LinearLayout.LayoutParams(-2, -2);
                meta.gravity = Gravity.END;
                meta.topMargin = dp(3);
                if ("image".equals(content.optString("type"))) meta.setMarginEnd(dp(10));
                bubble.addView(delivery, meta);
            }
        }

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.gravity = outgoing ? Gravity.END : Gravity.START;
        params.bottomMargin = dp(6);
        params.leftMargin = outgoing ? dp(48) : 0;
        params.rightMargin = outgoing ? 0 : dp(48);
        bubble.setLayoutParams(params);

        bubble.setOnClickListener(view -> showMessageMenu(body, outgoing, peer));
        bubble.setOnLongClickListener(view -> {
            view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            showMessageMenu(body, outgoing, peer);
            return true;
        });
        // Leave the text and status exposed to TalkBack as children.
        if (messageText == null) bubble.setContentDescription(I18n.t("Сообщение. Нажмите для действий"));
        return bubble;
    }

    /** Декодирует только экранное превью и держит ограниченное число таких Bitmap. */
    private Bitmap messageThumbnail(String key, String encoded) {
        Bitmap cached = messageThumbnails.get(key);
        if (cached != null && !cached.isRecycled()) return cached;
        byte[] bytes = Base64.decode(encoded, Base64.NO_WRAP);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        int target = Math.max(dp(220), Math.min(dp(420),
                getResources().getDisplayMetrics().widthPixels));
        int sample = 1;
        while (bounds.outWidth / (sample * 2) >= target
                && bounds.outHeight / (sample * 2) >= target) {
            sample *= 2;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        Bitmap decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (decoded != null) messageThumbnails.put(key, decoded);
        return decoded;
    }

    /** Цитата над телом сообщения. */
    private View quoteView(String quoted, boolean outgoing) {
        LinearLayout quote = new LinearLayout(this);
        quote.setOrientation(LinearLayout.VERTICAL);
        quote.setBackgroundResource(R.drawable.quote_block);
        quote.setPadding(dp(9), dp(6), dp(9), dp(6));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(6);
        quote.setLayoutParams(params);

        int ink = outgoing ? outgoingMeta() : ("light".equals(themeName()) ? Color.rgb(91, 83, 105) : Color.LTGRAY);

        TextView caption = new TextView(this);
        caption.setText(R.string.reply_to);
        caption.setTextColor(ink);
        caption.setTextSize(9);
        quote.addView(caption);

        TextView body = new TextView(this);
        body.setText(quoted);
        body.setTextColor(ink);
        body.setTextSize(11);
        body.setMaxLines(2);
        body.setEllipsize(android.text.TextUtils.TruncateAt.END);
        quote.addView(body);
        return quote;
    }

    private void onDeleted(JSONObject event) {
        String conversation = event.optString("conversation");
        JSONArray ids = event.optJSONArray("ids");
        if (ids == null) return;
        ChatPage entry = pages.get(conversation);
        for (int i = 0; i < ids.length(); i++) {
            String id = ids.optString(i);
            if (entry != null) {
                entry.timeline.removeIf(item -> id.equals(item.id));
                if (pickingMessages && conversation.equals(conversations.get(currentPeer))) selectedItems.remove(id);
            }
        }
        if (entry != null) {
            normalizeSeparators(entry.timeline);
            regroupTimeline(entry.timeline);
            if (conversation.equals(conversations.get(currentPeer))) {
                submitTimeline(entry);
                if (pickingMessages) {
                    if (selectedItems.isEmpty()) finishPicking(); else updatePicked();
                }
            }
        }
    }

    private void onConversationCleared(JSONObject event) {
        String conversation = event.optString("conversation");
        if (pickingMessages && conversation.equals(conversations.get(currentPeer))) finishPicking();
        pages.remove(conversation);
        previews.remove(peerOf(conversation));
        if (event.optBoolean("forgotten")) {
            String peer = peerOf(conversation);
            if (peer != null) conversations.remove(peer);
            if (peer != null && peer.equals(currentPeer)) {
                currentPeer = null;
                show(screenChat);
            }
            renderPeers();
            toast(I18n.t("Чат удалён"));
        } else {
            if (conversation.equals(conversations.get(currentPeer))) {
                messageListAdapter.submit(java.util.Collections.emptyList());
            }
            renderPeers();
            toast(I18n.t("Переписка очищена"));
        }
    }

    // --- меню сообщения -------------------------------------------------------

    private String replyId;
    private String replyText;

    private java.util.List<SwipeMessageLayout.Action> messageActions(String body, boolean outgoing, String peer) {
        JSONObject content = parseContent(body);
        String id = content.optString("id");
        String type = content.optString("type");
        String text = content.optString("text");
        String quote = !text.isEmpty() ? text : "image".equals(type) ? I18n.t("Фото") : I18n.t("Голосовое сообщение");
        java.util.List<SwipeMessageLayout.Action> actions = new ArrayList<>();
        if (!id.isEmpty()) {
            actions.add(new SwipeMessageLayout.Action(I18n.t("Ответить"), R.drawable.ic_reply, () -> { setReply(id, quote); focusComposer(); }));
            actions.add(new SwipeMessageLayout.Action(I18n.t("Реакция"), R.drawable.ic_heart, () -> chooseMessageReaction(peer, id, quote)));
        }
        if (!text.isEmpty()) actions.add(new SwipeMessageLayout.Action(I18n.t("Копировать"), R.drawable.ic_copy, () -> copyToClipboard(text, I18n.t("Скопировано"))));
        if ((outgoing || contentRule(type) == null || permits(contentRule(type), peer))
                && ("text".equals(type) || "image".equals(type) || "voice".equals(type)))
            actions.add(new SwipeMessageLayout.Action(I18n.t("Переслать"), R.drawable.ic_forward, () -> forwardMessage(body)));
        String conversation = conversations.get(peer);
        if (!id.isEmpty() && !TextUtils.isEmpty(conversation)) {
            if (outgoing && "text".equals(type)) actions.add(new SwipeMessageLayout.Action(I18n.t("Редактировать"), R.drawable.ic_edit, () -> editMessage(conversation, id, body)));
            actions.add(new SwipeMessageLayout.Action(I18n.t("Удалить"), R.drawable.ic_delete, () -> chooseMessageDeletion(conversation, id, outgoing)));
        }
        return actions;
    }

    private void toggleSelection(String id, boolean chats) {
        if (!chats) {
            if (TextUtils.isEmpty(id)) return;
            if (!selectedItems.add(id)) selectedItems.remove(id);
            if (selectedItems.isEmpty()) { finishPicking(); return; }
            if (!pickingMessages) {
                pickingMessages = true;
                composer.clearFocus();
                ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                        .hideSoftInputFromWindow(composer.getWindowToken(), 0);
                findViewById(R.id.thread_header).setVisibility(View.GONE);
                findViewById(R.id.composer_row).setVisibility(View.GONE);
                findViewById(R.id.reply_bar).setVisibility(View.GONE);
                View bar = findViewById(R.id.pick_bar);
                bar.setVisibility(View.VISIBLE);
                if (motionEnabled()) {
                    bar.setAlpha(0f);
                    bar.setTranslationY(dp(6));
                    bar.animate().alpha(1f).translationY(0).setDuration(150).start();
                }
            }
            updatePicked();
            return;
        }
        if (selectionMode == null) {
            selectingChats = true;
            selectionMode = startActionMode(new android.view.ActionMode.Callback() {
                public boolean onCreateActionMode(android.view.ActionMode mode, android.view.Menu menu) {
                    android.view.MenuItem pin = menu.add(0, 1, 0, I18n.t("Закрепить / открепить"));
                    pin.setIcon(R.drawable.ic_pin);
                    pin.setIconTintList(ColorStateList.valueOf(themeText()));
                    pin.setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS);
                    android.view.MenuItem delete = menu.add(0, 2, 1, I18n.t("Удалить у себя"));
                    delete.setIcon(R.drawable.ic_delete);
                    delete.setIconTintList(ColorStateList.valueOf(getColor(R.color.valanium_danger)));
                    delete.setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS);
                    return true;
                }
                public boolean onPrepareActionMode(android.view.ActionMode mode, android.view.Menu menu) { return false; }
                public boolean onActionItemClicked(android.view.ActionMode mode, android.view.MenuItem item) {
                    if (item.getItemId() == 1) {
                        Set<String> pins = pinnedChats();
                        if (pins.containsAll(selectedItems)) pins.removeAll(selectedItems); else pins.addAll(selectedItems);
                        appearancePreferences.edit().putStringSet("pinned_chats:" + myDeviceHex, pins).apply();
                        mode.finish();
                    } else {
                        List<String> threads = new ArrayList<>();
                        for (String selected : selectedItems) {
                            String thread = conversations.get(selected);
                            if (!TextUtils.isEmpty(thread)) threads.add(thread);
                        }
                        confirmDeletion(I18n.t("Удалить у себя") + " · " + threads.size(),
                                R.string.delete_mine_hint, () -> {
                                    for (String thread : threads) submit(Commands.deleteConversation(thread));
                                    mode.finish();
                                });
                    }
                    return true;
                }
                public void onDestroyActionMode(android.view.ActionMode mode) {
                    selectionMode = null;
                    selectingChats = false;
                    selectedItems.clear();
                    refreshSelectionRows();
                }
            });
        }
        if (selectionMode == null) return;
        if (!selectedItems.add(id)) selectedItems.remove(id);
        if (selectedItems.isEmpty()) { selectionMode.finish(); return; }
        selectionMode.setTitle(getString(R.string.pick_count, selectedItems.size()));
        refreshSelectionRows();
    }

    private List<TimelineItem> pickedMessages() {
        List<TimelineItem> items = new ArrayList<>();
        for (int i = 0; i < messageListAdapter.getCount(); i++) {
            TimelineItem item = messageListAdapter.getItem(i);
            if (!item.separator && selectedItems.contains(item.id)) items.add(item);
        }
        return items;
    }

    private void updatePicked() {
        ((TextView) findViewById(R.id.pick_count)).setText(getString(R.string.pick_count, selectedItems.size()));
        boolean copy = false, forward = true;
        for (TimelineItem item : pickedMessages()) {
            JSONObject content = parseContent(item.body);
            if (!content.optString("text").isEmpty()) copy = true;
            String type = content.optString("type"), rule = contentRule(type);
            if (!("text".equals(type) || "image".equals(type) || "voice".equals(type))
                    || (!item.outgoing && rule != null && !permits(rule, currentPeer))) forward = false;
        }
        for (int id : new int[]{R.id.pick_cancel, R.id.pick_forward, R.id.pick_copy, R.id.pick_delete}) {
            ImageView button = findViewById(id);
            boolean enabled = id == R.id.pick_copy ? copy : id == R.id.pick_forward ? forward
                    : id != R.id.pick_delete || !TextUtils.isEmpty(conversations.get(currentPeer));
            button.setEnabled(enabled);
            button.setAlpha(enabled ? 1f : .32f);
            button.setImageTintList(ColorStateList.valueOf(id == R.id.pick_delete
                    ? ("light".equals(themeName()) ? 0xffc02b42 : getColor(R.color.valanium_danger)) : themeText()));
        }
        messageListAdapter.notifyDataSetChanged();
    }

    private void copyPicked() {
        StringBuilder text = new StringBuilder();
        for (TimelineItem item : pickedMessages()) {
            String line = parseContent(item.body).optString("text");
            if (line.isEmpty()) continue;
            if (text.length() > 0) text.append("\n");
            text.append(line);
        }
        if (text.length() > 0) copyToClipboard(text.toString(), I18n.t("Скопировано"));
        finishPicking();
    }

    private void forwardPicked() {
        List<String> bodies = new ArrayList<>();
        for (TimelineItem item : pickedMessages()) bodies.add(item.body);
        forwardMessages(bodies);
    }

    private void deletePicked() {
        List<String> ids = new ArrayList<>(selectedItems);
        String conversation = conversations.get(currentPeer);
        if (TextUtils.isEmpty(conversation)) return;
        confirmDeletion(getString(R.string.delete_mine) + " · " + ids.size(), R.string.delete_mine_hint, () -> {
            for (String selected : ids) submit(Commands.deleteMessage(conversation, selected, false));
            finishPicking();
        });
    }

    private void finishPicking() {
        pickingMessages = false;
        selectedItems.clear();
        findViewById(R.id.thread_header).setVisibility(View.VISIBLE);
        findViewById(R.id.composer_row).setVisibility(View.VISIBLE);
        findViewById(R.id.reply_bar).setVisibility(replyId == null ? View.GONE : View.VISIBLE);
        findViewById(R.id.pick_bar).setVisibility(View.GONE);
        messageListAdapter.notifyDataSetChanged();
    }

    private void refreshSelectionRows() {
        if (messageListAdapter != null) messageListAdapter.notifyDataSetChanged();
        if (chatListAdapter != null) renderPeers();
    }

    private void showMessageMenu(String body, boolean outgoing, String peer) {
        java.util.List<SwipeMessageLayout.Action> actions = messageActions(body, outgoing, peer);
        String selectable = parseContent(body).optString("id");
        if (!selectable.isEmpty()) {
            actions.add(Math.min(1, actions.size()),
                    new SwipeMessageLayout.Action(I18n.t("Выбрать"), R.drawable.ic_messenger_check, () -> toggleSelection(selectable, false)));
        }
        if (actions.isEmpty()) return;
        ActionSheet panel = newSheet(getString(R.string.sheet_actions));
        if (!selectable.isEmpty()) {
            JSONObject content = parseContent(body);
            String text = content.optString("text");
            String quote = !text.isEmpty() ? text : "image".equals(content.optString("type"))
                    ? I18n.t("Фото") : I18n.t("Голосовое сообщение");
            addReactions(panel, peer, selectable, quote);
        }
        for (SwipeMessageLayout.Action action : actions) {
            if (action.icon == R.drawable.ic_heart) continue;
            if (action.icon == R.drawable.ic_delete) panel.divider();
            panel.action(action.label, action.icon, action.run);
        }
        panel.show();
    }

    private ActionSheet newSheet(String title) {
        if (sheet != null) sheet.dismiss();
        ActionSheet next = new ActionSheet(this, title, themeText(), accentForLabel(), mutedText(),
                "light".equals(themeName()));
        next.setOnDismissListener(dialog -> { if (sheet == next) sheet = null; });
        sheet = next;
        return next;
    }

    private void focusComposer() {
        composer.requestFocus();
        // Dismissing a panel returns window focus asynchronously. IME requests before it are lost.
        if (composer.hasWindowFocus()) {
            showComposerKeyboard();
            return;
        }
        composer.getViewTreeObserver().addOnWindowFocusChangeListener(
                new android.view.ViewTreeObserver.OnWindowFocusChangeListener() {
                    @Override public void onWindowFocusChanged(boolean focused) {
                        if (!focused) return;
                        composer.getViewTreeObserver().removeOnWindowFocusChangeListener(this);
                        showComposerKeyboard();
                    }
                });
    }

    private void showComposerKeyboard() {
        composer.post(() -> {
            if (composer.isShown() && composer.hasFocus() && composer.hasWindowFocus())
                ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
                        .showSoftInput(composer, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
        });
    }

    private void chooseMessageReaction(String peer, String id, String quote) {
        ActionSheet panel = newSheet(I18n.t("Реакция"));
        addReactions(panel, peer, id, quote);
        panel.show();
    }

    private void addReactions(ActionSheet panel, String peer, String id, String quote) {
        panel.reactions(new String[]{"❤️", "👍", "😂", "🔥", "😮", "😢"}, emoji -> {
            String body = encodeReply("text", logicalId(), emoji, id, quote);
            submit(Commands.send(peer, body));
            if (peer.equals(currentPeer)) addBubble(body, true);
        });
    }

    private void forwardMessage(String body) {
        forwardMessages(java.util.Collections.singletonList(body));
    }

    private void forwardMessages(List<String> bodies) {
        java.util.List<String> peers = new ArrayList<>(conversations.keySet());
        peers.removeIf(peer -> { JSONObject entry = directory.get(peer);
            return entry != null && "blocked".equals(entry.optString("standing")); });
        if (peers.isEmpty()) { toast(I18n.t("Сначала откройте чат с получателем")); return; }
        String[] labels = new String[peers.size()];
        for (int i = 0; i < peers.size(); i++) labels[i] = displayName(peers.get(i));
        ActionSheet panel = newSheet(I18n.t("Переслать в чат"));
        panel.options(labels, -1, which -> {
            String peer = peers.get(which);
            try {
                for (String body : bodies) {
                    JSONObject copy = new JSONObject(parseContent(body).toString());
                    copy.put("id", logicalId());
                    copy.remove("reply");
                    copy.put("forwarded", true);
                    String fresh = CONTENT_PREFIX + copy;
                    submit(Commands.send(peer, fresh));
                    if (peer.equals(currentPeer)) addBubble(fresh, true);
                }
                if (pickingMessages) finishPicking();
                toast(I18n.t("Добавлено в очередь отправки"));
            } catch (JSONException error) { toast(I18n.t("Не удалось переслать сообщение")); }
        });
        panel.show();
    }

    private void editMessage(String conversation, String id, String body) {
        EditText input = new EditText(this);
        input.setText(parseContent(body).optString("text"));
        input.setSelection(input.length());
        input.setPadding(dp(20), dp(12), dp(20), dp(12));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(I18n.t("Редактировать сообщение"))
                .setView(input).setPositiveButton(I18n.t("Сохранить"), null)
                .setNegativeButton(R.string.cancel, null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            if (input.getText().toString().trim().isEmpty()) { input.setError(I18n.t("Введите текст")); return; }
            try {
                JSONObject content = new JSONObject(parseContent(body).toString());
                content.put("text", input.getText().toString().trim());
                submit(Commands.editMessage(conversation, id, CONTENT_PREFIX + content));
                dialog.dismiss(); focusComposer();
            } catch (Exception error) { toast(I18n.t("Не удалось сохранить правку")); }
        }));
        dialog.show(); input.requestFocus();
        dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
    }

    private void chooseMessageDeletion(String conversation, String id, boolean outgoing) {
        String[] labels = outgoing ? new String[]{getString(R.string.delete_mine), getString(R.string.delete_both)}
                : new String[]{getString(R.string.delete_mine)};
        ActionSheet panel = newSheet(I18n.t("Удалить сообщение?"));
        for (int i = 0; i < labels.length; i++) {
            boolean both = i == 1;
            String label = labels[i];
            panel.action(label, R.drawable.ic_delete, () -> confirmDeletion(label,
                    both ? R.string.delete_both_hint : R.string.delete_mine_hint,
                    () -> submit(Commands.deleteMessage(conversation, id, both))));
        }
        panel.show();
    }

    private void confirmDeletion(String title, int hint, Runnable remove) {
        ActionSheet panel = newSheet(title);
        panel.explanation(getString(hint));
        panel.action(getString(R.string.delete), R.drawable.ic_delete, remove);
        panel.show();
    }

    private void onEdited(JSONObject event) {
        String conversation = event.optString("conversation"), id = event.optString("id");
        ChatPage entry = pages.get(conversation);
        if (entry == null) return;
        for (int i = 0; i < entry.timeline.size(); i++) {
            TimelineItem item = entry.timeline.get(i);
            if (!item.separator && id.equals(item.id)) {
                TimelineItem replacement = TimelineItem.message(event.optString("body"), item.outgoing, item.timestamp, id);
                replacement.bottomMarginDp = item.bottomMarginDp;
                entry.timeline.set(i, replacement);
            }
        }
        if (conversation.equals(conversations.get(currentPeer))) submitTimeline(entry);
    }

    private void setReply(String id, String text) {
        replyId = id;
        replyText = text;
        View bar = findViewById(R.id.reply_bar);
        bar.setVisibility(id == null ? View.GONE : View.VISIBLE);
        if (id != null) {
            ((TextView) findViewById(R.id.reply_text)).setText(getString(R.string.reply_to) + ": " + text);
        }
    }

    // --- профиль собеседника ---------------------------------------------------

    private void showPeerCard(String device) {
        Profile profile = profiles.get(device);
        JSONObject entry = directory.get(device);
        String standing = entry == null ? "" : entry.optString("standing");

        ActionSheet panel = newSheet(getString(R.string.profile));
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(12), dp(6), dp(12), dp(12));
        TextView avatar = new TextView(this);
        avatar.setGravity(Gravity.CENTER);
        avatar.setTextSize(20);
        avatar.setLayoutParams(new LinearLayout.LayoutParams(dp(64), dp(64)));
        applyAvatar(avatar, profile, initials(displayName(device)), device);
        if (profile != null && !profile.avatarBase64.isEmpty()) {
            avatar.setContentDescription(I18n.t("Открыть аватар собеседника"));
            avatar.setOnClickListener(v -> showBase64Photo(profile.avatarBase64));
        }
        header.addView(avatar);

        LinearLayout identity = new LinearLayout(this);
        identity.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams identityParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        identityParams.leftMargin = dp(14);
        identity.setLayoutParams(identityParams);
        TextView name = peerCardText(displayName(device), 17, themeText());
        name.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        identity.addView(name);
        if (profile != null && !profile.displayName.isEmpty() && !profile.displayName.equals(displayName(device))) {
            TextView original = peerCardText(profile.displayName, 12, mutedText());
            original.setMaxLines(2);
            original.setEllipsize(TextUtils.TruncateAt.END);
            identity.addView(original);
        }
        String code = profile == null ? "" : profile.chatCode;
        if (!code.isEmpty() && !code.equals(displayName(device)))
            identity.addView(peerCardText(code, 13, mutedText()));
        String relation = standingLabel(standing);
        if (!shortHex(device).equals(displayName(device))) relation += " · " + shortHex(device);
        identity.addView(peerCardText(relation, 12, mutedText()));
        header.addView(identity);
        panel.content(header);
        panel.divider();
        panel.action(getString(R.string.contact_alias_title), R.drawable.ic_edit, () -> editDisplayName(device, false));
        int count = conversationImages(device).size();
        if (count > 0) panel.action(I18n.t("Фото в диалоге · ") + count, R.drawable.ic_messenger_photo,
                () -> showMediaGallery(device));
        panel.action(getString(R.string.verify_keys), R.drawable.ic_shield, () -> submit(Commands.verify(device)));
        boolean isContact = "contact".equals(standing);
        if (!"blocked".equals(standing)) {
            panel.action(getString(isContact ? R.string.remove_contact : R.string.add_contact),
                    R.drawable.ic_messenger_person,
                    () -> submit(Commands.directorySet(device, isContact ? "approved" : "contact")));
        }
        panel.action(I18n.t("Ещё"), R.drawable.ic_settings, () -> showPeerActions(device));
        panel.show();
    }

    private TextView peerCardText(String value, int sp, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(color);
        return view;
    }

    private List<Bitmap> conversationImages(String device) {
        List<Bitmap> images = new ArrayList<>();
        String conversation = conversations.get(device);
        ChatPage page = TextUtils.isEmpty(conversation) ? null : pages.get(conversation);
        if (page == null) return images;
        for (TimelineItem item : page.timeline) {
            if (item.separator) continue;
            JSONObject content = parseContent(item.body);
            if (!"image".equals(content.optString("type"))) continue;
            String encoded = content.optString("data");
            String key = content.optString("id");
            if (key.isEmpty()) key = Integer.toHexString(encoded.hashCode());
            try {
                Bitmap thumbnail = messageThumbnail(key, encoded);
                if (thumbnail != null) images.add(thumbnail);
            } catch (RuntimeException ignored) {}
        }
        return images;
    }

    private void showMediaGallery(String device) {
        List<Bitmap> images = conversationImages(device);
        if (images.isEmpty()) {
            toast(I18n.t("В открытой истории пока нет фотографий"));
            return;
        }
        android.widget.GridLayout grid = new android.widget.GridLayout(this);
        int columns = Math.min(3, images.size());
        grid.setColumnCount(columns);
        grid.setPadding(dp(6), dp(6), dp(6), dp(6));
        int available = Math.min(dp(540), getResources().getDisplayMetrics().widthPixels) - dp(92);
        int side = Math.min(dp(columns == 1 ? 220 : 150), available / columns);
        for (Bitmap bitmap : images) {
            ImageView image = new ImageView(this);
            image.setImageBitmap(bitmap);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setContentDescription(I18n.t("Открыть фотографию"));
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(Color.TRANSPARENT);
            shape.setCornerRadius(dp(12));
            image.setBackground(shape);
            image.setClipToOutline(true);
            android.widget.GridLayout.LayoutParams params =
                    new android.widget.GridLayout.LayoutParams();
            params.width = side;
            params.height = side;
            params.setMargins(dp(3), dp(3), dp(3), dp(3));
            image.setLayoutParams(params);
            image.setOnClickListener(v -> new PhotoViewer(this, bitmap).show());
            grid.addView(image);
        }
        LinearLayout galleryRoot = new LinearLayout(this);
        galleryRoot.setGravity(Gravity.CENTER_HORIZONTAL);
        galleryRoot.addView(grid);
        ActionSheet panel = newSheet(I18n.t("Фото · ") + images.size());
        panel.content(galleryRoot);
        panel.show();
    }

    private String standingLabel(String standing) {
        switch (standing) {
            case "contact": return I18n.t("в контактах");
            case "approved": return I18n.t("запрос принят");
            case "pending": return I18n.t("ждёт вашего решения");
            case "blocked": return I18n.t("заблокирован");
            default: return I18n.t("не в контактах");
        }
    }

    private void showPeerActions(String device) {
        String conversation = conversations.get(device);
        ActionSheet panel = newSheet(displayName(device));
        panel.action(I18n.t("Восстановить доставку"), R.drawable.ic_network, () ->
                confirm(I18n.t("Восстановить доставку?"),
                        I18n.t("Будет создан новый защищённый канал с тем же собеседником. Аккаунт и история сохранятся. Непрочитанные старые сообщения может потребоваться отправить повторно."),
                        () -> { try { submit(new JSONObject().put("type","repair_channel").put("recipient_device",device).toString()); } catch (JSONException ignored) {} }));
        panel.divider();
        panel.action(getString(R.string.clear_chat), R.drawable.ic_delete, () ->
                confirm(I18n.t("Очистить переписку?"),
                        I18n.t("Сообщения исчезнут с этого устройства. У собеседника они останутся."),
                        () -> { if (conversation != null) submit(Commands.clearConversation(conversation)); }));
        panel.action(getString(R.string.delete_chat), R.drawable.ic_delete, () ->
                confirm(I18n.t("Удалить чат?"),
                        I18n.t("Переписка и сама беседа исчезнут с этого устройства."),
                        () -> { if (conversation != null) submit(Commands.deleteConversation(conversation)); }));
        panel.action(getString(R.string.block), R.drawable.ic_messenger_lock, () ->
                confirm(I18n.t("Заблокировать?"),
                        I18n.t("Его сообщения перестанут приходить и не будут сохраняться."),
                        () -> submit(Commands.directorySet(device, "blocked"))));
        panel.show();
    }

    /** Подтверждение необратимого действия. */
    private void confirm(String title, String detail, Runnable onYes) {
        ActionSheet panel = newSheet(title);
        panel.explanation(detail);
        panel.action(I18n.t("Да"), R.drawable.ic_messenger_check, onYes);
        panel.action(getString(R.string.cancel), R.drawable.ic_sheet_close, () -> {});
        panel.show();
    }

    /**
     * Строка голосового: кнопка, полоса и время.
     *
     * Проигрыватель собран вручную, а не через системные контролы: те тянут
     * свою вёрстку, которая не подчиняется ни теме, ни скруглению пузыря.
     */
    private View voiceRow(JSONObject content, boolean outgoing, int maxWidth) {
        int tint = outgoing
                ? outgoingText()
                : themeText();

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(Math.min(maxWidth, dp(216)), -2));

        android.widget.ImageButton play = new android.widget.ImageButton(this);
        play.setImageResource(R.drawable.ic_messenger_play);
        play.setImageTintList(ColorStateList.valueOf(tint));
        play.setContentDescription(getString(R.string.play_clip));
        play.setPadding(dp(9), dp(9), dp(9), dp(9));
        play.setStateListAnimator(null);
        play.setBackground(null);
        play.setLayoutParams(new LinearLayout.LayoutParams(dp(44), dp(44)));

        VoiceProgress track = new VoiceProgress(this, tint);
        track.bind(content);
        LinearLayout.LayoutParams trackParams = new LinearLayout.LayoutParams(0, dp(30), 1f);
        trackParams.setMarginStart(dp(10));
        trackParams.setMarginEnd(dp(10));
        track.setLayoutParams(trackParams);

        int seconds = content.optInt("duration");
        TextView time = new TextView(this);
        time.setText(clock(seconds));
        time.setTextColor(tint);
        time.setTextSize(11);
        time.setTag(R.id.base_text_size_tag, 11f);
        time.setAlpha(.75f);

        // На кнопке висит способ запустить именно это голосовое. Так следующее
        // находится обходом ленты, а не по номеру, выданному при сборке.
        play.setTag(R.id.voice_starter_tag,
                (Runnable) () -> playVoice(content, play, track, time, seconds));
        // Обычный tag связывает видимую кнопку с моделью сообщения. После
        // виртуализации соседнее голосовое может ещё не иметь View.
        play.setTag(content.optString("id"));
        play.setOnClickListener(v -> playVoice(content, play, track, time, seconds));
        row.addView(play);
        row.addView(track);
        row.addView(time, new LinearLayout.LayoutParams(-2, -2));
        return row;
    }

    private void playVoice(JSONObject content, android.widget.ImageButton play, VoiceProgress track,
            TextView time, int seconds) {
        boolean stop = play == activeVoiceButton;
        stopVoicePlayback();
        if (stop) return;
        File file = null;
        try {
            byte[] bytes = Base64.decode(content.optString("data"), Base64.NO_WRAP);
            // Расширение по mime: ПК записывает Opus в WebM, телефон — AAC в MP4,
            // и оба должны открываться на обеих сторонах.
            String extension = content.optString("mime").contains("webm") ? ".webm"
                    : content.optString("mime").contains("ogg") ? ".ogg" : ".m4a";
            file = File.createTempFile("play-", extension, getCacheDir());
            try (FileOutputStream output = new FileOutputStream(file)) {
                output.write(bytes);
            }
            MediaPlayer player = new MediaPlayer();
            voicePlayer = player;
            player.setDataSource(file.getAbsolutePath());
            player.prepare();
            activeVoiceButton = play;
            play.setImageResource(R.drawable.ic_pause);
            play.setContentDescription(getString(R.string.stop_clip));

            Runnable progress = new Runnable() {
                @Override public void run() {
                    if (voicePlayer != player) return;
                    int total = player.getDuration() > 0 ? player.getDuration() : seconds * 1000;
                    if (total > 0) track.setProgress(player.getCurrentPosition() * 1000 / total);
                    time.setText(clock(player.getCurrentPosition() / 1000));
                    ui.postDelayed(this, 120);
                }
            };
            resetVoiceControls = () -> {
                ui.removeCallbacks(progress);
                play.setImageResource(R.drawable.ic_messenger_play);
                play.setContentDescription(getString(R.string.play_clip));
                track.setProgress(0);
                time.setText(clock(seconds));
            };
            player.setOnCompletionListener(done -> {
                if (voicePlayer != done) return;
                stopVoicePlayback();
                // Следующее — только если о нём просили и оно есть.
                if (chatPreference("voice_autoplay", false)) {
                    Runnable next = nextVoiceAfter(play);
                    if (next != null) ui.postDelayed(next, 250);
                }
            });
            player.start();
            ui.postDelayed(progress, 120);
        } catch (Exception error) {
            stopVoicePlayback();
            toast(getString(R.string.voice_play_failed));
        } finally {
            // MediaPlayer holds its own descriptor after setDataSource().
            if (file != null) file.delete();
        }
    }


    // --- восстановление доступа ------------------------------------------------

    private void configureRecovery() {
        findViewById(R.id.open_recover).setOnClickListener(v -> {
            recoverError.setText("");
            show(screenRecover);
        });
        findViewById(R.id.recover_back).setOnClickListener(v -> show(screenEntry));
        recoverSubmit.setOnClickListener(v -> submitRecovery());

        recoveryCodeToggle.setOnClickListener(v -> toggleRecoveryCode());
        recoveryCodeCopy.setOnClickListener(v -> {
            if (recoveryCodeValue.isEmpty()) return;
            android.content.ClipboardManager clipboard =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText("Valanium recovery", recoveryCodeValue));
            toast(getString(R.string.recovery_code_copied));
        });
    }

    /** Подсвечивает выбранную кнопку в группе-сегменте. */
    private void highlightSegment(int active, int... group) {
        for (int id : group) {
            Button button = findViewById(id);
            boolean on = id == active;
            button.setBackgroundTintList(null);
            button.setBackground(on ? selectionBackground() : quietControlBackground());
            button.setTextColor(on ? accentForLabel() : mutedText());
        }
    }

    private void submitRecovery() {
        recoverError.setText("");
        String words = recoverCode.getText().toString().trim().replaceAll("\\s+", " ");
        if (words.isEmpty() || words.split(" ").length != 24) {
            recoverError.setText(I18n.t("Введите все 24 слова сид-фразы в исходном порядке"));
            return;
        }
        recoverSubmit.setEnabled(false);
        recoverSubmit.setText(R.string.recover_working);
        if (pairingUi != null) pairingUi.stop();
        submit(Commands.recover(serverUrl(), words));
    }

    private void resetRecoverButton() {
        recoverSubmit.setEnabled(true);
        recoverSubmit.setText(R.string.recover_action);
    }

    private void toggleRecoveryCode() {
        if (recoveryCodeText.getVisibility() == View.VISIBLE) {
            // Код не должен оставаться на экране: его слишком легко снять камерой.
            recoveryCodeText.setVisibility(View.GONE);
            recoveryCodeCopy.setVisibility(View.GONE);
            recoveryCodeText.setText("");
            recoveryCodeValue = "";
            recoveryCodeToggle.setText(R.string.recovery_code_show);
            return;
        }
        submit(Commands.recoveryCode());
    }

    private void showRecoveryCode(String code) {
        recoveryCodeValue = code;
        recoveryCodeText.setText(code);
        recoveryCodeText.setVisibility(View.VISIBLE);
        recoveryCodeText.setAlpha(0f);
        recoveryCodeText.animate().alpha(1f).setDuration(180).start();
        recoveryCodeCopy.setVisibility(View.VISIBLE);
        recoveryCodeToggle.setText(R.string.recovery_code_hide);
    }

    /**
     * Понятный текст отказа. null означает, что отказ не про восстановление и
     * его должен разобрать общий обработчик.
     */
    private String recoveryError(String code) {
        switch (code) {
            case "bad_recovery_code": return getString(R.string.recovery_error_code);
            case "bad_password":
            case "recovery_not_found": return getString(R.string.recovery_error_password);
            case "recovery_rate_limited": return getString(R.string.recovery_error_limit);
            case "identity_exists": return getString(R.string.recovery_error_exists);
            case "login_taken": return getString(R.string.recovery_error_login_taken);
            case "recover": return getString(R.string.recovery_error_generic);
            default: return null;
        }
    }

    // --- голосовые сообщения ---------------------------------------------------

    private void configureVoice() {
        recordingWave = new VoiceProgress(this,themeText());
        ((FrameLayout)findViewById(R.id.recording_wave)).addView(recordingWave,new FrameLayout.LayoutParams(-1,-1));
        recordVoice.setOnClickListener(v -> {
            if (voiceRecorder != null) { stopRecording(true); return; }
            if (currentPeer == null) return;
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},
                        MICROPHONE_PERMISSION_REQUEST);
                return;
            }
            startRecording();
        });
        findViewById(R.id.recording_stop).setOnClickListener(v -> stopRecording(true));
        findViewById(R.id.recording_cancel).setOnClickListener(v -> stopRecording(false));
    }

    private void showRecording(boolean recording) {
        View input = findViewById(R.id.composer_row);
        View show = recording ? recordingBar : input;
        View hide = recording ? input : recordingBar;
        show.animate().cancel();
        hide.animate().cancel();
        show.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        hide.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        if (show.getVisibility()!=View.VISIBLE) {
            show.setAlpha(0f); show.setTranslationY(dp(7)); show.setScaleX(.965f);
        }
        show.setVisibility(View.VISIBLE);
        long duration = android.animation.ValueAnimator.areAnimatorsEnabled() ? 200 : 0;
        hide.animate().alpha(0f).translationY(-dp(6)).scaleX(.97f).setDuration(duration*2/3)
                .withEndAction(() -> hide.setVisibility(hide==input?View.INVISIBLE:View.GONE)).start();
        show.animate().alpha(1f).translationY(0).scaleX(1f).setDuration(duration)
                .setInterpolator(new android.view.animation.DecelerateInterpolator(1.7f)).start();
        if (recording) {
            composer.clearFocus();
            getSystemService(android.view.inputmethod.InputMethodManager.class)
                    .hideSoftInputFromWindow(composer.getWindowToken(),0);
            stopTyping();
        }
    }

    private void startRecording() {
        if (voiceRecorder!=null || currentPeer==null || currentScreen!=screenConversation) return;
        stopVoicePlayback();
        MediaRecorder recorder=null;
        try {
            voiceFile = new File(getCacheDir(), "voice-" + System.currentTimeMillis() + ".m4a");
            recorder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? new MediaRecorder(this) : new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            // Речи хватает с запасом, а две минуты укладываются примерно в 360 КБ
            // — это пролезает в кадр вместе с накладными расходами MLS.
            recorder.setAudioEncodingBitRate(24000);
            recorder.setAudioSamplingRate(24000);
            recorder.setOutputFile(voiceFile.getAbsolutePath());
            recorder.prepare();
            recorder.start();
            voiceRecorder = recorder;
        } catch (Exception error) {
            voiceRecorder = null;
            if (recorder!=null) recorder.release();
            if (voiceFile!=null) voiceFile.delete();
            voiceFile=null;
            toast(getString(R.string.voice_failed));
            return;
        }

        recordingPeer = currentPeer;
        voiceStartedAt = SystemClock.elapsedRealtime();
        voicePeaks.reset();
        recordingWave.showLive(voicePeaks);
        recordingTime.setText("0:00");
        showRecording(true);
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) pulseRecordingDot();
        voiceTicker = new Runnable() {
            long displayed = 0;
            @Override public void run() {
                if (voiceRecorder==null) return;
                long elapsed = (SystemClock.elapsedRealtime() - voiceStartedAt) / 1000;
                if (elapsed!=displayed) {recordingTime.setText(clock(elapsed)); displayed=elapsed;}
                if (elapsed>=MAX_VOICE_SEC) {stopRecording(true);return;}
                try {voicePeaks.push(voiceRecorder.getMaxAmplitude());}
                catch (RuntimeException stopped) {stopRecording(false);return;}
                recordingWave.showLive(voicePeaks);
                ui.postDelayed(this,VoiceEnvelope.INTERVAL);
            }
        };
        voiceTicker.run();
    }

    private void pulseRecordingDot() {
        View dot = findViewById(R.id.recording_dot);
        dot.setAlpha(1f);
        dot.animate().alpha(.2f).setDuration(550).withEndAction(() -> {
            if (voiceRecorder == null) return;
            dot.animate().alpha(1f).setDuration(550).withEndAction(this::pulseRecordingDot).start();
        }).start();
    }

    private void stopRecording(boolean keep) {
        MediaRecorder recorder = voiceRecorder;
        if (recorder == null) return;
        voiceRecorder = null;
        if (voiceTicker != null) ui.removeCallbacks(voiceTicker);
        findViewById(R.id.recording_dot).animate().cancel();
        showRecording(false);
        String peer = recordingPeer;
        recordingPeer = null;
        long millis = SystemClock.elapsedRealtime() - voiceStartedAt;
        boolean captured;
        try {
            recorder.stop();
            captured = true;
        } catch (RuntimeException tooShort) {
            // MediaRecorder.stop() бросает, если писать было нечего: файл в этом
            // случае повреждён и отправлять его нельзя.
            captured = false;
        } finally {
            recorder.release();
        }

        File file = voiceFile;
        voiceFile = null;
        if (!keep || !captured || millis < 600 || file == null || !file.exists() || !TextUtils.equals(peer,currentPeer)) {
            voicePeaks.reset();
            if (file != null) file.delete();
            return;
        }
        sendVoice(file, Math.round(millis / 1000f), peer, voicePeaks.finish());
    }

    private void sendVoice(File file, int seconds, String peer, byte[] peaks) {
        new Thread(() -> {
            try {
                byte[] bytes = new byte[(int) file.length()];
                try (InputStream input = new java.io.FileInputStream(file)) {
                    int read = 0;
                    while (read < bytes.length) {
                        int step = input.read(bytes, read, bytes.length - read);
                        if (step < 0) break;
                        read += step;
                    }
                }
                String data = Base64.encodeToString(bytes, Base64.NO_WRAP);
                if (data.length() > 700_000) throw new IOException("voice too large");
                String body = encodeVoice(logicalId(), data, seconds, peaks);
                runOnUiThread(() -> {
                    if (!foregroundAuthorized || ValaniumService.isSigningOut()) return;
                    submit(Commands.send(peer, body));
                    if (peer.equals(currentPeer)) addBubble(body, true);
                });
            } catch (Exception error) {
                runOnUiThread(() -> toast(getString(R.string.voice_too_long)));
            } finally {
                file.delete();
            }
        }, "valanium-voice").start();
    }

    private static String encodeVoice(String id, String data, int seconds, byte[] peaks) {
        try {
            JSONObject value = new JSONObject().put("v", 1).put("type", "voice").put("id", id)
                    .put("mime", "audio/mp4").put("data", data).put("duration", seconds)
                    .put("waveform", Base64.encodeToString(peaks, Base64.NO_WRAP));
            return CONTENT_PREFIX + value;
        } catch (Exception impossible) {
            return "";
        }
    }

    private static String clock(long seconds) {
        return seconds / 60 + ":" + String.format(Locale.US, "%02d", seconds % 60);
    }

    /** Останавливает то, что играет сейчас: два голосовых разом — это каша. */
    /** Голосовое, идущее в ленте следом за этим. {@code null} — оно последнее. */
    private Runnable nextVoiceAfter(View current) {
        Object currentTag = current.getTag();
        String currentId = currentTag instanceof String ? (String) currentTag : "";
        String conversation = conversations.get(currentPeer);
        if (TextUtils.isEmpty(conversation) && currentPeer != null) {
            conversation = pendingPageKey(currentPeer);
        }
        ChatPage entry = conversation == null ? null : pages.get(conversation);
        if (entry != null && !currentId.isEmpty()) {
            boolean passedCurrent = false;
            for (int position = 0; position < entry.timeline.size(); position++) {
                TimelineItem item = entry.timeline.get(position);
                if (item.separator) continue;
                JSONObject content = parseContent(item.body);
                if (!passedCurrent) {
                    passedCurrent = currentId.equals(content.optString("id"));
                    continue;
                }
                if (!"voice".equals(content.optString("type"))) continue;
                int visiblePosition = 0;
                while (visiblePosition < messageListAdapter.getCount()
                        && messageListAdapter.getItem(visiblePosition) != item) visiblePosition++;
                if (visiblePosition == messageListAdapter.getCount()) return null;
                final int targetPosition = visiblePosition;
                final String targetId = content.optString("id");
                return () -> startVirtualizedVoice(targetPosition, targetId);
            }
            return null;
        }

        // Старые голосовые без id: безопасный запасной путь внутри видимой
        // области. Такие сообщения нельзя надёжно сопоставить с моделью.
        List<View> buttons = new ArrayList<>();
        collectVoiceButtons(messagesList, buttons);
        int index = buttons.indexOf(current);
        if (index < 0 || index + 1 >= buttons.size()) return null;
        Object starter = buttons.get(index + 1).getTag(R.id.voice_starter_tag);
        return starter instanceof Runnable ? (Runnable) starter : null;
    }

    /** Прокручивает виртуальный список к голосовому и запускает созданную строку. */
    private void startVirtualizedVoice(int position, String id) {
        messagesList.smoothScrollToPosition(position);
        ui.postDelayed(() -> {
            View target = TextUtils.isEmpty(id) ? null : messagesList.findViewWithTag(id);
            List<View> buttons = new ArrayList<>();
            if (target != null) collectVoiceButtons(target, buttons);
            if (buttons.isEmpty()) collectVoiceButtons(messagesList, buttons);
            for (View button : buttons) {
                if (!id.equals(button.getTag())) continue;
                Object starter = button.getTag(R.id.voice_starter_tag);
                if (starter instanceof Runnable) ((Runnable) starter).run();
                return;
            }
        }, 320);
    }

    private void collectVoiceButtons(View view, List<View> out) {
        if (view.getTag(R.id.voice_starter_tag) instanceof Runnable) out.add(view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) collectVoiceButtons(group.getChildAt(i), out);
        }
    }

    private void stopVoicePlayback() {
        if (voicePlayer == null) return;
        voicePlayer.release();
        voicePlayer = null;
        activeVoiceButton = null;
        if (resetVoiceControls != null) resetVoiceControls.run();
        resetVoiceControls = null;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private String peerOf(String conversation) {
        for (Map.Entry<String, String> entry : conversations.entrySet()) {
            if (conversation.equals(entry.getValue())) return entry.getKey();
        }
        return null;
    }

    private static String pendingPageKey(String peer) {
        return "pending:" + (peer == null ? "" : peer);
    }

    private static String shortHex(String hex) {
        return hex == null || hex.length() <= 16
                ? (hex == null ? "" : hex)
                : hex.substring(0, 8) + "…" + hex.substring(hex.length() - 8);
    }

    @Override
    public void onBackPressed() {
        if (pickingMessages) { finishPicking(); return; }
        if (selectionMode != null) { selectionMode.finish(); return; }
        if (voiceRecorder != null) {
            // Первое «назад» во время записи отменяет её, а не закрывает экран.
            stopRecording(false);
            return;
        }
        if (screenRecover.getVisibility() == View.VISIBLE) {
            show(screenEntry);
            return;
        }
        if (goBack()) return;
        super.onBackPressed();
    }

    private static final class Profile {
        final String device;
        final String chatCode;
        final String avatarMime;
        final String avatarBase64;
        /** Значок и цвет собеседника: их выбирает он, а показываем мы. */
        String emblem = "";
        String color = "";
        String displayName = "";

        Profile(String device, String chatCode, String avatarMime,
                String avatarBase64) {
            this.device = device;
            this.chatCode = chatCode;
            this.avatarMime = "null".equals(avatarMime) ? "" : avatarMime;
            this.avatarBase64 = "null".equals(avatarBase64) ? "" : avatarBase64;
        }
    }

    private void toast(String text) {
        showBanner(null, text, null);
    }

    /** Своя нижняя плашка вместо системного Android Toast. */
    private void showBanner(String title, String text, Runnable action) {
        FrameLayout root = findViewById(R.id.app_root);
        if (inAppBanner != null) root.removeView(inAppBanner);
        if (dismissBanner != null) ui.removeCallbacks(dismissBanner);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(10), dp(8), dp(12), dp(8));
        GradientDrawable glass = new GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                new int[]{Color.rgb(35, 35, 35), Color.rgb(20, 20, 20)});
        glass.setCornerRadius(dp(16));
        glass.setStroke(dp(1), blend(accentColor(), Color.TRANSPARENT, 0.45f));
        card.setBackground(glass);
        card.setElevation(dp(14));

        ImageView icon = new ImageView(this);
        boolean warning = text.toLowerCase(Locale.ROOT).matches(
                ".*(ошиб|не удалось|недоступ|связ|подключ|сервер|огранич).*" );
        icon.setImageResource(warning ? R.drawable.ic_alert : R.drawable.ic_messenger_check);
        icon.setImageTintList(ColorStateList.valueOf(warning ? getColor(R.color.valanium_danger) : accentColor()));
        icon.setPadding(dp(5), dp(5), dp(5), dp(5));
        GradientDrawable iconGlass = new GradientDrawable();
        iconGlass.setColor(warning ? 0x1AF0736B : 0x1A75E0A7);
        iconGlass.setCornerRadius(dp(99));
        icon.setBackground(iconGlass);
        card.addView(icon, new LinearLayout.LayoutParams(dp(28), dp(28)));

        LinearLayout copy = new LinearLayout(this);
        copy.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams copyParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        copyParams.leftMargin = dp(9);
        copy.setLayoutParams(copyParams);
        if (title != null && !title.isEmpty()) {
            TextView heading = new TextView(this);
            heading.setText(title);
            heading.setTextColor(Color.WHITE);
            heading.setTextSize(12);
            heading.setMaxLines(1);
            copy.addView(heading);
        }
        TextView message = new TextView(this);
        message.setText(text);
        message.setTextColor(title == null ? Color.WHITE : 0xffc7c7cf);
        message.setTextSize(title == null ? 12 : 11);
        message.setMaxLines(1);
        message.setEllipsize(TextUtils.TruncateAt.END);
        copy.addView(message);
        card.addView(copy);
        if (action != null) card.setOnClickListener(v -> {
            dismissBanner();
            action.run();
        });

        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM);
        int bottom = dp(14);
        if (tabBar != null && tabBar.isShown()) {
            bottom += tabBar.getHeight() + ((FrameLayout.LayoutParams) tabBar.getLayoutParams()).bottomMargin;
        } else if (screenConversation.isShown()) {
            bottom += screenConversation.getPaddingBottom() + findViewById(R.id.composer_row).getHeight();
        }
        params.setMargins(dp(8), 0, dp(8), bottom);
        root.addView(card, params);
        inAppBanner = card;
        card.setAlpha(0f);
        card.setTranslationY(dp(24));
        card.animate().alpha(1f).translationY(0f).setDuration(220).start();
        dismissBanner = this::dismissBanner;
        ui.postDelayed(dismissBanner, title == null ? 2600 : 4200);
    }

    private void dismissBanner() {
        View banner = inAppBanner;
        if (banner == null) return;
        inAppBanner = null;
        banner.animate().alpha(0f).translationY(dp(16)).setDuration(180)
                .withEndAction(() -> {
                    if (banner.getParent() instanceof ViewGroup) {
                        ((ViewGroup) banner.getParent()).removeView(banner);
                    }
                }).start();
    }

    private void updatePreview(String peer, String body, boolean outgoing, long timestamp,
            boolean unread) {
        ConversationPreview old = previews.get(peer);
        ConversationPreview next = new ConversationPreview(messagePreview(body), outgoing,
                normalizeTimestamp(timestamp));
        next.unread = old == null ? 0 : old.unread;
        if (unread) next.unread++;
        previews.put(peer, next);
    }

    private ConversationPreview previewFromHistory(JSONArray items) {
        if (items == null) return null;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            JSONObject content = parseContent(item.optString("body"));
            if ("read".equals(content.optString("type"))) continue;
            return new ConversationPreview(messagePreview(item.optString("body")),
                    item.optBoolean("outgoing"), normalizeTimestamp(item.optLong("created_at")));
        }
        return null;
    }

    private String previewText(ConversationPreview preview) {
        if (preview == null) return getString(R.string.preview_empty);
        return (preview.outgoing ? I18n.t("Вы: ") : "") + preview.text;
    }

    private String messagePreview(String body) {
        JSONObject content = parseContent(body);
        switch (content.optString("type")) {
            case "image": return getString(R.string.preview_image);
            case "voice": return getString(R.string.preview_voice);
            default:
                String text = content.optString("text").trim();
                // Never send an entire imported document into Android's single-line layout.
                if (text.length()>240) text=text.substring(0,Character.isHighSurrogate(text.charAt(239))?239:240)+"…";
                return text.isEmpty() ? getString(R.string.preview_message) : text;
        }
    }

    private long normalizeTimestamp(long timestamp) {
        return timestamp > 0 && timestamp < 1_000_000_000_000L ? timestamp * 1000L : timestamp;
    }

    private String previewTime(ConversationPreview preview) {
        if (preview == null || preview.timestamp <= 0) return "";
        Calendar now = Calendar.getInstance();
        Calendar then = Calendar.getInstance();
        then.setTimeInMillis(preview.timestamp);
        boolean today = now.get(Calendar.YEAR) == then.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR);
        return new SimpleDateFormat(today ? "HH:mm" : "dd.MM", Locale.getDefault())
                .format(new Date(preview.timestamp));
    }

    private String dateKey(long timestamp) {
        return "date:" + new SimpleDateFormat("yyyyMMdd", Locale.ROOT)
                .format(new Date(timestamp));
    }

    private void onCallHistory(JSONObject event) {
        String conversation = event.optString("conversation");
        ChatPage entry = pages.get(conversation);
        JSONArray calls = event.optJSONArray("calls");
        if (entry == null || calls == null) return;
        if (calls.length() == 0 && entry.calls.isEmpty()) return;
        entry.calls.clear();
        for (int i = 0; i < calls.length(); i++) {
            JSONObject call = calls.optJSONObject(i);
            if (call == null || call.optLong("at") <= 0) continue;
            TimelineItem marker = TimelineItem.separator(call.optLong("at"));
            marker.callKind = call.optString("kind");
            marker.callSeconds = call.optLong("seconds");
            entry.calls.add(marker);
        }
        entry.calls.sort((a, b) -> Long.compare(a.timestamp, b.timestamp));
        if (!conversation.equals(conversations.get(currentPeer)) || currentScreen != screenConversation) return;
        boolean latest = messagesList.getLastVisiblePosition() >= messageListAdapter.getCount() - 2;
        int first = messagesList.getFirstVisiblePosition();
        View anchor = messagesList.getChildAt(0);
        int top = anchor == null ? 0 : anchor.getTop();
        TimelineItem pinned = anchor != null && first < messageListAdapter.getCount()
                ? messageListAdapter.getItem(first) : null;
        submitTimeline(entry);
        if (latest) scrollToLatest(false);
        else if (pinned != null) {
            for (int i = 0; i < messageListAdapter.getCount(); i++) {
                if (messageListAdapter.getItem(i) == pinned) {
                    messagesList.setSelectionFromTop(i, top);
                    break;
                }
            }
        }
    }

    // Keep call markers out of message storage, cursor calculations, selection and read receipts.
    private void submitTimeline(ChatPage page) {
        if (page.calls.isEmpty()) {
            messageListAdapter.submit(page.timeline);
            return;
        }
        List<TimelineItem> rows = new ArrayList<>(page.timeline.size() + page.calls.size());
        int index = 0;
        if (page.hasMore && !page.timeline.isEmpty()) {
            long oldest = page.timeline.get(0).timestamp;
            while (index < page.calls.size() && page.calls.get(index).timestamp < oldest) index++;
        }
        Calendar previous = Calendar.getInstance();
        Calendar current = Calendar.getInstance();
        for (TimelineItem item : page.timeline) {
            if (item.separator) continue;
            while (index < page.calls.size() && page.calls.get(index).timestamp <= item.timestamp)
                appendDated(rows, page.calls.get(index++), previous, current);
            appendDated(rows, item, previous, current);
        }
        while (index < page.calls.size()) appendDated(rows, page.calls.get(index++), previous, current);
        messageListAdapter.submit(rows);
    }

    private void appendDated(List<TimelineItem> rows, TimelineItem item, Calendar previous, Calendar current) {
        current.setTimeInMillis(item.timestamp);
        if (rows.isEmpty() || !sameDay(previous, current)) rows.add(TimelineItem.separator(item.timestamp));
        rows.add(item);
        previous.setTimeInMillis(item.timestamp);
    }

    private View callSeparator(TimelineItem item, View recycled) {
        int label;
        switch (item.callKind) {
            case "incoming": label = R.string.log_incoming; break;
            case "outgoing": label = R.string.log_outgoing; break;
            case "declined": label = R.string.log_declined; break;
            case "busy": label = R.string.log_busy; break;
            case "missed": label = R.string.log_missed; break;
            case "unanswered": label = R.string.log_unanswered; break;
            default: label = R.string.log_failed;
        }
        String text = getString(label) + "  ·  " + new SimpleDateFormat("HH:mm", Locale.getDefault())
                .format(new Date(item.timestamp));
        if (item.callSeconds > 0) text += "  ·  " + android.text.format.DateUtils.formatElapsedTime(item.callSeconds);
        int color = label == R.string.log_missed || label == R.string.log_failed
                ? ("light".equals(themeName()) ? 0xffbb2837 : 0xffff8890) : accentForLabel();
        return timelinePill(text, "call:" + item.timestamp, recycled, color);
    }

    private View dateSeparator(long timestamp, View recycled) {
        Calendar now = Calendar.getInstance();
        Calendar then = Calendar.getInstance();
        then.setTimeInMillis(timestamp);
        String label;
        if (sameDay(now, then)) {
            label = I18n.t("Сегодня");
        } else {
            Calendar yesterday = Calendar.getInstance();
            yesterday.add(Calendar.DAY_OF_YEAR, -1);
            label = sameDay(yesterday, then) ? I18n.t("Вчера")
                    : new SimpleDateFormat(now.get(Calendar.YEAR) == then.get(Calendar.YEAR)
                            ? "d MMMM" : "d MMMM yyyy", Locale.getDefault())
                            .format(new Date(timestamp));
        }
        return timelinePill(label, dateKey(timestamp), recycled, 0);
    }

    private View timelinePill(String label, String tag, View recycled, int phoneTint) {
        FrameLayout row = recycled instanceof FrameLayout
                ? (FrameLayout) recycled : new FrameLayout(this);
        row.removeAllViews();
        row.setPadding(0, dp(10), 0, dp(12));
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextColor(dimText());
        view.setTextSize(11);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(12), dp(5), dp(12), dp(5));
        GradientDrawable background = new GradientDrawable();
        background.setColor("light".equals(themeName()) ? 0xeff1f2f5 : 0xef202024);
        background.setCornerRadius(dp(999));
        view.setBackground(background);
        view.setTag(tag);
        view.setTypeface(getResources().getFont(R.font.inter_medium));
        if (phoneTint != 0) {
            Drawable phone = getDrawable(R.drawable.ic_messenger_phone).mutate();
            phone.setTint(phoneTint);
            phone.setBounds(0, 0, dp(13), dp(13));
            view.setCompoundDrawablesRelative(phone, null, null, null);
            view.setCompoundDrawablePadding(dp(6));
            view.setTextColor(mutedText());
        }
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL);
        row.addView(view, params);
        return row;
    }

    private boolean sameDay(Calendar left, Calendar right) {
        return left.get(Calendar.YEAR) == right.get(Calendar.YEAR)
                && left.get(Calendar.DAY_OF_YEAR) == right.get(Calendar.DAY_OF_YEAR);
    }

    private TimelineItem separatorForAppend(List<TimelineItem> timeline, long timestamp) {
        String wanted = dateKey(timestamp);
        for (int i = timeline.size() - 1; i >= 0; i--) {
            TimelineItem item = timeline.get(i);
            if (item.separator) {
                return wanted.equals(dateKey(item.timestamp))
                        ? null : TimelineItem.separator(timestamp);
            }
        }
        return TimelineItem.separator(timestamp);
    }

    /** Последовательные сообщения одного направления читаются как одна реплика. */
    private void regroupTimeline(List<TimelineItem> timeline) {
        TimelineItem previous = null;
        for (TimelineItem current : timeline) {
            if (current.separator) {
                if (previous != null) previous.bottomMarginDp = 8;
                previous = null;
                continue;
            }
            if (previous != null) {
                boolean sameDirection = current.outgoing == previous.outgoing;
                boolean closeInTime = Math.abs(current.timestamp - previous.timestamp) <= 120_000L;
                previous.bottomMarginDp = sameDirection && closeInTime ? 3 : 8;
            }
            previous = current;
        }
        if (previous != null) previous.bottomMarginDp = 8;
    }

    /** Убирает разделители, возле которых после удаления не осталось сообщений. */
    private void normalizeSeparators(List<TimelineItem> timeline) {
        String previousDate = null;
        for (int i = 0; i < timeline.size();) {
            if (!timeline.get(i).separator) {
                i++;
                continue;
            }
            boolean noMessageAfter = i == timeline.size() - 1 || timeline.get(i + 1).separator;
            String date = dateKey(timeline.get(i).timestamp);
            if (noMessageAfter || date.equals(previousDate)) {
                timeline.remove(i);
                continue;
            }
            previousDate = date;
            i++;
        }
    }

    /** Кладёт строку в буфер обмена и подтверждает это человеку. */
    private void copyToClipboard(String value, String confirmation) {
        android.content.ClipboardManager clipboard =
                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Valanium", value));
        getWindow().getDecorView().performHapticFeedback(
                android.view.HapticFeedbackConstants.KEYBOARD_TAP);
        toast(confirmation);
    }

    /** Спокойная заглушка вместо скрытого вложения. */
    private View hiddenAttachment(String body, String peer, long timestamp, LinearLayout bubble) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);

        TextView title = new TextView(this);
        title.setText(R.string.attachment_hidden);
        title.setTextColor(themeText());
        title.setTextSize(14);
        title.setTypeface(getResources().getFont(R.font.inter_medium));
        wrap.addView(title);

        TextView why = new TextView(this);
        why.setText(R.string.attachment_hidden_why);
        why.setTextColor(mutedText());
        why.setTextSize(12);
        why.setPadding(0, dp(4), 0, dp(6));
        wrap.addView(why);

        Button show = new Button(this, null, 0, R.style.Valanium_Button_Dark_Small);
        show.setText(R.string.show);
        show.setTextSize(13);
        show.setTextColor(themeText());
        show.setBackground(pill("light".equals(themeName()) ? 0x10000000 : 0x19ffffff, 0));
        show.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(48)));
        show.setOnClickListener(v -> {
            if (bubble.getParent() instanceof SwipeMessageLayout) {
                View shown = buildBubble(body, false, peer, timestamp, true);
                if (shown != null) ((SwipeMessageLayout) bubble.getParent()).replaceBubble(shown);
            }
        });
        wrap.addView(show);
        return wrap;
    }

    // --- приватность ------------------------------------------------------------

    /**
     * Описание правил, а не пятнадцать отдельных обработчиков.
     *
     * Порядок и состав повторяют ПК-клиент и {@code privacy.rs}: новое правило
     * добавляется в ядре и здесь, и больше нигде. Пустой список кругов означает
     * полный набор.
     */
    private static final String[][] PRIVACY_SPEC = {
            {"#", "Входящие сообщения"},
            {"direct_messages", "Личные сообщения",
             "Кто может вам писать",
             "everyone,approved,contacts,nobody"},

            {"#", "Вложения и звонки"},
            {"media", "Фото и видео",
             "Остальные вложения будут скрыты.", ""},
            {"voice", "Голосовые сообщения", "", ""},
            {"files", "Файлы", "", ""},
            {"calls", "Звонки", "Кто может проверять доступность звонков", "everyone,approved,contacts,nobody"},
            {"link_previews", "Превью ссылок",
             "Для превью приложение открывает ссылку. Сайт видит запрос.",
             "everyone,contacts,nobody"},

            {"#", "Что видно обо мне"},
            {"presence", "Сейчас в сети", "", "everyone,contacts,nobody"},
            {"last_seen", "Последняя активность",
             "Кто видит время последнего входа", "everyone,contacts,nobody"},
            {"read_receipts", "Отчёты о прочтении",
             "Кто видит, что вы прочитали сообщение", "everyone,contacts,nobody"},
            {"typing", "Индикатор набора текста", "", "everyone,contacts,nobody"},
            {"voice_recording_hint", "Показывать запись голосового", "", "everyone,contacts,nobody"},

            {"#", "Профиль и поиск"},
            {"profile_avatar", "Аватар", "", "everyone,approved,contacts,nobody"},
    };

    private static final String DEFAULT_SCOPES = "everyone,approved,contacts,nobody";

    private static String scopeLabel(String scope) {
        switch (scope) {
            case "everyone": return I18n.t("Все");
            case "approved": return I18n.t("Одобренные");
            case "contacts": return I18n.t("Контакты");
            default: return I18n.t("Никто");
        }
    }

    /** Какая группа правил открыта: пятнадцать правил одним списком не читаются. */
    private int privacyTab;
    private boolean maximumPrivacyPending;

    private void applyMaximumPrivacy() {
        if (!foregroundAuthorized || maximumPrivacyPending) return;
        maximumPrivacyPending = true;
        findViewById(R.id.privacy_maximize).setEnabled(false);
        if (!ValaniumService.core().submit(Commands.privacyMaximize())) {
            maximumPrivacyPending = false;
            findViewById(R.id.privacy_maximize).setEnabled(true);
            toast(getString(R.string.core_busy));
        }
    }

    /**
     * Помечает выбранное состояние заливкой акцентом.
     *
     * Раньше выбранное отличалось от невыбранного едва заметной подсветкой, и
     * взгляд не находил, где он сейчас. Теперь выбранное — плашка цветом темы,
     * а невыбранное вовсе без фона: рамка одна, у дорожки.
     */
    private void markActive(Button button, boolean active, int activeBackground, int idleBackground) {
        button.setBackgroundTintList(null);
        button.setBackground(active ? selectionBackground() : quietControlBackground());
        if (active) {
            // Короткий подъём отмечает выбор. Дольше — и переключение начинает
            // ощущаться медленным.
            button.animate().cancel();
            button.setScaleX(0.94f);
            button.setScaleY(0.94f);
            button.animate().scaleX(1f).scaleY(1f).setDuration(160)
                    .setInterpolator(new android.view.animation.OvershootInterpolator(1.6f))
                    .start();
            button.setTextColor(accentForLabel());
        } else {
            button.setTextColor(mutedText());
        }
    }

    private GradientDrawable selectionBackground() {
        int accent = accentColor();
        GradientDrawable selected = new GradientDrawable();
        selected.setColor(Color.argb("light".equals(themeName()) ? 34 : 48,
                Color.red(accent), Color.green(accent), Color.blue(accent)));
        selected.setStroke(dp(1), Color.argb(105,
                Color.red(accent), Color.green(accent), Color.blue(accent)));
        selected.setCornerRadius(dp(99));
        return selected;
    }

    private GradientDrawable quietControlBackground() {
        GradientDrawable idle = new GradientDrawable();
        idle.setColor(Color.argb("light".equals(themeName()) ? 16 : 38,
                Color.red(themePanel()), Color.green(themePanel()), Color.blue(themePanel())));
        idle.setCornerRadius(dp(99));
        return idle;
    }

    private int accentForLabel() {
        int accent = accentColor();
        boolean light = "light".equals(themeName());
        // Keep text legible even with the white accent over a light, tinted surface.
        int color = accent;
        for (int step = 1; step <= 10; step++) {
            double luminance = Color.luminance(color);
            if (light ? luminance <= .12 : luminance >= .39) break;
            color = blend(accent, light ? Color.BLACK : Color.WHITE, 1 - step / 10f);
        }
        return color;
    }

    /** Иконки разделов приватности — по порядку заголовков в {@link #PRIVACY_SPEC}. */
    private static final int[] PRIVACY_ICONS = {
            R.drawable.ic_messenger_chats, R.drawable.ic_messenger_photo, R.drawable.ic_messenger_lock, R.drawable.ic_messenger_person,
    };

    /**
     * Разделы приватности отдельными строками, а не вкладками наверху.
     *
     * Вкладки на телефоне уезжали за край и не читались; строка того же вида,
     * что и в настройках, попадает под палец и подписывается целиком.
     */
    private void renderPrivacySections() {
        findViewById(R.id.privacy_maximize).setOnClickListener(v -> {
            ActionSheet panel = newSheet(getString(R.string.privacy_maximum_title));
            panel.explanation(getString(R.string.privacy_maximum_hint));
            panel.action(getString(R.string.maximum_enable), R.drawable.ic_shield, this::applyMaximumPrivacy);
            panel.action(getString(R.string.cancel), R.drawable.ic_sheet_close, () -> {});
            panel.show();
        });
        LinearLayout host = findViewById(R.id.privacy_sections);
        host.removeAllViews();
        int index = 0;
        for (String[] row : PRIVACY_SPEC) {
            if (!"#".equals(row[0])) continue;
            final int position = index;
            if (host.getChildCount() > 0) {
                View line = new View(this);
                LinearLayout.LayoutParams lineParams =
                        new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
                lineParams.setMarginStart(dp(48));
                line.setLayoutParams(lineParams);
                line.setBackgroundColor(dividerColor());
                host.addView(line);
            }

            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(14), 0, dp(14), 0);
            item.setMinimumHeight(dp(50));
            item.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));

            ImageView icon = new ImageView(this);
            icon.setImageResource(PRIVACY_ICONS[Math.min(position, PRIVACY_ICONS.length - 1)]);
            icon.setImageTintList(ColorStateList.valueOf(accentForLabel()));
            LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(20), dp(20));
            iconParams.setMarginEnd(dp(14));
            icon.setLayoutParams(iconParams);
            item.addView(icon);

            TextView title = new TextView(this);
            title.setText(I18n.t(row[1]));
            title.setTypeface(getResources().getFont(R.font.inter_regular));
            title.setTextColor(themeText());
            title.setTextSize(14);
            title.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            item.addView(title);

            ImageView chevron = new ImageView(this);
            chevron.setImageResource(R.drawable.ic_chevron);
            chevron.setAlpha(0.5f);
            chevron.setLayoutParams(new LinearLayout.LayoutParams(dp(16), dp(16)));
            item.addView(chevron);

            item.setBackgroundResource(selectableItemBackground());
            item.setOnClickListener(v -> openPrivacySection(position, title.getText().toString()));
            host.addView(item);
            index++;
        }
    }

    /** Фон-отклик из темы: тот же, что у строк настроек в разметке. */
    private int selectableItemBackground() {
        android.util.TypedValue value = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, value, true);
        return value.resourceId;
    }

    private void openPrivacySection(int section, String title) {
        privacyTab = section;
        ((TextView) findViewById(R.id.privacy_section_title)).setText(title);
        open(screenPrivacySection);
        renderPrivacy();
    }

    private void renderPrivacy() {
        privacyGroups.removeAllViews();
        if (privacy == null) return;

        LinearLayout card = null;
        int group = -1;
        for (String[] row : PRIVACY_SPEC) {
            if ("#".equals(row[0])) {
                group++;
                if (group != privacyTab) {
                    card = null;
                    continue;
                }
                card = new LinearLayout(this);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setBackgroundResource(R.drawable.card_flat);
                card.setPadding(0, dp(4), 0, dp(4));
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                params.topMargin = dp(12);
                card.setLayoutParams(params);
                privacyGroups.addView(card);
                continue;
            }
            if (card != null) card.addView(privacyRow(row));
        }
        applyPanelStyle(privacyGroups, dividerColor());
    }

    private View privacyRow(String[] spec) {
        String key = spec[0];
        JSONObject rule = privacy.optJSONObject(key);
        if (rule == null) return new View(this);

        String title = I18n.t(spec[1]);
        String current = rule.optString("scope");
        String[] scopes = (spec[3].isEmpty() ? DEFAULT_SCOPES : spec[3]).split(",");
        String[] choices = new String[scopes.length];
        for (int i = 0; i < scopes.length; i++) choices[i] = scopeLabel(scopes[i]);

        View row = getLayoutInflater().inflate(R.layout.privacy_rule, privacyGroups, false);
        ((TextView) row.findViewById(R.id.rule_title)).setText(title);
        TextView value = row.findViewById(R.id.rule_scope);
        String summary = exceptionSummary(rule);
        value.setText(summary.equals(getString(R.string.exceptions_none))
                ? scopeLabel(current) : scopeLabel(current) + " · " + summary);
        TextView hint = row.findViewById(R.id.rule_hint);
        hint.setVisibility(spec[2].isEmpty() ? View.GONE : View.VISIBLE);
        hint.setText(I18n.t(spec[2]));
        applyThemeText(row);
        value.setTextColor(accentForLabel());
        row.setOnClickListener(v -> {
            ActionSheet panel = newSheet(title);
            panel.options(choices, java.util.Arrays.asList(scopes).indexOf(current), index -> {
                if (!scopes[index].equals(current)) setScope(key, scopes[index]);
            });
            panel.divider();
            panel.action(getString(R.string.exceptions), R.drawable.ic_messenger_person,
                    () -> showExceptions(key, title));
            panel.show();
        });
        return row;
    }

    private String exceptionSummary(JSONObject rule) {
        int allow = rule.optJSONArray("allow") == null ? 0 : rule.optJSONArray("allow").length();
        int deny = rule.optJSONArray("deny") == null ? 0 : rule.optJSONArray("deny").length();
        if (allow == 0 && deny == 0) return getString(R.string.exceptions_none);
        StringBuilder out = new StringBuilder();
        if (allow > 0) out.append(I18n.t("всегда разрешено: ")).append(allow);
        if (deny > 0) out.append(out.length() > 0 ? " · " : "").append(I18n.t("никогда: ")).append(deny);
        return out.toString();
    }

    private void setScope(String key, String scope) {
        JSONObject rule = privacy.optJSONObject(key);
        if (rule == null) return;
        try {
            rule.put("scope", scope);
        } catch (JSONException ignored) {
            return;
        }
        savePrivacy();
        // Core owns both durable settings and server synchronization.
        renderPrivacy();
    }

    private void savePrivacy() {
        if (privacy != null) submit(Commands.privacySet(privacy.toString()));
    }

    /**
     * Собеседники выбираются из списка, а не вводятся строкой: ключ устройства —
     * 64 символа, и правило с опечаткой молча не сработало бы.
     */
    private void showExceptions(String key, String title) {
        JSONObject rule = privacy.optJSONObject(key);
        if (rule == null) return;

        LinkedHashSet<String> peers = new LinkedHashSet<>(conversations.keySet());
        peers.addAll(directory.keySet());
        addAll(peers, rule.optJSONArray("allow"));
        addAll(peers, rule.optJSONArray("deny"));

        if (peers.isEmpty()) {
            toast(I18n.t("Пока некого добавить: список появится вместе с диалогами"));
            return;
        }

        String[] names = new String[peers.size()];
        String[] devices = peers.toArray(new String[0]);
        for (int i = 0; i < devices.length; i++) {
            String state = contains(rule.optJSONArray("deny"), devices[i]) ? I18n.t(" — никогда")
                    : contains(rule.optJSONArray("allow"), devices[i]) ? I18n.t(" — всегда") : "";
            names[i] = displayName(devices[i]) + state;
        }

        ActionSheet panel = newSheet(title + " · " + getString(R.string.exceptions));
        panel.options(names, -1, index -> {
            String device = devices[index];
            int selected = contains(rule.optJSONArray("deny"), device) ? 2
                    : contains(rule.optJSONArray("allow"), device) ? 1 : 0;
            ActionSheet choice = newSheet(displayName(device));
            choice.options(new String[]{getString(R.string.rule_default), getString(R.string.rule_allow),
                    getString(R.string.rule_deny)}, selected, mode -> {
                if (mode != selected) setException(key, device, mode);
            });
            choice.show();
        });
        panel.show();
    }

    private void setException(String key, String device, int mode) {
        JSONObject rule = privacy.optJSONObject(key);
        if (rule == null) return;
        JSONArray allow = without(rule.optJSONArray("allow"), device);
        JSONArray deny = without(rule.optJSONArray("deny"), device);
        if (mode == 1) allow.put(device);
        if (mode == 2) deny.put(device);

        try {
            rule.put("allow", allow);
            rule.put("deny", deny);
        } catch (JSONException ignored) {
            return;
        }
        savePrivacy();
        renderPrivacy();
        toast(displayName(device) + ": " + exceptionSummary(rule));
    }

    private static void addAll(LinkedHashSet<String> into, JSONArray from) {
        if (from == null) return;
        for (int i = 0; i < from.length(); i++) into.add(from.optString(i));
    }

    private static boolean contains(JSONArray array, String value) {
        if (array == null) return false;
        for (int i = 0; i < array.length(); i++) {
            if (value.equals(array.optString(i))) return true;
        }
        return false;
    }

    private static JSONArray without(JSONArray array, String value) {
        JSONArray out = new JSONArray();
        if (array == null) return out;
        for (int i = 0; i < array.length(); i++) {
            if (!value.equals(array.optString(i))) out.put(array.optString(i));
        }
        return out;
    }

    /**
     * Решает по тому же порядку, что и ядро: запрет, разрешение, круг.
     *
     * Повторяет {@code Rule::permits}. Дублирование осознанное: ядру тело
     * сообщения непрозрачно, тип вложения виден только здесь.
     */
    private boolean permits(String key, String peer) {
        boolean activitySignal = "presence".equals(key) || "last_seen".equals(key)
                || "typing".equals(key) || "read_receipts".equals(key) || "voice_recording_hint".equals(key);
        if (privacy == null || peer == null) return !activitySignal;
        JSONObject rule = privacy.optJSONObject(key);
        if (rule == null) return !activitySignal;
        if (contains(rule.optJSONArray("deny"), peer)) return false;
        if (contains(rule.optJSONArray("allow"), peer)) return true;

        JSONObject entry = directory.get(peer);
        String standing = entry == null ? "" : entry.optString("standing");
        switch (rule.optString("scope")) {
            case "everyone": return true;
            case "approved": return "contact".equals(standing) || "approved".equals(standing);
            case "contacts": return "contact".equals(standing);
            default: return false;
        }
    }

    private static String contentRule(String type) {
        switch (type) {
            case "image": return "media";
            case "voice": return "voice";
            case "file": return "files";
            default: return null;
        }
    }

    /**
     * Значки: слово на проводе, глиф на экране.
     *
     * Сервер хранит короткое слово из закрытого списка, а не картинку, — иначе
     * рядом с чужим именем можно было бы показать что угодно. Незнакомое слово
     * не рисуется вовсе: у нового сервера список может быть длиннее.
     */
    private static final String[][] EMBLEMS = {
            {"none", "—"}, {"star", "★"}, {"moon", "☾"}, {"leaf", "❦"}, {"flame", "✦"},
            {"drop", "❉"}, {"bolt", "⚡"}, {"heart", "♥"}, {"anchor", "⚓"}, {"crown", "♛"},
            {"orbit", "◎"}, {"shield", "⛨"},
    };

    private static final String[][] PROFILE_COLORS = {
            {"none", I18n.t("Без цвета"), "#929292"},
            {"white", I18n.t("Белый"), "#F4F4F4"},
            {"blue", I18n.t("Синий"), "#70A8FF"},
            {"violet", I18n.t("Фиолетовый"), "#A98CFF"},
            {"green", I18n.t("Зелёный"), "#67D4A3"},
            {"coral", I18n.t("Коралловый"), "#ED8674"},
            {"amber", I18n.t("Янтарный"), "#E7B75F"},
            {"teal", I18n.t("Бирюзовый"), "#5FD0C7"},
            {"rose", I18n.t("Розовый"), "#EE8AB4"},
    };

    /**
     * Пустая строка вместо отсутствующего значения.
     *
     * {@code optString} на Android возвращает для JSON-null строку "null", а не
     * запасное значение: пустое поле профиля превращалось в слово «null», и
     * значок не показывался вовсе.
     */
    private static String optText(JSONObject event, String key) {
        return event.isNull(key) ? "" : event.optString(key, "");
    }

    static String emblemGlyph(String key) {
        if (key == null || key.isEmpty()) return "";
        for (String[] row : EMBLEMS) {
            if (row[0].equals(key)) return "none".equals(key) ? "" : row[1];
        }
        return "";
    }

    static int profileColor(String key) {
        if (key == null || key.isEmpty()) return 0;
        for (String[] row : PROFILE_COLORS) {
            if (row[0].equals(key)) return "none".equals(key) ? 0 : Color.parseColor(row[2]);
        }
        return 0;
    }

    private String colorLabel(String key) {
        for (String[] row : PROFILE_COLORS) {
            if (row[0].equals(key)) return row[1];
        }
        return getString(R.string.not_chosen);
    }

    private void chooseEmblem() {
        if (!decorSupported) {
            toast(getString(R.string.decor_unavailable));
            return;
        }
        String[] labels = new String[EMBLEMS.length];
        for (int i = 0; i < EMBLEMS.length; i++) {
            labels[i] = "none".equals(EMBLEMS[i][0])
                    ? getString(R.string.not_chosen) : EMBLEMS[i][1] + "   " + EMBLEMS[i][0];
        }
        int selected = 0;
        for (int i = 0; i < EMBLEMS.length; i++) if (EMBLEMS[i][0].equals(myEmblem)) selected = i;
        ActionSheet panel = newSheet(getString(R.string.emblem_label));
        panel.options(labels, selected, which -> {
            myEmblem = EMBLEMS[which][0];
            submit(Commands.profileDecor(myEmblem, null));
            renderOwnProfile();
        });
        panel.show();
    }

    private void chooseProfileColor() {
        if (!decorSupported) {
            toast(getString(R.string.decor_unavailable));
            return;
        }
        String[] labels = new String[PROFILE_COLORS.length];
        for (int i = 0; i < PROFILE_COLORS.length; i++) labels[i] = PROFILE_COLORS[i][1];
        int selected = 0;
        for (int i = 0; i < PROFILE_COLORS.length; i++) if (PROFILE_COLORS[i][0].equals(myColor)) selected = i;
        ActionSheet panel = newSheet(getString(R.string.profile_color_label));
        panel.options(labels, selected, which -> {
            myColor = PROFILE_COLORS[which][0];
            submit(Commands.profileDecor(null, myColor));
            renderOwnProfile();
        });
        panel.show();
    }

    private void showFingerprint() {
        ActionSheet panel = newSheet(getString(R.string.fingerprint_label));
        panel.explanation(profileFingerprint.getText().toString());
        panel.explanation(getString(R.string.fingerprint_hint));
        panel.show();
    }

    /** Шапка профиля: имя, значок, цвет — то, что видят собеседники. */
    private void renderOwnProfile() {
        TextView name = findViewById(R.id.profile_name);
        Profile own = profiles.get(myDeviceHex);
        String label = own != null && !own.displayName.isEmpty()
                ? own.displayName : getString(R.string.profile_account_title);
        name.setText(label);
        name.setTextColor(themeText());
        if (own != null) own.color = myColor;
        applyAvatar(profileAvatar, own, initials(label), myDeviceHex);
        TextView emblem = findViewById(R.id.profile_emblem);
        emblem.setText(emblemGlyph(myEmblem));
        emblem.setVisibility(emblem.length() == 0 ? View.GONE : View.VISIBLE);
        profileChatCode.setText(ownChatCode);
        profileChatCode.setContentDescription(getString(R.string.copy_profile_code, ownChatCode));
        profileChatCode.setVisibility(ownChatCode.isEmpty() ? View.GONE : View.VISIBLE);
        ((TextView) findViewById(R.id.open_emblem_value))
                .setText(myEmblem.isEmpty() || "none".equals(myEmblem)
                        ? getString(R.string.not_chosen) : emblemGlyph(myEmblem));
        ((TextView) findViewById(R.id.open_profile_color_value)).setText(colorLabel(myColor));
    }

    // --- панель владельца ---------------------------------------------------------

    /** С какого места списка показан текущий разворот. */
    private int adminOffset;

    private void openAdmin() {
        open(screenAdmin);
        adminOffset = 0;
        submit(Commands.adminGet(0));
    }

    private void wireAdmin() {
        findViewById(R.id.admin_refresh)
                .setOnClickListener(v -> submit(Commands.adminGet(adminOffset)));
        findViewById(R.id.admin_users_prev).setOnClickListener(
                v -> submit(Commands.adminGet(Math.max(0, adminOffset - ADMIN_PAGE))));
        findViewById(R.id.admin_users_next).setOnClickListener(
                v -> submit(Commands.adminGet(adminOffset + ADMIN_PAGE)));
        findViewById(R.id.admin_do_block).setOnClickListener(v -> adminAction("block"));
        findViewById(R.id.admin_do_unblock).setOnClickListener(v -> adminAction("unblock"));
    }

    private void adminAction(String action) {
        String reference = ((EditText) findViewById(R.id.admin_reference)).getText().toString().trim();
        if (reference.isEmpty()) {
            setAdminStatus(getString(R.string.admin_reference_hint));
            return;
        }
        submit(Commands.adminAction(action, reference));
    }

    private void setAdminStatus(String text) {
        ((TextView) findViewById(R.id.admin_status)).setText(text);
    }

    /** Счётчики приходят набором: рисуем что дали, а не заранее известные поля. */
    private void onAdminReport(JSONObject event) {
        JSONObject report = event.optJSONObject("report");
        if (report == null) return;
        LinearLayout host = findViewById(R.id.admin_counts);
        host.removeAllViews();
        JSONObject counts = report.optJSONObject("counts");
        if (counts != null) {
            java.util.Iterator<String> keys = counts.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                host.addView(adminLine(adminLabel(key), counts.optString(key)));
            }
        }
        host.addView(adminLine(getString(R.string.admin_online), report.optString("online", "0")));
        renderAdminUsers(report);
        if (!report.isNull("done")) {
            setAdminStatus("block".equals(report.optString("done"))
                    ? getString(R.string.admin_entry_closed) : getString(R.string.admin_unblocked));
            ((EditText) findViewById(R.id.admin_reference)).setText("");
        }
    }

    /** Сколько аккаунтов в развороте. Должно совпадать с ADMIN_PAGE сервера. */
    private static final int ADMIN_PAGE = 40;

    private void renderAdminUsers(JSONObject report) {
        LinearLayout host = findViewById(R.id.admin_users);
        host.removeAllViews();
        adminOffset = report.optInt("offset", 0);
        JSONArray users = report.optJSONArray("users");
        if (users == null || users.length() == 0) {
            host.addView(adminLine(getString(R.string.admin_no_users), ""));
        }
        for (int i = 0; users != null && i < users.length(); i++) {
            JSONObject user = users.optJSONObject(i);
            if (user != null) host.addView(adminUserRow(user));
        }
        findViewById(R.id.admin_users_prev).setEnabled(adminOffset > 0);
        findViewById(R.id.admin_users_next).setEnabled(report.optBoolean("more"));
    }

    private View adminUserRow(JSONObject user) {
        boolean blocked = user.optBoolean("blocked");
        String identity = user.optString("identity");

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(9), 0, dp(9));

        LinearLayout copy = new LinearLayout(this);
        copy.setOrientation(LinearLayout.VERTICAL);
        copy.setLayoutParams(new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView title = new TextView(this);
        // Код чата — то, чем владелец узнаёт человека: юзернейма у сервера нет.
        // Ключи приходят от сервера как есть: отчёт панели ядро не переписывает.
        title.setText(optText(user, "chatCode").isEmpty()
                ? shortHex(identity) : user.optString("chatCode"));
        title.setTextColor(getColor(blocked ? R.color.valanium_danger : R.color.valanium_white));
        title.setTextSize(13);

        TextView details = new TextView(this);
        long seen = user.optLong("lastSeen", 0);
        details.setText(getString(R.string.admin_user_line, user.optInt("devices"),
                seen > 0 ? java.text.DateFormat.getDateTimeInstance(
                        java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
                        .format(new java.util.Date(seen))
                        : getString(R.string.admin_never_seen)));
        details.setTextColor(mutedText());
        details.setTextSize(10);
        copy.addView(title);
        copy.addView(details);
        row.addView(copy);

        Button action = new Button(this, null, 0, R.style.Valanium_Button_Dark_Small);
        action.setText(blocked ? R.string.admin_open_entry : R.string.admin_close_entry);
        action.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle(blocked ? R.string.admin_open_entry : R.string.admin_close_entry)
                .setMessage(blocked ? R.string.admin_open_hint : R.string.admin_close_hint)
                .setPositiveButton(blocked ? R.string.admin_open_entry : R.string.admin_close_entry,
                        (dialog, which) -> submit(Commands.adminAction(
                                blocked ? "unblock" : "block", identity)))
                .setNegativeButton(R.string.cancel, null)
                .show());
        row.addView(action);
        return row;
    }

    private String adminLabel(String key) {
        switch (key) {
            case "users": return getString(R.string.admin_users);
            case "devices": return getString(R.string.admin_devices);
            case "profiles": return getString(R.string.admin_profiles);
            case "usernames": return getString(R.string.admin_usernames);
            case "recoveries": return getString(R.string.admin_recoveries);
            case "blocked": return getString(R.string.admin_blocked_count);
            case "queued": return getString(R.string.admin_queued);
            case "seenDay": return getString(R.string.admin_seen_day);
            default: return key;
        }
    }

    private View adminLine(String label, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(6), 0, dp(6));
        TextView left = new TextView(this);
        left.setText(label);
        left.setTextColor(mutedText());
        left.setTextSize(12);
        left.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView right = new TextView(this);
        right.setText(value);
        right.setTextColor(themeText());
        right.setTextSize(12);
        row.addView(left);
        row.addView(right);
        return row;
    }

    // --- чат и сообщения ----------------------------------------------------------

    private void chooseLanguage() {
        String[] labels = {"Русский", "English", getString(R.string.language_auto)};
        String[] codes = {"ru", "en", "auto"};
        int current = java.util.Arrays.asList(codes).indexOf(appearancePreferences.getString("language", "auto"));
        ActionSheet panel = newSheet(getString(R.string.language));
        panel.options(labels, current, which -> {
            if (which == current) return;
            appearancePreferences.edit().putString("language", codes[which]).apply();
            I18n.apply(this);
            recreate();
        });
        panel.show();
    }

    private void wireChatSettings() {
        wireAppLock();
        bindSwitch(R.id.chat_enter_sends, "enter_sends", false, checked -> applyEnterSends());
        bindSwitch(R.id.chat_confirm_delete, "confirm_delete", true, checked -> {});
        bindSwitch(R.id.chat_voice_autoplay, "voice_autoplay", false, checked -> {});
        applyEnterSends();
    }

    private void bindSwitch(int id, String key, boolean fallback,
            java.util.function.Consumer<Boolean> after) {
        Switch view = findViewById(id);
        view.setChecked(chatPreference(key, fallback));
        view.setOnCheckedChangeListener((button, checked) -> {
            appearancePreferences.edit().putBoolean(key, checked).apply();
            after.accept(checked);
        });
    }

    private boolean chatPreference(String key, boolean fallback) {
        return appearancePreferences == null ? fallback
                : appearancePreferences.getBoolean(key, fallback);
    }

    /** Enter либо отправляет, либо переносит строку — третьего у клавиатуры нет. */
    private void applyEnterSends() {
        boolean sends = chatPreference("enter_sends", false);
        composer.setImeOptions(sends ? android.view.inputmethod.EditorInfo.IME_ACTION_SEND
                : android.view.inputmethod.EditorInfo.IME_ACTION_NONE);
        composer.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | (sends ? 0 : android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE));
        composer.setOnEditorActionListener(sends ? (view, actionId, event) -> {
            send();
            return true;
        } : null);
    }

    // --- данные -------------------------------------------------------------------

    private void wireData() {
        findViewById(R.id.data_clear_cache).setOnClickListener(v -> {
            long freed = clearDirectory(getCacheDir());
            renderDataSizes();
            toast(getString(R.string.data_freed, formatBytes(freed)));
        });
        findViewById(R.id.data_clear_chats).setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle(R.string.data_clear_chats)
                .setMessage(R.string.data_chats_hint)
                .setPositiveButton(R.string.data_clear_chats, (dialog, which) -> {
                    for (String conversation : conversations.values()) {
                        if (conversation != null && !conversation.isEmpty()) {
                            submit(Commands.deleteConversation(conversation));
                        }
                    }
                    conversations.clear();
                    pages.clear();
                    renderPeers();
                    renderDataSizes();
                })
                .setNegativeButton(R.string.cancel, null)
                .show());
    }

    private void renderDataSizes() {
        TextView view = findViewById(R.id.data_sizes);
        // SQLite в режиме WAL держит свежие записи в отдельном файле: без него
        // «база» показывала бы четыре килобайта при полной переписке.
        long database = databaseFile().length()
                + new File(databaseFile().getPath() + "-wal").length()
                + new File(databaseFile().getPath() + "-shm").length();
        long cache = directorySize(getCacheDir());
        view.setText(getString(R.string.data_sizes, formatBytes(database), formatBytes(cache),
                conversations.size()));
    }

    private long directorySize(File dir) {
        File[] files = dir == null ? null : dir.listFiles();
        if (files == null) return 0;
        long total = 0;
        for (File file : files) total += file.isDirectory() ? directorySize(file) : file.length();
        return total;
    }

    private long clearDirectory(File dir) {
        File[] files = dir == null ? null : dir.listFiles();
        if (files == null) return 0;
        long freed = 0;
        for (File file : files) {
            if (file.isDirectory()) {
                freed += clearDirectory(file);
                file.delete();
            } else {
                long size = file.length();
                if (file.delete()) freed += size;
            }
        }
        return freed;
    }

    private String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return Math.round(bytes / 1024f) + " KB";
        return String.format(Locale.ROOT, "%.1f MB", bytes / 1024f / 1024f);
    }

    private void clearSearch() {
        listFilter = "";
        newPeer.setText("");
    }

    // --- запросы ------------------------------------------------------------------

    private void wireListTabs() {
        findViewById(R.id.tab_chats).setOnClickListener(v -> showList(LIST_CHATS));
        findViewById(R.id.tab_requests).setOnClickListener(v -> showList(LIST_REQUESTS));
        showList(LIST_CHATS);
    }

    private static final int LIST_CHATS = 0;
    private static final int LIST_REQUESTS = 1;

    private void showList(int list) {
        contactList.setVisibility(list == LIST_CHATS ? View.VISIBLE : View.GONE);
        requestList.setVisibility(list == LIST_REQUESTS ? View.VISIBLE : View.GONE);
        for (int id : new int[]{R.id.tab_chats, R.id.tab_requests}) {
            Button button = findViewById(id);
            boolean selected = (list == LIST_CHATS) == (id == R.id.tab_chats);
            button.setSelected(selected);
            button.setTextColor(selected ? themeText() : dimText());
        }
    }

    private void renderRequests() {
        List<RequestListItem> rows = new ArrayList<>();
        int pending = 0;
        for (Map.Entry<String, JSONObject> entry : directory.entrySet()) {
            if (!"pending".equals(entry.getValue().optString("standing"))) continue;
            pending++;
            rows.add(new RequestListItem(entry.getKey(), entry.getValue()));
        }
        ((Button) findViewById(R.id.tab_requests)).setText(
                pending == 0 ? getString(R.string.requests_label)
                             : getString(R.string.requests_label) + " · " + pending);
        if (pending == 0) {
            rows.add(new RequestListItem(null, null));
        }
        requestListAdapter.submit(rows);
        renderPeers();
    }

    private View requestCard(String device, JSONObject entry) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundResource(R.drawable.panel_glass);
        card.setPadding(dp(13), dp(12), dp(13), dp(12));
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardParams.bottomMargin = dp(7);
        card.setLayoutParams(cardParams);

        TextView name = new TextView(this);
        name.setText(entry.isNull("display_name") ? displayName(device) : entry.optString("display_name"));
        name.setTextColor(themeText());
        name.setTextSize(13);
        card.addView(name);

        TextView who = new TextView(this);
        who.setText(shortHex(device));
        who.setTextColor(mutedText());
        who.setTextSize(10);
        card.addView(who);

        if (!entry.isNull("origin")) {
            TextView origin = new TextView(this);
            origin.setText(entry.optString("origin"));
            origin.setTextColor(dimText());
            origin.setTextSize(10);
            LinearLayout.LayoutParams originParams = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            originParams.topMargin = dp(6);
            origin.setLayoutParams(originParams);
            card.addView(origin);
        }

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(38));
        actionParams.topMargin = dp(9);
        actions.setLayoutParams(actionParams);

        actions.addView(requestButton(R.string.accept, 0, () -> {
            submit(Commands.directorySet(device, "approved"));
            selectPeer(device);
        }));
        actions.addView(requestButton(R.string.decline, dp(5),
                () -> submit(Commands.directoryForget(device))));
        actions.addView(requestButton(R.string.block, dp(5),
                () -> submit(Commands.directorySet(device, "blocked"))));
        card.addView(actions);
        return card;
    }

    private Button requestButton(int caption, int leftMargin, Runnable action) {
        Button button = new Button(this, null, 0, R.style.Valanium_Segment);
        button.setText(caption);
        LinearLayout.LayoutParams params =
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        params.leftMargin = leftMargin;
        button.setLayoutParams(params);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    // --- приглашения ----------------------------------------------------------------

    private void showInvites() {
        JSONArray invites = access == null ? null : access.optJSONArray("invites");
        int count = invites == null ? 0 : invites.length();

        String[] items = new String[count + 1];
        items[0] = getString(R.string.invite_create);
        for (int i = 0; i < count; i++) {
            JSONObject invite = invites.optJSONObject(i);
            String label = invite.isNull("label") ? I18n.t("Без заметки") : invite.optString("label");
            items[i + 1] = label + (invite.optBoolean("one_time") ? I18n.t(" · одноразовая") : I18n.t(" · многоразовая"));
        }

        ActionSheet panel = newSheet(getString(R.string.invites_open));
        panel.options(items, -1, which -> {
            if (which == 0) {
                submit(Commands.passInvite("", true, 86400));
                toast(I18n.t("Ссылка создана — откройте список ещё раз"));
                return;
            }
            showInvite(invites.optJSONObject(which - 1));
        });
        panel.show();
    }

    private void showInvite(JSONObject invite) {
        String link = "valanium://invite/" + invite.optString("pass");
        ActionSheet panel = newSheet(getString(R.string.invites_open));
        panel.explanation(link);
        panel.action(getString(R.string.copy), R.drawable.ic_copy,
                () -> copyToClipboard(link, I18n.t("Ссылка скопирована")));
        panel.action(getString(R.string.invite_revoke), R.drawable.ic_delete,
                () -> submit(Commands.passRevoke(invite.optString("hash"))));
        panel.show();
    }
}
