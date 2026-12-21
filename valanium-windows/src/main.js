import { createCalls } from "./calls.js";
let audioCalls;
import { createPairing } from "./pairing.js";
let pairing;
const bulkSelection = { kind: null, ids: new Set(), conversation: null };
import { createUpdater } from "./updater.js";
import { wallpaperPhoto, prepareWallpaper } from "./wallpaper.js";
import { avatarThumbnail } from "./avatar.js";
let avatarThumbnailPending=false;
let avatarEditGeneration=0;
let wallpaperPhotoUrl = "";
import { tr, trTemplate, getLanguage, getLocale, setLanguage } from "./i18n.js";
/*
  Адреса onion-входов здесь нет намеренно.

  Их несколько, они меняются вместе с узлами, и сервер называет их сам в HELLO.
  Окно просит режим — «через Tor», — а какой именно вход открыт сегодня, решает
  ядро: см. `routes_for` в client.rs. С зашитым сюда адресом смена узла или его
  потеря требовали бы новой сборки для всех.
*/
const SERVER_URLS = Object.freeze({
  auto: "valanium://auto",
  onion: "valanium://onion",
});

/** Узлы, из которых можно выбрать второе плечо. Имена те же, что на /status. */
let connectionGeneration = 0;

/* Cloudflare направляет Relay на один из доступных узлов hop1 и hop3. */
function serverUrl() {
  const mode = preferences.transport;
  return SERVER_URLS[mode] || SERVER_URLS.onion;
}
// Версия не хранится здесь копией: её отдаёт ядро приложения (Cargo.toml).
// Хардкод в окне уже расходился с собранным бинарём, и клиент вечно
// предлагал обновиться на версию, которая на нём и стояла.
let appVersion = "…";
const { invoke } = window.__TAURI__.core;

/**
 * Кнопки окна.
 *
 * Своими командами приложения, а не через глобальный объект окна: набор
 * пространств имён в withGlobalTauri собирается по фичам сборки, и кнопки,
 * понадеявшиеся на него, молча не работали. В браузерном стенде команды просто
 * отвечают ошибкой, и это лучше, чем падение при загрузке.
 */
function windowCommand(name, args) {
  // Ошибку показываем, а не глотаем: кнопка, которая молча не работает, —
  // ровно то, с чего этот код начался.
  invoke(name, args).catch((error) => toast(trTemplate`Окно: ${error}`));
}
const { listen } = window.__TAURI__.event;
const $ = (id) => document.getElementById(id);
const CONTENT_PREFIX = "\u2063OBS1:";

const state = {
  device: "",
  identity: "",
  fingerprint: "",
  chatCode: "",
  profilesSupported: false,
  profiles: new Map(),
  pendingChatCode: null,
  conversations: new Map(),
  /** Группы и каналы: идентификатор группы -> описание и состав. */
  groups: new Map(),
  current: null,
  /** Кого зовём в группу, пока ищем его устройство по коду или имени. */
  pendingGroupInvite: null,
  /** Действие, ожидающее долговечной записи нового закреплённого ключа. */
  pendingPinAction: null,
  pendingPeer: null,
  readIds: new Set(),
  deliveryStates: new Map(),
  sentReadIds: new Set(),
  recoveryWords: "",
  recorder: null,
  lastDisconnectReason: "",
  registrationPending: false,
};
/** Локальная адресная книга участвует и в выборе отображаемого имени. */
const directory = new Map();

/** Сколько сообщений показывать при первом открытии чата. */
const PAGE_SIZE = 40;

/**
 * Переписка, уже поднятая из базы, — на время сессии.
 *
 * Ключ — идентификатор беседы, значение — `{ items, oldest, hasMore, loading,
 * scrollTop }`, где каждый `item` несёт готовый `<li>`. Благодаря этому
 * повторное открытие чата не стоит ничего: ни обращения к ядру, ни
 * расшифровки, ни повторного разбора base64 у фото и голосовых — а именно они
 * и делали переключение чатов заметно медленным.
 *
 * Только в памяти и намеренно: расшифрованный текст в localStorage пережил бы
 * закрытие приложения и обошёл бы весь смысл запечатанной базы.
 */
const history = new Map();

function chat(conversation) {
  let entry = history.get(conversation);
  if (!entry) {
    entry = { items: [], oldest: null, hasMore: true, loading: false, loaded: false, scrollTop: null };
    history.set(conversation, entry);
  }
  return entry;
}

/**
 * Открытая беседа обозначается одним ключом: для диалога это адрес устройства,
 * для группы — «g:» и её идентификатор. Так весь остальной код (история,
 * прокрутка, ответы) работает с группами без переделки.
 */
const GROUP_PREFIX = "g:";
const isGroupKey = (key) => typeof key === "string" && key.startsWith(GROUP_PREFIX);
const groupIdOf = (key) => (isGroupKey(key) ? key.slice(GROUP_PREFIX.length) : null);
const groupKey = (id) => GROUP_PREFIX + id;
const currentGroup = () => (isGroupKey(state.current) ? state.groups.get(groupIdOf(state.current)) : null);

function conversationOf(peer) {
  if (isGroupKey(peer)) return groupIdOf(peer);
  return state.conversations.get(peer)?.conversation ?? null;
}

function logicalId() {
  const bytes = crypto.getRandomValues(new Uint8Array(12));
  return [...bytes].map((value) => value.toString(16).padStart(2, "0")).join("");
}

function encodeContent(content) {
  return CONTENT_PREFIX + JSON.stringify({ v: 1, ...content });
}

function parseContent(body) {
  if (!body?.startsWith(CONTENT_PREFIX)) return { type: "text", text: body ?? "" };
  try { return JSON.parse(body.slice(CONTENT_PREFIX.length)); } catch { return { type: "text", text: body }; }
}

function applyRead(ids) {
  for (const id of ids ?? []) {
    state.readIds.add(id);
    document.querySelectorAll(`[data-message-id="${CSS.escape(id)}"]`).forEach((node) => {
      node.classList.add("read");
      const status = node.querySelector(".delivery");
      if (status) paintDelivery(status, null, true);
    });
  }
}

let readTimer;
function scheduleVisibleReads() {
  clearTimeout(readTimer);
  readTimer = setTimeout(() => {
    const peer = state.current;
    if (!peer || isGroupKey(peer) || connectionKind !== "online" || document.hidden || !document.hasFocus()
      || !settingsPage.classList.contains("hidden") || $("screen-main").classList.contains("hidden")
      || document.querySelector("dialog[open],.modal:not(.hidden)") || !permits("read_receipts", peer)) return;
    const list = $("messages");
    const viewport = list.getBoundingClientRect();
    if (!viewport.height) return;
    const ids = [];
    for (const row of list.querySelectorAll("li.in[data-message-id]")) {
      if (row.dataset.deliveryConversation !== conversationOf(peer)) continue;
      const rect = row.getBoundingClientRect();
      if (Math.min(rect.bottom, viewport.bottom) - Math.max(rect.top, viewport.top) > 8) ids.push(row.dataset.messageId);
    }
    sendRead(peer, ids);
  }, 180);
}

function sendRead(peer, ids) {
  const unique = [...new Set(ids.filter((id) => id && !state.sentReadIds.has(id)))];
  if (peer && unique.length) {
    unique.forEach((id) => state.sentReadIds.add(id));
    submit({ type: "send", recipient_device: peer, body: encodeContent({ type: "read", ids: unique }) });
  }
}

function showScreen(screen) {
  if(screen==="screen-entry")audioCalls?.close();
  if (["screen-locked", "screen-migrate", "screen-boot"].includes(screen)) pairing?.stop();
  if (screen !== "screen-main") {
    clearBulkSelection();
    document.querySelectorAll(".chat-dialog[open]").forEach(dialog => dialog.close());
  }
  if (screen === "screen-route") {
    chosenTransport = preferences.transport;
    for (const option of document.querySelectorAll(".route-option"))
      option.classList.toggle("active", option.dataset.transport === chosenTransport);
  }
  for (const id of [
    "screen-boot", "screen-locked", "screen-migrate", "screen-language",
    "screen-route", "screen-entry", "screen-recover", "screen-backup", "screen-main",
  ]) {
    $(id).classList.toggle("hidden", id !== screen);
  }
}

function showBoot(text) {
  $("boot-status").textContent = text;
  showScreen("screen-boot");
}

async function submit(command) {
  try {
    await invoke("submit", { json: JSON.stringify(command) });
    return true;
  } catch (error) {
    toast(String(error));
    return false;
  }
}

function toast(text) {
  const node = $("log");
  node.textContent = text;
  node.classList.add("visible");
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => node.classList.remove("visible"), 5000);
}

function notificationText(content) {
  if (content.type === "text") return content.text || tr("Новое сообщение");
  if (content.type === "image") return content.caption ? trTemplate`Фото · ${content.caption}` : tr("Отправлено фото");
  if (content.type === "voice") return tr("Голосовое сообщение");
  return tr("Новое сообщение");
}

function showDesktopNotification({ title, text, device = null, avatarOf = null }) {
  // Аватар — того, кто написал; беседа по щелчку — та, где он написал. В
  // группе это разные вещи.
  // Звук играет сама карточка, а не это окно: уведомление — это она, и звучать
  // должно ровно то, что показалось. Окно приложения при этом может быть
  // свёрнуто или закрыто на другой рабочий стол.
  const mode = preferences?.notificationContent ?? "hidden";
  const showSender = mode === "sender" || mode === "both";
  const showText = mode === "text" || mode === "both";
  const face = showSender ? (avatarOf ?? device) : null;
  const profile = face ? profileFor(face) : null;
  invoke("show_desktop_notification", {
    payload: {
      title: showSender ? title : "Valanium",
      text: showText ? text : "",
      initials: face ? initials(face) : "V",
      avatarMime: profile?.avatar_mime ?? null,
      avatarBase64: profile?.avatar_base64 ?? null,
      // Кому принадлежит уведомление: по щелчку карточка откроет эту беседу.
      device,
      color: preferences?.notificationColor ?? "graphite",
      size: preferences?.notificationSize ?? 85,
      position: preferences?.notificationPosition ?? "top",
      sound: preferences?.notificationSound ?? true,
      // Карточка — строка беседы, вынесенная на рабочий стол, поэтому берёт
      // оформление из тех же настроек, что и список бесед.
      theme: preferences?.theme ?? "dark",
      accent: preferences?.accent ?? "#485fff",
      radius: preferences?.radius ?? 13,
      squareAvatars: preferences?.squareAvatars ?? false,
    },
  }).catch((error) => toast(trTemplate`Уведомление: ${error}`));
}

/**
 * Состояние связи.
 *
 * Постоянной строчки «в сети» в интерфейсе больше нет: она занимала место в
 * шапке и почти всегда сообщала то, что и так очевидно — сообщения ходят.
 * Показываем только то, что требует внимания: обрыв и возвращение связи, и
 * только уведомлением, которое само уходит через пять секунд.
 */
let connectionKind = "offline";

function setConnection(kind, text) {
  const was = connectionKind;
  connectionKind = kind;
  if (kind !== was) {
    if (kind === "online") {
      renewPresence();
      scheduleVisibleReads();
    } else {
      clearTimeout(presenceTimer);
      if (was === "online") resetPeerActivity();
    }
  }
  const networkStatus = $("connection-route-state");
  if (networkStatus) {
    networkStatus.textContent = text.charAt(0).toLocaleUpperCase() + text.slice(1);
    networkStatus.dataset.state = kind;
    $("network-retry").setAttribute("aria-busy", String(kind === "connecting"));
  }
  if (kind === "offline" && was !== "offline") toast(trTemplate`Связь потеряна: ${text}`);
  // О возвращении говорим только тем, кто видел обрыв: при первом входе
  // «связь восстановлена» сообщало бы о том, чего не случалось.
  if (kind === "online" && was === "offline") toast(tr("Связь восстановлена"));
}

function short(hex) {
  if (!hex || hex.length < 16) return hex || "—";
  return `${hex.slice(0, 8)}…${hex.slice(-8)}`;
}

function initials(hex) {
  const name = directory.get(hex)?.display_name || profileFor(hex)?.display_name;
  if (name) {
    const words = name.match(/[\p{L}\p{N}]+/gu) || [name];
    return (words.length > 1 ? Array.from(words[0])[0] + Array.from(words[1])[0]
      : Array.from(words[0]).slice(0, 2).join("")).toLocaleUpperCase();
  }
  return Array.from(hex || "--").slice(0, 2).join("").toUpperCase();
}

function copyText(text, success) {
  if (!text) return;
  navigator.clipboard.writeText(text).then(
    () => toast(success),
    () => toast(tr("Не удалось скопировать")),
  );
}

// --- автоматический вход ------------------------------------------------------

$("form-migrate").addEventListener("submit", async (event) => {
  event.preventDefault();
  const button = event.submitter ?? event.currentTarget.querySelector("button[type='submit']");
  $("migration-error").textContent = "";
  button.disabled = true;
  try {
    await invoke("unlock_existing", { password: $("migration-password").value });
    $("migration-password").value = "";
    showBoot(tr("Восстанавливаем защищённый сеанс…"));
    await submit({ type: "status" });
  } catch (error) {
    $("migration-error").textContent = String(error);
  } finally {
    button.disabled = false;
  }
});

$("reset-legacy").addEventListener("click", async () => {
  const confirmed = window.confirm(
    tr("Создать новую базу? Старый аккаунт и переписка исчезнут из приложения. ")
      + tr("Исходные файлы останутся в резервной папке."),
  );
  if (!confirmed) return;

  const button = $("reset-legacy");
  $("migration-error").textContent = "";
  button.disabled = true;
  try {
    await invoke("reset_legacy_database");
    $("migration-password").value = "";
    showBoot(tr("Создаём новую защищённую базу…"));
    await submit({ type: "status" });
  } catch (error) {
    $("migration-error").textContent = String(error);
  } finally {
    button.disabled = false;
  }
});

const ONBOARDING_LANGUAGE = "valanium.onboarding.language";
const ONBOARDING_COMPLETE = "valanium.onboarding.complete";
let onboardingLanguage = getLanguage();
let chosenTransport = "onion";

const onboardingCopy = {
  ru: {
    introTitle: "valanium",
    introParts: [
      "Valanium — приватный мессенджер с надёжным сквозным шифрованием.",
      "Сообщения шифруются на вашем устройстве. К main ведут Relay через hop1 или hop3 и Tor.",
      "Приватность заложена в архитектуру. Открытый код. Номер телефона не нужен.",
    ],
    start: "Проведите, чтобы начать", next: "Продолжить", routeText: "Выберите, как приложение будет соединяться с сетью. Настройку всегда можно изменить позже.",
    relay: "Автоматический выбор доступного соединения", tor: "Только сеть Tor",
    entryTitle: "Начните с Valanium", entryLead: "Аккаунт без логина и пароля. Для восстановления сохраните сид-фразу из 24 слов.",
    routeTitle: "сервер Valanium", back: "Назад", relayTitle: "Auto",
    register: "Зарегистрироваться", recoverWords: "Восстановить по 24 словам",
    recoveryTitle: "Recovery phrase", recoveryLead: "Введите 24 слова в том же порядке. За один шаг показываются восемь слов.",
    backToRegister: "Назад к регистрации",
    backupTitle: "Запишите фразу", backupLead: "Двадцать четыре слова — это и есть ваш аккаунт. Перепишите их на бумагу и храните отдельно от компьютера. Не сохраняйте фразу в переписке, скриншотах или облаке.",
    revealWords: "Показать 24 слова", copy: "Скопировать", enterChats: "Перейти в чаты", previous: "Назад", forward: "Далее", restore: "Восстановить",
    confirmPhrase: "Я сохранил(а) 24 слова для восстановления аккаунта", security: "Сид-фраза обрабатывается только на устройстве.",
  },
  en: {
    introTitle: "valanium",
    introParts: [
      "Valanium is a private messenger with reliable end-to-end encryption.",
      "Messages are encrypted on your device. Relay through hop1 or hop3 and Tor reach the main server.",
      "Privacy by design. Open source. No phone number required.",
    ],
    start: "Slide to start", next: "Continue", routeText: "Choose how the app connects to the network. You can change this later.",
    relay: "Automatically choose an available connection", tor: "Tor network only",
    entryTitle: "Get started with Valanium", entryLead: "No login or password. Save your 24-word seed phrase to recover the account.",
    routeTitle: "Valanium server", back: "Back", relayTitle: "Auto",
    register: "Create account", recoverWords: "Recover with 24 words",
    recoveryTitle: "Recovery phrase", recoveryLead: "Enter all 24 words in the original order. Eight words are shown per step.",
    backToRegister: "Back to registration",
    backupTitle: "Write down the phrase", backupLead: "These twenty-four words are your account. Write them on paper and keep them away from the computer. Do not store them in chats, screenshots or cloud storage.",
    revealWords: "Show 24 words", copy: "Copy", enterChats: "Open chats", previous: "Back", forward: "Next", restore: "Restore",
    confirmPhrase: "I saved all 24 words needed to recover my account", security: "The seed phrase is processed on this device.",
  },
};

function applyOnboardingLanguage() {
  const copy = onboardingCopy[onboardingLanguage];
  document.documentElement.lang = onboardingLanguage;
  $("intro-title").innerHTML = copy.introTitle;
  document.querySelectorAll("[data-intro-part]").forEach((part, index) => {
    part.textContent = copy.introParts[index] || "";
  });
  $("intro-next-label").textContent = copy.start;
  $("route-next-label").textContent = copy.next;
  $("route-text").textContent = copy.routeText;
  $("route-relay-text").textContent = copy.relay;
  $("route-tor-text").textContent = copy.tor;
  $("entry-title").textContent = copy.entryTitle;
  $("entry-lead").textContent = copy.entryLead;
  $("route-title").textContent = copy.routeTitle;
  $("route-back-label").textContent = copy.back;
  $("entry-back-label").textContent = copy.back;
  $("route-relay-title").textContent = copy.relayTitle;
  $("entry-submit").textContent = copy.register;
  $("open-recover").textContent = copy.recoverWords;
  $("recover-title").textContent = copy.recoveryTitle;
  $("recover-lead").textContent = copy.recoveryLead;
  $("recover-back").querySelector("span").textContent = copy.backToRegister;
  $("backup-title").textContent = copy.backupTitle;
  $("backup-lead").textContent = copy.backupLead;
  $("backup-words-reveal").textContent = copy.revealWords;
  $("backup-words-copy").textContent = copy.copy;
  $("backup-next").textContent = copy.enterChats;
  $("backup-written").nextElementSibling.textContent = copy.confirmPhrase;
  $("screen-backup").querySelector(".security-note span:last-child").textContent = copy.security;
  $("recover-prev").querySelector("span").textContent = copy.previous;
  $("recover-next").querySelector("span").textContent = copy.forward;
  $("recover-submit").textContent = `${copy.restore} →`;
  for (const button of document.querySelectorAll("[data-language]")) {
    button.classList.toggle("active", button.dataset.language === onboardingLanguage);
  }
}

for (const button of document.querySelectorAll("[data-language]")) {
  button.addEventListener("click", () => {
    onboardingLanguage = button.dataset.language;
    localStorage.setItem(ONBOARDING_LANGUAGE, onboardingLanguage);
    setLanguage(onboardingLanguage);
  });
}
const landing = $("onboarding-landing");
let landingMotionFrame = 0;
landing.addEventListener("scroll", () => {
  if (landingMotionFrame) return;
  landingMotionFrame = requestAnimationFrame(() => {
    const progress = Math.max(0, Math.min(1, landing.scrollTop / Math.max(1, landing.clientHeight)));
    document.documentElement.style.setProperty("--welcome-phone-shift", `${(0.5 - progress) * 46}px`);
    document.documentElement.style.setProperty("--welcome-copy-shift", `${(1 - progress) * 18}px`);
    landingMotionFrame = 0;
  });
}, { passive: true });

document.querySelector(".landing-scroll-hint").addEventListener("click", () => {
  $("landing-about").scrollIntoView({ behavior: "smooth", block: "start" });
});
const landingObserver = new IntersectionObserver(([entry]) => {
  $("landing-about").classList.toggle("is-visible", entry.isIntersecting);
}, { root: $("onboarding-landing"), threshold: 0.22 });
landingObserver.observe($("landing-about"));

const startSlider = $("intro-next");
let startSliderDragging = false;
let startSliderProgress = 0;

function paintStartSlider(progress) {
  startSliderProgress = Math.max(0, Math.min(1, progress));
  startSlider.style.setProperty("--slide-progress", startSliderProgress);
  startSlider.style.setProperty("--slide-x", `${Math.max(0, startSlider.clientWidth - 64) * startSliderProgress}px`);
  startSlider.setAttribute("aria-valuenow", String(Math.round(startSliderProgress * 100)));
}

function moveStartSlider(clientX) {
  const bounds = startSlider.getBoundingClientRect();
  const thumb = 58;
  paintStartSlider((clientX - bounds.left - thumb / 2) / Math.max(1, bounds.width - thumb));
}

startSlider.addEventListener("pointerdown", (event) => {
  if (!event.target.closest(".onboarding-slider-thumb")) return;
  event.preventDefault();
  startSliderDragging = true;
  startSlider.setPointerCapture(event.pointerId);
  startSlider.classList.add("dragging");
  moveStartSlider(event.clientX);
});
startSlider.addEventListener("pointermove", (event) => {
  if (startSliderDragging) moveStartSlider(event.clientX);
});
startSlider.addEventListener("pointerup", (event) => {
  if (!startSliderDragging) return;
  startSliderDragging = false;
  startSlider.releasePointerCapture(event.pointerId);
  startSlider.classList.remove("dragging");
  if (startSliderProgress >= 0.82) {
    paintStartSlider(1);
    setTimeout(() => { paintStartSlider(0); showScreen("screen-route"); }, 120);
  } else {
    paintStartSlider(0);
  }
});
startSlider.addEventListener("pointercancel", () => {
  startSliderDragging = false;
  startSlider.classList.remove("dragging");
  paintStartSlider(0);
});
startSlider.addEventListener("keydown", (event) => {
  if (event.key === "Enter" || event.key === " ") {
    event.preventDefault();
    paintStartSlider(1);
    setTimeout(() => { paintStartSlider(0); showScreen("screen-route"); }, 120);
  }
});

$("route-back").addEventListener("click", () => {
  showScreen("screen-language");
  requestAnimationFrame(() => {
    landing.scrollTop = $("landing-about").offsetTop;
  });
});
$("entry-back").addEventListener("click", () => showScreen("screen-route"));
$("entry-connection").addEventListener("click", () => showScreen("screen-route"));
for (const option of document.querySelectorAll(".route-option")) {
  option.addEventListener("click", () => {
    chosenTransport = option.dataset.transport;
    for (const other of document.querySelectorAll(".route-option")) other.classList.toggle("active", other === option);
  });
}

$("route-next").addEventListener("click", () => {
  preferences.transport = chosenTransport;
  savePreferences();
  renderEntryConnection();
  localStorage.setItem(ONBOARDING_COMPLETE, "1");
  showScreen("screen-entry");
});
applyOnboardingLanguage();

$("form-entry").addEventListener("submit", async (event) => {
  event.preventDefault();
  pairing?.stop();
  const button = $("entry-submit");
  $("entry-error").textContent = "";
  state.registrationPending = true;
  button.disabled = true;
  button.textContent = tr("Подключаем…");
  const torOnly = preferences.transport === "onion";
  // Freeze the route before asynchronous bootstrap: UI changes must not downgrade this request.
  const registrationUrl = torOnly ? "valanium://onion" : serverUrl();
  if (torOnly) {
    preferences.transport = "onion";
    savePreferences();
    try {
      button.textContent = tr("Подготавливаем Tor…");
      await ensureOnionize();
    } catch (error) {
      $("entry-error").textContent = trTemplate`Регистрация через Tor не началась: ${error.message ?? error}`;

      state.registrationPending = false;
      button.disabled = false;
      button.textContent = tr("Зарегистрироваться");
      return;
    }
  }
  const accepted = await submit({ type: "register", url: registrationUrl, handle: null, invite: null });
  if (!accepted) {

    state.registrationPending = false;
    button.disabled = false;
    button.textContent = tr("Зарегистрироваться");
  }
});

// --- восстановление доступа ---------------------------------------------------

const recoveryWords = Array(24).fill("");
let recoveryPage = 0;

function storeRecoveryPage() {
  document.querySelectorAll("[data-recovery-word]").forEach((input, index) => {
    recoveryWords[recoveryPage * 8 + index] = input.value.trim();
  });
}

function renderRecoveryPage() {
  const grid = $("recovery-word-grid");
  grid.replaceChildren();
  for (let index = 0; index < 8; index += 1) {
    const number = recoveryPage * 8 + index + 1;
    const label = document.createElement("label");
    const marker = document.createElement("span");
    marker.textContent = String(number);
    const input = document.createElement("input");
    input.dataset.recoveryWord = String(index);
    input.type = "text";
    input.autocomplete = "off";
    input.spellcheck = false;
    input.value = recoveryWords[number - 1];
    label.append(marker, input);
    grid.append(label);
  }
  $("recover-page-label").textContent = trTemplate`Слова ${recoveryPage * 8 + 1}–${recoveryPage * 8 + 8} из 24`;
  $("recover-progress-bar").style.width = `${(recoveryPage + 1) * 33.333}%`;
  $("recover-prev").disabled = recoveryPage === 0;
  $("recover-next").classList.toggle("hidden", recoveryPage === 2);
  $("recover-submit").classList.toggle("hidden", recoveryPage !== 2);
  grid.querySelector("input")?.focus();
}

function openRecovery() {
  $("recover-error").textContent = "";
  renderRecoveryPage();
  showScreen("screen-recover");
}

$("open-recover").addEventListener("click", openRecovery);
$("recover-back").addEventListener("click", () => showScreen("screen-entry"));

/** На время восстановления блокируем отправку и показываем понятный отказ. */
async function runRecovery(form, command, busyText, idleText) {
  const button = form.querySelector(".primary-button, #recover-submit");
  $("recover-error").textContent = "";
  button.disabled = true;
  button.textContent = busyText;
  const accepted = await submit(command);
  if (!accepted) {
    button.disabled = false;
    button.textContent = idleText;
  }
}

$("form-recover-code").addEventListener("submit", (event) => {
  event.preventDefault();
  pairing?.stop();
  storeRecoveryPage();
  if (recoveryWords.some((word) => !word)) {
    $("recover-error").textContent = tr("Заполните все 24 слова");
    return;
  }
  $("recover-code").value = recoveryWords.join(" ");
  runRecovery(
    $("form-recover-code"),
    { type: "recover", url: serverUrl(), code: $("recover-code").value.trim() },
    tr("Проверяем код…"),
    tr("Восстановить"),
  );
});

$("recover-next").addEventListener("click", () => {
  storeRecoveryPage();
  recoveryPage = Math.min(2, recoveryPage + 1);
  renderRecoveryPage();
});
$("recover-prev").addEventListener("click", () => {
  storeRecoveryPage();
  recoveryPage = Math.max(0, recoveryPage - 1);
  renderRecoveryPage();
});
$("recovery-word-grid").addEventListener("paste", (event) => {
  const pasted = event.clipboardData?.getData("text").trim().split(/\s+/).filter(Boolean) ?? [];
  if (pasted.length < 2) return;
  event.preventDefault();
  const local = Number(event.target.dataset.recoveryWord || 0);
  let start = recoveryPage * 8 + local;
  if (pasted.length >= 24) start = 0;
  pasted.slice(0, 24 - start).forEach((word, index) => { recoveryWords[start + index] = word; });
  recoveryPage = Math.min(2, Math.floor(start / 8));
  renderRecoveryPage();
});

function resetRecoveryButtons() {
  const button = $("recover-submit");
  button.disabled = false;
  button.textContent = tr("Восстановить →");
}

async function boot() {
  showBoot(tr("Защищаем локальное хранилище…"));
  try {
    await listen("valanium:event", ({ payload }) => {
      try {
        const event = JSON.parse(payload);
        const handler = handlers[event.type];
        if (handler) handler(event);
        else console.debug(tr("необработанное событие"), event);
      } catch (error) {
        console.error(tr("не разобрать событие ядра"), error);
      }
    });

    const state = await invoke("auto_unlock");
    if (state === "locked") {
      // База под паролем запуска: ключ от неё не выдаст даже Windows.
      showScreen("screen-locked");
      $("lock-password").focus();
      return;
    }
    if (state === "legacy") {
      showScreen("screen-migrate");
      return;
    }
    showBoot(tr("Входим в аккаунт…"));
    await submit({ type: "status" });
  } catch (error) {
    $("boot-status").textContent = trTemplate`Не удалось запустить: ${String(error)}`;
    console.error(error);
  }
}

// --- диалоги -----------------------------------------------------------------

/**
 * Ищет каталог, не дожидаясь Enter.
 *
 * Пауза в наборе нужна не для красоты: сервер считает поиски и режет частые —
 * по запросу на букву мы упёрлись бы в предел на первом же имени.
 *
 * Показать людей «по первым буквам» нельзя: сервер хранит не имена, а их хеши,
 * и отвечает только на имя целиком. Это же и мешает постороннему выкачать
 * список всех, кто здесь есть.
 */

/**
 * Похоже ли введённое на адресата, а не на слово для поиска.
 *
 * От этого зависит, показывать ли кнопку «начать диалог»: поле одно, и по
 * тексту в нём надо понять, чего человек хочет — отфильтровать список или
 * написать новому собеседнику.
 */
function looksLikeAddress(raw) {
  return /^OBS-[A-HJ-NP-Z2-9]{5}-[A-HJ-NP-Z2-9]{5}$/i.test(raw)
    || /^[0-9a-f]{64}$/i.test(raw);
}

$("omni").addEventListener("input", () => {
  const raw = $("omni").value.trim();
  $("omni-go").classList.toggle("hidden", !looksLikeAddress(raw));
  renderConversations();
  hideSearchResult();
});

$("form-omni").addEventListener("submit", (event) => {
  event.preventDefault();
  const raw = $("omni").value.trim();
  // Enter в поле поиска не должен ничего открывать: там просто слово.
  if (!looksLikeAddress(raw)) return;
  // Новый контакт открывается по коду чата или адресу устройства.
  const peer = raw.toLowerCase();
  const chatCode = raw.toUpperCase();
  if (/^OBS-[A-HJ-NP-Z2-9]{5}-[A-HJ-NP-Z2-9]{5}$/.test(chatCode)) {
    if (!state.profilesSupported) {
      toast(tr("Сервер ещё не обновлён для кодов чата"));
      return;
    }
    state.pendingChatCode = chatCode;
    submit({ type: "profile_get", query: chatCode });
    return;
  }
  if (!/^[0-9a-f]{64}$/.test(peer)) {
    toast(tr("Введите код OBS-ABCDE-23456 или полный адрес устройства"));
    return;
  }
  if (peer === state.device) {
    toast(tr("Это адрес вашего устройства"));
    return;
  }
  $("omni").value = "";
  if (!state.conversations.has(peer)) {
    state.conversations.set(peer, { conversation: null, unread: 0 });
  }
  renderConversations();
  selectConversation(peer);
});


function profileFor(device) {
  return state.profiles.get(device) ?? null;
}

async function editDisplayName(device, own) {
  const current = own ? profileFor(device)?.display_name : directory.get(device)?.display_name;
  const modal = document.createElement("dialog"); modal.className = "chat-dialog rename-dialog";
  const form = document.createElement("form");
  const title = document.createElement("h2"); title.textContent = tr(own ? "Имя профиля" : "Локальное имя контакта");
  const hint = document.createElement("p"); hint.className = "modal-copy";
  hint.textContent = tr(own ? "Видимость задаётся в настройках имени профиля. Поиск по имени отсутствует."
    : "Видно только на этом устройстве. Пустое имя возвращает подпись из профиля.");
  const input = document.createElement("input"); input.type = "text"; input.maxLength = 80; input.value = current || "";
  const buttons = document.createElement("div"); buttons.className = "setting-actions";
  const cancel = document.createElement("button"); cancel.type = "button"; cancel.className = "ghost-button";
  cancel.textContent = tr("Отмена"); cancel.onclick = () => modal.close();
  const save = document.createElement("button"); save.type = "submit"; save.className = "ghost-button"; save.textContent = tr("Сохранить");
  buttons.append(cancel, save); form.append(title, hint, input, buttons); modal.append(form); document.body.append(modal);
  input.setAttribute("aria-label", title.textContent);
  modal.setAttribute("aria-label", title.textContent);
  modal.addEventListener("close", () => modal.remove(), {once:true});
  modal.showModal();
  form.addEventListener("submit", async event => {
    event.preventDefault(); save.disabled = true;
    const ok = await submit(own ? {type:"profile_name",name:input.value} : {type:"contact_name",device,name:input.value});
    if (ok) modal.close();
    else { hint.textContent = $("log").textContent; save.disabled = false; }
  });
  input.focus(); input.select();
}

function displayName(device) {
  const profile = profileFor(device);
  const known = directory.get(device);
  if (known?.display_name) return known.display_name;
  if (profile?.display_name) return profile.display_name;
  if (profile?.chat_code) return profile.chat_code;
  return trTemplate`Пользователь ${initials(device)}`;
}

/**
 * Значки: слово на проводе, глиф на экране.
 *
 * Сервер хранит короткое слово из закрытого списка, а не картинку, — иначе
 * рядом с чужим именем можно было бы показать что угодно. Незнакомое слово не
 * рисуется вовсе: у нового сервера список может оказаться длиннее нашего.
 */
const EMBLEMS = [
  ["none", "—"], ["star", "★"], ["moon", "☾"], ["leaf", "❦"], ["flame", "✦"], ["drop", "❉"],
  ["bolt", "⚡"], ["heart", "♥"], ["anchor", "⚓"], ["crown", "♛"], ["orbit", "◎"], ["shield", "⛨"],
];

const PROFILE_COLORS = [
  ["none", tr("Без цвета"), "var(--muted)"], ["white", tr("Белый"), "#f4f4f4"], ["blue", tr("Синий"), "#70a8ff"],
  ["violet", tr("Фиолетовый"), "#a98cff"], ["green", tr("Зелёный"), "#67d4a3"],
  ["coral", tr("Коралловый"), "#ed8674"], ["amber", tr("Янтарный"), "#e7b75f"],
  ["teal", tr("Бирюзовый"), "#5fd0c7"], ["rose", tr("Розовый"), "#ee8ab4"],
];

function emblemGlyph(key) {
  if (!key || key === "none") return "";
  return EMBLEMS.find(([name]) => name === key)?.[1] ?? "";
}

function profileColor(key) {
  if (!key || key === "none") return "";
  return PROFILE_COLORS.find(([name]) => name === key)?.[2] ?? "";
}

/** Пишет имя и ставит значок справа от него. */
function paintName(node, device) {
  const profile = profileFor(device);
  node.textContent = displayName(device);
  // Цвет достаётся подложке аватара, а не буквам: см. paintTint.
  node.style.color = "";
}

/**
 * Красит подложку профиля выбранным цветом.
 *
 * Именно подложку, а не текст: тёмно-синие или фиолетовые буквы на почти
 * чёрном фоне читаются плохо, и половина палитры оказалась бы негодной.
 * Подложка остаётся заметной при любом цвете, а текст — белым.
 */
function paintTint(node, color) {
  if (!node) return;
  node.style.setProperty("--tint", "transparent");
  node.classList.remove("tinted");
}

/**
 * Подложка аватара — тот же градиент, что в мобильном клиенте.
 *
 * Палитра, порядок цветов и способ выбора повторяют `avatarPlaceholder()` из
 * MainActivity, включая хеш строки по правилу Java. Это не педантизм: один и
 * тот же собеседник обязан получить один и тот же цвет на телефоне и на ПК,
 * иначе два списка бесед выглядят как списки разных людей.
 */
const AVATAR_PALETTE = [
  ["#8b6ff6", "#5e4fdb"], ["#ff7a54", "#ee4a4f"], ["#ffb952", "#ff843d"],
  ["#50ccab", "#2d99bc"], ["#5c8ef7", "#7259de"], ["#e65eb1", "#9a51d2"],
  ["#40bede", "#2979d6"], ["#9ed65c", "#34a86e"],
];

/** Хеш строки по правилу Java: тот же индекс палитры, что на телефоне. */
function javaHash(text) {
  let hash = 0;
  for (let index = 0; index < text.length; index += 1) {
    hash = (Math.imul(31, hash) + text.charCodeAt(index)) | 0;
  }
  return hash;
}

function avatarGradient(seed) {
  const size = AVATAR_PALETTE.length;
  const [start, end] = AVATAR_PALETTE[((javaHash(seed || "") % size) + size) % size];
  return `linear-gradient(135deg,${start},${end})`;
}

function applyAvatar(node, device) {
  const profile = profileFor(device);
  if (profile?.avatar_base64 && profile?.avatar_mime) {
    node.textContent = "";
    node.style.backgroundImage = `url(data:${profile.avatar_mime};base64,${profile.avatar_base64})`;
    node.classList.add("has-avatar");
    node.classList.remove("tinted");
    return;
  }
  const text = initials(device);
  node.textContent = text;
  node.classList.remove("has-avatar", "tinted");
  node.style.backgroundImage = avatarGradient(device);
}

/**
 * Когда в беседе последний раз что-то происходило.
 *
 * Пока этого не было, список стоял в порядке, в котором беседы попали в Map, —
 * то есть в случайном для человека. Найти того, кто написал минуту назад,
 * приходилось глазами по всему списку.
 */
function touchConversation(key, at = Date.now()) {
  const entry = state.conversations.get(key);
  if (entry) entry.updatedAt = Math.max(entry.updatedAt ?? 0, at);
  // Ключ группы в списке — с префиксом; в state.groups она лежит по своему id.
  const group = state.groups.get(key.startsWith(GROUP_PREFIX) ? key.slice(GROUP_PREFIX.length) : key);
  if (group) group.updatedAt = Math.max(group.updatedAt ?? 0, at);
}

/** Беседа без единого сообщения не должна прыгать наверх: ей нечем. */
function recency(entry) {
  return entry.updatedAt ?? 0;
}

function previewText(body) {
  const content = parseContent(body);
  if (content.type === "read") return "";
  return notificationText(content).replace(/\s+/g, " ").trim();
}

function setConversationPreview(conversation, body, at = Date.now(), outgoing = false) {
  const text = previewText(body);
  if (!text) return;
  const preview = outgoing ? `${tr("Вы: ")}${text}` : text;
  const group = state.groups.get(conversation);
  if (group) {
    group.preview = preview;
    group.updatedAt = Math.max(group.updatedAt ?? 0, at ?? 0);
    return;
  }
  const peer = peerOf(conversation);
  const entry = peer ? state.conversations.get(peer) : null;
  if (entry) {
    entry.preview = preview;
    entry.updatedAt = Math.max(entry.updatedAt ?? 0, at ?? 0);
  }
}

const CALL_PREVIEWS = {
  incoming: "Входящий звонок", ringing: "Исходящий звонок", timeout: "Пропущенный звонок",
  declined: "Звонок отклонён", ended: "Звонок завершён",
};

/** A call is conversation activity too: it lifts the chat and shows in its preview. */
function noteCall(peer, status) {
  const label = CALL_PREVIEWS[status];
  const entry = peer ? state.conversations.get(peer) : null;
  if (!label || !entry) return;
  entry.preview = `\u{1F4DE} ${tr(label)}`;
  entry.updatedAt = Date.now();
  renderConversations();
}

function pinnedChats() {
  return new Set(preferences.pinnedChats?.[state.device] ?? []);
}
function clearBulkSelection() {
  bulkSelection.kind = null; bulkSelection.ids.clear(); bulkSelection.conversation = null;
  document.querySelectorAll(".bulk-selected").forEach(node => node.classList.remove("bulk-selected"));
  document.getElementById("bulk-toolbar")?.remove();
}
function toggleBulkSelection(kind, id) {
  if (bulkSelection.kind !== kind) clearBulkSelection();
  bulkSelection.kind = kind;
  bulkSelection.conversation = conversationOf(state.current);
  if (!bulkSelection.ids.delete(id)) bulkSelection.ids.add(id);
  if (!bulkSelection.ids.size) { clearBulkSelection(); return; }
  paintBulkSelection();
}
function paintBulkSelection() {
  document.getElementById("bulk-toolbar")?.remove();
  for (const node of document.querySelectorAll("#messages li[data-message-id]")) {
    node.classList.toggle("bulk-selected", bulkSelection.kind === "messages" && bulkSelection.ids.has(node.dataset.messageId));
  }
  for (const node of document.querySelectorAll("#conversations li[data-peer]")) {
    node.classList.toggle("bulk-selected", bulkSelection.kind === "chats" && bulkSelection.ids.has(node.dataset.peer));
  }
  if (!bulkSelection.kind) return;
  const toolbar = document.createElement("div");
  toolbar.id = "bulk-toolbar"; toolbar.setAttribute("role", "toolbar");
  const count = document.createElement("b"); count.textContent = `${tr("Выбрано")}: ${bulkSelection.ids.size}`;
  toolbar.append(count);
  const action = (label, run) => {
    const button = document.createElement("button"); button.type = "button"; button.textContent = tr(label);
    button.addEventListener("click", run); toolbar.append(button);
  };
  action(bulkSelection.kind === "chats" ? "Закрепить / открепить" : "Копировать", () => {
    if (bulkSelection.kind === "chats") {
      const pins = pinnedChats();
      const unpin = [...bulkSelection.ids].every(id => pins.has(id));
      for (const id of bulkSelection.ids) unpin ? pins.delete(id) : pins.add(id);
      preferences.pinnedChats ??= {};
      preferences.pinnedChats[state.device] = [...pins]; savePreferences();
      clearBulkSelection(); renderConversations();
    } else {
      const text = [...$("messages").querySelectorAll("li[data-message-id]")]
        .filter(node => bulkSelection.ids.has(node.dataset.messageId))
        .map(node => node.dataset.copyText).filter(Boolean).join("\n");
      if (text) copyText(text, tr("Скопировано")); else toast(tr("Нет текста для копирования"));
      clearBulkSelection();
    }
  });
  action("Удалить у себя", () => {
    const kind = bulkSelection.kind, ids = [...bulkSelection.ids], conversation = bulkSelection.conversation;
    const commands = ids.map(id => isGroupKey(id)
      ? { type: "group_forget", group: groupIdOf(id) }
      : { type: "delete_conversation", conversation: state.conversations.get(id)?.conversation })
      .filter(command => command.group || command.conversation);
    confirmAction(`${tr("Удалить у себя")} · ${ids.length}`, tr("Данные исчезнут с этого устройства. У собеседника они останутся."), () => {
      if (kind === "chats") for (const command of commands) submit(command);
      else for (const id of ids) submit({ type: "delete_message", conversation, id, for_both: false });
      clearBulkSelection();
    });
  });
  action("Отмена", clearBulkSelection);
  document.body.append(toolbar);
}
$("messages").addEventListener("click", event => {
  const node = event.target.closest("li[data-message-id]");
  if (!node || (bulkSelection.kind !== "messages" && !event.ctrlKey && !event.metaKey)) return;
  event.preventDefault(); event.stopImmediatePropagation();
  toggleBulkSelection("messages", node.dataset.messageId);
}, true);

function appendRecency(button, entry) {
  const ms = recency(entry);
  if (!ms) return;
  const date = new Date(ms);
  if (Number.isNaN(date.valueOf())) return;
  const time = document.createElement("time");
  time.dateTime = date.toISOString();
  time.textContent = date.toDateString() === new Date().toDateString()
    ? date.toLocaleTimeString(getLocale(), {hour:"2-digit", minute:"2-digit", hour12:preferences.clock === "12"})
    : date.toLocaleDateString(getLocale(), {day:"numeric", month:"short"});
  button.append(time);
}

function renderConversations() {
  const calls = $("desk-calls").getAttribute("aria-pressed") === "true";
  const list = $("conversations");
  // Адрес и код в поле — это не запрос к списку: список не фильтруем.
  const raw = $("omni").value.trim();
  const query = looksLikeAddress(raw) ? "" : raw.toLowerCase();
  /*
    Список перестраивается целиком на каждое сообщение, и вместе с ним
    обнулялась прокрутка: человек листал список, приходило чужое сообщение —
    и его отбрасывало наверх. Со стороны это выглядит как самопроизвольный
    прыжок интерфейса, причём тем чаще, чем оживлённее переписка.

    Запоминаем позицию до перестройки и возвращаем после. Заодно гасим
    плавную прокрутку на это время: с ней возврат сам превращается в анимацию.
  */
  const keepScroll = list.scrollTop;
  const smooth = list.style.scrollBehavior;
  list.style.scrollBehavior = "auto";
  list.innerHTML = "";
  let visible = 0;

  // Группы и диалоги живут в одном списке, но раскладываются раздельно —
  // сортируем каждый набор по своей свежести.
  const groupsByRecency = [...state.groups].sort((a, b) => recency(b[1]) - recency(a[1]));
  const pins = pinnedChats();
  const chatsByRecency = [...state.conversations].sort((a, b) =>
    Number(pins.has(b[0])) - Number(pins.has(a[0])) || recency(b[1]) - recency(a[1]));

  for (const [id, group] of groupsByRecency) {
    if (calls) break;
    const searchable = `${group.title} ${group.kind}`.toLowerCase();
    if (query && !searchable.includes(query)) continue;
    visible += 1;
    const key = groupKey(id);

    const item = document.createElement("li");
    item.classList.toggle("active", key === state.current);
    item.dataset.peer = key;
    item.classList.toggle("bulk-selected", bulkSelection.kind === "chats" && bulkSelection.ids.has(key));
    const button = document.createElement("button");
    button.type = "button";
    button.className = "conversation-button";
    button.title = group.title;
    button.addEventListener("contextmenu", event => { event.preventDefault(); toggleBulkSelection("chats", key); });

    const avatar = document.createElement("span");
    avatar.className = "conversation-avatar group";
    avatar.textContent = group.kind === "channel" ? "◈" : "◇";

    const copy = document.createElement("span");
    copy.className = "conversation-copy";
    const name = document.createElement("b");
    name.textContent = (pins.has(key) ? "📌 " : "") + (group.title || tr("Без названия"));
    const tag = document.createElement("span");
    tag.className = "kind-tag";
    // «Закрытый» — чтобы не спутать с публичным каналом на вкладке рядом:
    // там содержимое лежит у сервера открытым, здесь — зашифровано.
    tag.textContent = group.kind === "channel" ? tr("закрытый канал") : tr("группа");
    name.appendChild(tag);
    const preview = document.createElement("span");
    const count = group.members?.length ?? 0;
    preview.textContent = group.preview || (count > 0 ? trTemplate`участников: ${count}` : tr("пока только вы"));
    copy.append(name, preview);
    button.append(avatar, copy);
    appendRecency(button, group);

    if (group.unread > 0) {
      const badge = document.createElement("span");
      badge.className = "badge";
      badge.textContent = String(group.unread);
      button.appendChild(badge);
    }
  /*
      Повторное нажатие на уже открытый чат не делает ничего.

      Раньше оно перезапускало открытие целиком: список слева перерисовывался,
      лента перечитывалась, и всё это дёргалось на глазах — при том, что человек
      не просил ничего менять, он ткнул в то, что и так открыто.

      Проверка стоит здесь, а не внутри selectConversation: та вызывается ещё и
      для обновления открытой группы, и ранний выход там сломал бы обновление.
    */
    button.addEventListener("click", () => {
      if (bulkSelection.kind === "chats") { toggleBulkSelection("chats", key); return; }
      if (state.current === key) return;
      selectConversation(key);
    });
    item.appendChild(button);
    list.appendChild(item);
  }

  for (const [peer, entry] of chatsByRecency) {
    if (calls && (!/^[a-f0-9]{64}$/.test(peer) || peer === state.device)) continue;
    const profile = profileFor(peer);
    const searchable = `${displayName(peer)} ${peer} ${profile?.handle ?? ""} ${profile?.chat_code ?? ""}`.toLowerCase();
    if (query && !searchable.includes(query)) continue;
    visible += 1;
    const item = document.createElement("li");
    item.classList.toggle("active", !calls && peer === state.current);
    item.dataset.peer = peer;
    item.classList.toggle("bulk-selected", bulkSelection.kind === "chats" && bulkSelection.ids.has(peer));

    const button = document.createElement("button");
    button.type = "button";
    button.className = "conversation-button";
    button.title = peer;
    button.addEventListener("contextmenu", event => {
      event.preventDefault(); toggleBulkSelection("chats", peer);
    });

    const avatar = document.createElement("span");
    avatar.className = "conversation-avatar";
    applyAvatar(avatar, peer);

    const copy = document.createElement("span");
    copy.className = "conversation-copy";
    const name = document.createElement("b");
    paintName(name, peer);
    if (pins.has(peer)) name.prepend("📌 ");
    const preview = document.createElement("span");
    const typing = typingPeers.has(peer);
    avatar.classList.toggle("online", isOnline(peer));
    preview.classList.toggle("typing", typing && !calls);
    preview.textContent = typing ? tr("печатает…") : entry.preview || (entry.conversation ? tr("Сообщений пока нет") : tr("Новое устройство"));
    copy.append(name, preview);
    button.append(avatar, copy);
    if (calls) {
      preview.textContent = tr("Позвонить");
      button.append($("desk-calls").querySelector("svg").cloneNode(true));
    } else appendRecency(button, entry);

    if (!calls && entry.unread > 0) {
      const badge = document.createElement("span");
      badge.className = "badge";
      badge.textContent = String(entry.unread);
      button.appendChild(badge);
    }
    button.addEventListener("click", () => {
      if (bulkSelection.kind === "chats") { toggleBulkSelection("chats", peer); return; }
      if (calls) {
        confirmAction(tr("Позвонить") + "?", displayName(peer), () => void audioCalls.start(peer));
        return;
      }
      // См. пояснение выше: уже открытый чат не переоткрываем.
      if (state.current === peer) return;
      selectConversation(peer);
    });
    item.appendChild(button);
    list.appendChild(item);
  }

  // Pinned personal chats and groups share the same top section.
  [...list.children].sort((a, b) => Number(pins.has(b.dataset.peer))-Number(pins.has(a.dataset.peer)))
    .forEach(item => list.append(item));
  syncUnread();

  if (visible === 0) {
    const empty = document.createElement("li");
    empty.className = "empty-list";
    empty.textContent = query ? tr("Ничего не найдено") : tr("Пока нет диалогов");
    list.appendChild(empty);
  }

  // Возвращаем прокрутку туда, где человек её оставил. Ограничение сверху
  // обязательно: список мог укоротиться, и прежнее значение оказалось бы за
  // концом — браузер молча приведёт его к максимуму, но уже после отрисовки,
  // то есть с заметным прыжком.
  list.scrollTop = Math.min(keepScroll, Math.max(0, list.scrollHeight - list.clientHeight));
  list.style.scrollBehavior = smooth;
}

function selectConversation(peer) {
  clearBulkSelection();
  // Позицию покидаемого чата запоминаем: вернуться в середину переписки и
  // оказаться внизу — это потерянное место чтения.
  const leaving = conversationOf(state.current);
  if (leaving && history.has(leaving)) {
    history.get(leaving).scrollTop = atBottom($("messages")) ? null : $("messages").scrollTop;
  }

  if (state.current !== peer) stopTyping();
  state.current = peer;
  const group = isGroupKey(peer) ? state.groups.get(groupIdOf(peer)) : null;
  const entry = state.conversations.get(peer);
  // Сколько было непрочитано — запоминаем до обнуления: черта ставится по
  // этому числу, а счётчик к моменту отрисовки уже будет нулём.
  const wasUnread = (entry?.unread ?? 0) || (isGroupKey(peer) ? (group?.unread ?? 0) : 0);
  if (entry) entry.unread = 0;
  if (group) {
    group.unread = 0;
    $("peer-device").textContent = group.title || tr("Без названия");
    $("peer-device").style.color = "";
    $("peer-device").title = group.title;
    $("peer-avatar").textContent = group.kind === "channel" ? "◈" : "◇";
    $("peer-avatar").style.backgroundImage = "";
    // Сверять нечего: отпечаток есть у человека, а не у группы.
    $("verify").disabled = true;
  } else {
    paintName($("peer-device"), peer);
    $("peer-device").title = peer;
    applyAvatar($("peer-avatar"), peer);
    $("verify").disabled = false;
  }
  $("invite-to-group").classList.toggle("hidden", !group);
  $("leave-group").classList.toggle("hidden", !group);
  $("verify").classList.toggle("hidden", Boolean(group));
  document.querySelectorAll(".chat-dialog[open]").forEach(dialog => dialog.close());
  // Ответ и надпись «печатает» относились к прошлому чату.
  replyingTo = null;
  renderReplyBar();
  refreshPeerState();
  scheduleVisibleReads();
  $("chat-header").classList.remove("hidden");
  $("form-send").classList.remove("hidden");
  $("chat-empty").classList.add("hidden");
  $("messages").classList.remove("hidden");
  // В чужом канале писать нельзя: пишет только владелец. Ограничение честное —
  // отправленное всё равно отвергнут получатели.
  const readOnly = Boolean(group) && (group.history_only || (group.kind === "channel" && group.owner !== state.device));
  for (const id of ["composer", "send", "attach-image", "record-voice", "emoji-open"]) {
    $(id).disabled = readOnly;
  }
  $("composer").placeholder = group?.history_only ? tr("История группы. Для отправки пригласите это устройство в группу.") : readOnly ? tr("В этот канал пишет только владелец") : tr("Сообщение…");
  renderConversations();

  // Через conversationOf, а не через entry: у группы записи в state.conversations
  // нет вовсе, и по entry её переписка не рисовалась и не подгружалась.
  const open = conversationOf(peer);
  if (open) {
    const cached = chat(open);
    // Уже открывали — показываем мгновенно и в базу не ходим.
    paintConversation(open, wasUnread);
    if (!cached.loaded) loadOlder(open);
  } else {
    $("messages").replaceChildren();
  }

  if (!group && state.profilesSupported && !state.profiles.has(peer)) {
    submit({ type: "profile_get", query: peer });
  }
  if (!readOnly) $("composer").focus();
}

/**
 * Догрузка старого — по приближении к верху, а не по достижении.
 *
 * Запас в один экран нужен, чтобы страница успела прийти до того, как человек
 * упрётся в пустоту: обращение к ядру асинхронное, и «дожать до края и ждать»
 * читается как зависание.
 */
$("messages").addEventListener("scroll", () => {
  updateJumpButton();
  const conversation = conversationOf(state.current);
  if (!conversation) return;
  const list = $("messages");
  if (list.scrollTop < list.clientHeight) loadOlder(conversation);
});

function closeImageViewer() {
  $("image-viewer").classList.add("hidden");
  $("image-viewer-photo").removeAttribute("src");
}
$("messages").addEventListener("click", (event) => {
  const image = event.target.closest(".message-image");
  if (!image) return;
  $("image-viewer").dataset.recipient = state.current;
  $("image-viewer-photo").src = image.src;
  $("image-viewer-photo").alt = image.alt;
  const caption = image.alt === tr("Фото") ? "" : image.alt;
  $("image-viewer-caption").textContent = caption;
  $("image-viewer-caption").classList.toggle("hidden", !caption);
  $("image-viewer").classList.remove("hidden");
  $("image-viewer-close").focus();
});
$("image-viewer-edit").addEventListener("click", async () => {
  const uri = $("image-viewer-photo").src;
  const recipient = $("image-viewer").dataset.recipient;
  if (!uri.startsWith("data:image/")) return;
  const file = await (await fetch(uri)).blob();
  closeImageViewer();
  await openEditor(file, "message", recipient);
});
$("image-viewer-close").addEventListener("click", closeImageViewer);
$("image-viewer").addEventListener("click", (event) => {
  if (event.target === $("image-viewer")) closeImageViewer();
});

// Only the core can verify a code. Bind the input to the device shown in the dialog.
const keyDialog = $("verification");
const proof = $("verification-proof");
function verificationState(verified) {
  keyDialog.dataset.verified = String(verified);
  $("verification-state").textContent = tr(verified ? "Проверено" : "Не проверено");
}
function proofError(message) {
  $("key-error").textContent = message;
  proof.setAttribute("aria-invalid", String(Boolean(message)));
  proof.readOnly = false;
  $("verification-confirm").disabled = !proof.value.trim();
}
for (const dialog of [keyDialog, $("peer-modal")]) {
  dialog.addEventListener("click", event => {
    if (event.target !== dialog) return;
    const rect = dialog.getBoundingClientRect();
    if (event.clientX < rect.left || event.clientX > rect.right ||
        event.clientY < rect.top || event.clientY > rect.bottom) dialog.close();
  });
  dialog.addEventListener("close", scheduleVisibleReads);
}
$("verification-close").onclick = () => keyDialog.close();
keyDialog.addEventListener("close", () => {
  if (keyDialog.open) return;
  proof.value = "";
  delete keyDialog.dataset.peer;
  $("safety-number").textContent = "";
  $("epoch-code").textContent = "";
});
proof.addEventListener("input", () => proofError(""));
$("verification-form").addEventListener("submit", async event => {
  event.preventDefault();
  const peer = keyDialog.dataset.peer;
  if (!keyDialog.open || !peer || peer !== state.current || !proof.value.trim()) return;
  if (proof.readOnly) return;
  proof.readOnly = true;
  $("verification-confirm").disabled = true;
  const ok = await submit({type:"verification_confirm", peer_device:peer, proof:proof.value.trim()});
  if (!ok && keyDialog.dataset.peer === peer) proofError(tr("Не удалось сверить код. Попробуйте ещё раз."));
});

$("verify").addEventListener("click", () => {
  if (state.current) submit({ type: "verify", peer_device: state.current });
});
$("verify").setAttribute("aria-haspopup", "dialog");

$("form-send").addEventListener("submit", async (event) => {
  event.preventDefault();
  // Возвращаем каретку сразу, до ожидания сети, в том числе при пустой отправке.
  $("composer").focus({ preventScroll: true });
  const body = $("composer").value.trim();
  if (!body || !state.current) return;
  stopTyping();
  $("composer").value = "";
  resizeComposer();
  updateComposerCalculation();

  // Режим правки: сообщение не отправляется заново, а заменяется на месте.
  // Новый идентификатор здесь был бы ошибкой — по нему собеседник не найдёт,
  // что именно менять.
  if (editing) {
    const { id } = editing;
    const conversation = conversationOf(state.current);
    editing = null;
    renderEditBar();
    const fresh = encodeContent({ type: "text", id, text: body });
    if (await submit({ type: "edit_message", conversation, id, body: fresh, for_both: true })) {
      applyEdit(conversation, id, fresh);
    }
    return;
  }

  state.pendingPeer = state.current;
  const content = { type: "text", id: logicalId(), text: body };
  if (replyingTo) {
    content.reply = { id: replyingTo.id, text: replyingTo.text };
    replyingTo = null;
    renderReplyBar();
  }
  const accepted = isGroupKey(state.current)
    ? await submit({ type: "group_send", group: groupIdOf(state.current), body: encodeContent(content) })
    : await submit({ type: "send", recipient_device: state.current, body: encodeContent(content) });
  if (accepted) {
    appendMessage(
      { outgoing: true, body: encodeContent(content), created_at: Date.now() },
      conversationOf(state.current),
    );
  }
});

$("send").addEventListener("mousedown", (event) => {
  if (event.button === 0) event.preventDefault();
});

function resizeComposer() {
  const composer = $("composer");
  composer.style.height = "auto";
  composer.style.height = `${Math.min(composer.scrollHeight, 130)}px`;
  $("form-send").closest(".chat-panel")?.style.setProperty("--composer-space", `${$("form-send").offsetHeight + 24}px`);
}

$("composer").addEventListener("input", resizeComposer);
$("composer").addEventListener("keydown", (event) => {
  if (event.key !== "Enter") return;
  // В режиме Ctrl+Enter обычный Enter обязан переносить строку, а не отправлять
  // недописанное: ради этого режим и включают.
  const wantsSend = preferences.sendKey === "ctrl"
    ? event.ctrlKey || event.metaKey
    : !event.shiftKey && !event.ctrlKey && !event.metaKey;
  if (wantsSend) {
    event.preventDefault();
    $("form-send").requestSubmit();
  } else if ($("composer").selectionStart === $("composer").value.length) {
    const suggestion = $("composer-calculation");
    if (!suggestion.classList.contains("hidden")) {
      event.preventDefault();
      const field = $("composer");
      field.setRangeText(`${suggestion.textContent}\n`, field.value.length, field.value.length, "end");
      field.dispatchEvent(new Event("input"));
    }
  }
});

/**
 * Собирает пузырь, но никуда его не вставляет.
 *
 * Узел хранится вместе с сообщением в кэше и переиспользуется при возврате в
 * чат: заново разбирать base64 фотографии на каждое переключение незачем.
 */
function paintDelivery(label, value, read) {
  read = read || value === "read";
  label.title = deliveryLabel(value, read);
  label.setAttribute("aria-label", label.title);
  const mark = read || value === "delivered" ? label.title : {accepted:"✓", queued:"◷", sending:"…"}[value];
  label.textContent = value === "unknown" && !read ? "" : mark ?? label.title;
  const time = label.parentElement?.querySelector("time");
  if (time) time.title = label.textContent ? "" : label.title;
  label.classList.toggle("seen", read);
}

function deliveryLabel(value, read = false) {
  if (read) return tr("✓✓ прочитано");
  return ({ queued: tr("в очереди · ожидает Tor"), sending: tr("анонимная отправка…"),
    accepted: tr("✓ принято сервером"), delivered: tr("✓✓ доставлено"), expired: tr("срок доставки истёк"),
    failed: tr("не сохранено · повторите отправку"), unknown: tr("статус неизвестен") })[value] ?? tr("сохраняется…");
}

function buildMessage({ outgoing, body, created_at, delivery: evidence }, peer, deliveryConversation = conversationOf(peer)) {
  const content = parseContent(body);
  if (content.type === "read") { applyRead(content.ids); return null; }
  const item = document.createElement("li");
  item.className = outgoing ? "out" : "in";
  if (content.id) item.dataset.messageId = content.id;
  item.dataset.copyText = content.text || content.caption || "";
  item.dataset.deliveryConversation = deliveryConversation ?? "";
  const avatar = document.createElement("span");
  avatar.className = "message-avatar";
  applyAvatar(avatar, outgoing ? state.device : peer);
  item.appendChild(avatar);
  const text = document.createElement("div");
  text.className = "body";

  if (content.reply?.text) {
    const quote = document.createElement("div");
    quote.className = "reply-quote";
    const who = document.createElement("b");
    who.textContent = tr("В ответ на");
    quote.append(who, document.createTextNode(content.reply.text));
    text.appendChild(quote);
  }

  // Входящее вложение показывается, только если это разрешено правилами.
  // Своё собственное проверять незачем.
  const rule = CONTENT_RULE[content.type];
  if (!outgoing && rule && !permits(rule, peer)) {
    text.appendChild(blockedAttachment(content, () => {
      const shown = buildMessage({ outgoing, body, created_at }, null);
      if (shown) item.replaceWith(shown.node);
    }));
  } else if (content.type === "voice" && content.data && content.mime) {
    text.appendChild(voiceBubble(content));
  } else if (content.type === "image" && content.data && content.mime) {
    const image = document.createElement("img");
    image.className = "message-image";
    image.src = `data:${content.mime};base64,${content.data}`;
    image.alt = content.caption || tr("Фото");
    text.appendChild(image);
    if (content.caption) {
      const caption = document.createElement("div");
      caption.className = "photo-caption";
      caption.textContent = content.caption;
      text.appendChild(caption);
    }
  } else {
    // Именно узлами, а не textContent: присваивание стёрло бы цитату, которую
    // мы только что вставили выше.
    text.append(...linkify(content.text ?? body));
  }
  const time = document.createElement("time");
  time.textContent = new Date(created_at).toLocaleTimeString(getLocale(), {
    hour: "2-digit",
    minute: "2-digit",
    hour12: preferences.clock === "12",
  });
  item.appendChild(text);
  const meta = document.createElement("div");
  meta.className = "message-meta";
  meta.appendChild(time);
  if (outgoing && content.id) {
    const delivery = document.createElement("span");
    delivery.className = "delivery";
    const saved = evidence;
    const key = `${deliveryConversation ?? ""}:${content.id}`;
    if (saved !== undefined) state.deliveryStates.set(key, saved ?? "unknown");
    paintDelivery(delivery, state.deliveryStates.get(key), state.readIds.has(content.id));
    meta.appendChild(delivery);
    if (!delivery.textContent) time.title = delivery.title;
  }
  item.appendChild(meta);
  return { content, node: item };
}

/*
  Ссылки в тексте сообщения.

  Разбираем сами, а не отдаём разметке: текст пришёл от собеседника, и
  собирать из него HTML нельзя ни при каких обстоятельствах. Здесь строятся
  узлы — вставить тег через такую границу невозможно.

  Хвостовая пунктуация в ссылку не входит: «зайди на https://example.com.» — это
  предложение с точкой, а не адрес с точкой на конце. Скобку отрезаем только
  непарную: в адресах вроде ru.wikipedia.org/wiki/Обсидиан_(порода) она своя.

  Голый домен без схемы и без www ссылкой не считается намеренно. Иначе «и т.д.»
  и «версия 1.5.6» превращались бы в ссылки, а подчёркнутый мусор посреди фразы
  выглядит поломкой — в отличие от неподчёркнутого адреса, который человек
  просто скопирует.
*/
const LINK_PATTERN = /(https?:\/\/[^\s<>"']+|(?:^|\s)(?:www\.)[^\s<>"']+)/gi;

function linkify(raw) {
  const text = String(raw ?? "");
  const nodes = [];
  let at = 0;

  for (const match of text.matchAll(LINK_PATTERN)) {
    const lead = match[0].length - match[0].trimStart().length;
    const start = match.index + lead;
    let found = match[0].trimStart();

    // Отрезаем то, что человек дописал после адреса, а не в него.
    let trimmed = "";
    for (;;) {
      const last = found.at(-1);
      if (last && ".,;:!?»\"'".includes(last)) {
        trimmed = last + trimmed;
        found = found.slice(0, -1);
        continue;
      }
      if (last === ")" && !found.includes("(")) {
        trimmed = last + trimmed;
        found = found.slice(0, -1);
        continue;
      }
      break;
    }
    if (found.length < 4) continue;

    if (start > at) nodes.push(document.createTextNode(text.slice(at, start)));
    nodes.push(linkNode(found));
    if (trimmed) nodes.push(document.createTextNode(trimmed));
    at = start + found.length + trimmed.length;
  }

  if (at < text.length) nodes.push(document.createTextNode(text.slice(at)));
  return nodes.length > 0 ? nodes : [document.createTextNode(text)];
}

function linkNode(found) {
  const href = /^https?:\/\//i.test(found) ? found : `https://${found}`;
  const link = document.createElement("a");
  link.className = "message-link";
  link.textContent = found;
  link.title = href;
  // href не ставим вовсе: щелчок middle-кнопкой или «открыть в новой вкладке»
  // увёл бы WebView со страницы приложения, а вернуться ему некуда.
  link.addEventListener("click", (event) => {
    event.preventDefault();
    event.stopPropagation();
    invoke("open_link", { url: href }).catch(() => toast(tr("Не удалось открыть ссылку")));
  });
  return link;
}

/**
 * Кнопка «к последним».
 *
 * Показывается, только когда человек действительно ушёл вверх: у самого низа
 * она бы просто закрывала сообщения. На ней счётчик того, что пришло, пока он
 * читал старое, — иначе непонятно, стоит ли возвращаться.
 */
let missedWhileUp = 0;

function updateJumpButton() {
  const list = $("messages");
  const away = !atBottom(list) && list.scrollHeight > list.clientHeight + 200;
  $("jump-down").classList.toggle("hidden", !away);
  if (!away) missedWhileUp = 0;
  const badge = $("jump-badge");
  badge.textContent = String(missedWhileUp);
  badge.classList.toggle("hidden", missedWhileUp === 0);
}

$("jump-down").addEventListener("click", () => {
  const list = $("messages");
  list.scrollTo({ top: list.scrollHeight, behavior: "smooth" });
  missedWhileUp = 0;
  updateJumpButton();
});

// An image may gain its intrinsic height after the first layout. Keep the end
// visible only while the reader has not scrolled back or switched chats.
function followLatest(list, scope) {
  list.scrollTop = list.scrollHeight;
  let previousTop = list.scrollTop;
  for (const image of scope.querySelectorAll(".message-image")) {
    if (image.complete) continue;
    image.addEventListener("load", () => {
      if (!list.contains(image) || list.scrollTop < previousTop - 2) return;
      list.scrollTop = list.scrollHeight;
      previousTop = list.scrollTop;
      updateJumpButton();
    }, {once:true});
  }
}

/** Прокручен ли список к самому низу — с запасом на дробные пиксели. */
function atBottom(list) {
  return list.scrollHeight - list.scrollTop - list.clientHeight < 40;
}

/**
 * Живое сообщение: в кэш и, если чат открыт, на экран.
 *
 * Вниз прокручиваем только когда человек и так внизу — иначе входящее
 * выдёргивало бы его из середины переписки, которую он читает.
 */
function appendMessage({ outgoing, body, created_at, from }, conversation, { cache = true } = {}) {
  // Отмечаем здесь, а не по месту вызова: точек вызова четыре, и забыть одну —
  // значит получить беседу, которая наверх не поднимается только в одном
  // случае из четырёх. Такое ищется долго.
  const key = state.groups.has(conversation) ? groupKey(conversation) : peerOf(conversation);
  if (key) touchConversation(key, created_at ?? Date.now());

  const group = state.groups.get(conversation);
  const author = from ?? peerOf(conversation) ?? state.current;
  const built = buildMessage({ outgoing, body, created_at }, author, conversation);
  if (built && group && !outgoing && from) {
    const who = document.createElement("b");
    who.className = "from";
    who.textContent = displayName(from);
    built.node.querySelector(".body")?.prepend(who);
  }
  if (!built) return null;

  if (conversation) setConversationPreview(conversation, body, created_at ?? Date.now(), outgoing);

  if (conversation && cache) {
    const entry = chat(conversation);
    entry.items.push({ created_at, node: built.node });
    entry.loaded = true;
  }

  // Пустая беседа — это первое сообщение новому собеседнику: идентификатора
  // ещё нет, но написано оно точно в открытый чат.
  if (!conversation || conversation === conversationOf(state.current)) {
    const list = $("messages");
    const follow = atBottom(list);
    // Первое сообщение нового дня приносит подпись с собой: иначе она
    // появилась бы только при следующем открытии беседы.
    const lastDay = [...list.querySelectorAll(".day-divider")].at(-1)?.dataset.day;
    const day = new Date(created_at ?? Date.now()).toDateString();
    if (lastDay !== day) list.appendChild(dayDivider(created_at ?? Date.now()));
    built.node.classList.add("fresh-message");
    list.appendChild(built.node);
    setTimeout(() => built.node.classList.remove("fresh-message"), 220);
    if (follow) followLatest(list, built.node);
    else if (!outgoing) missedWhileUp += 1;
    updateJumpButton();
  }
  return built.content;
}

/**
 * Подпись дня над первым сообщением этого дня.
 *
 * «Сегодня» и «вчера» словами: дата рядом с сообщением, отправленным час
 * назад, читается как что-то давнее.
 */
function dayLabel(at) {
  const day = new Date(at);
  const today = new Date();
  const same = (a, b) => a.toDateString() === b.toDateString();
  if (same(day, today)) return tr("Сегодня");
  const yesterday = new Date(today);
  yesterday.setDate(today.getDate() - 1);
  if (same(day, yesterday)) return tr("Вчера");

  const thisYear = day.getFullYear() === today.getFullYear();
  return day.toLocaleDateString(getLocale(), {
    day: "numeric",
    month: "long",
    ...(thisYear ? {} : { year: "numeric" }),
  });
}

function dayDivider(at) {
  const item = document.createElement("li");
  item.className = "day-divider";
  item.dataset.day = new Date(at).toDateString();
  const label = document.createElement("span");
  label.textContent = dayLabel(at);
  item.appendChild(label);
  return item;
}

/**
 * Раскладывает узлы, вставляя подписи дней между ними.
 *
 * Разделители не хранятся в кэше беседы: «сегодня» перестаёт быть сегодня в
 * полночь, и подпись, сложенная однажды, к утру начнёт врать.
 */
function withDayDividers(items, unreadFrom = null) {
  const out = [];
  let previous = null;
  let marked = false;

  for (const item of items) {
    const day = new Date(item.created_at).toDateString();
    if (day !== previous) {
      out.push(dayDivider(item.created_at));
      previous = day;
    }
    if (unreadFrom !== null && !marked && item === unreadFrom) {
      out.push(unreadDivider());
      marked = true;
    }
    out.push(item.node);
  }
  return out;
}

/** Черта, с которой начинается непрочитанное. */
function unreadDivider() {
  const item = document.createElement("li");
  item.className = "unread-divider";
  const label = document.createElement("span");
  label.textContent = tr("Непрочитанные");
  item.appendChild(label);
  return item;
}

/** Рисует кэш беседы целиком. Узлы переиспользуются, поэтому это дёшево. */
function paintConversation(conversation, unreadCount = 0) {
  const list = $("messages");
  const entry = chat(conversation);
  // Черту ставим перед N последними: сколько именно не прочитано, знает
  // счётчик беседы, а какие это сообщения — видно по их месту с конца.
  const from = unreadCount > 0 && unreadCount < entry.items.length
    ? entry.items[entry.items.length - unreadCount]
    : null;
  list.replaceChildren(...withDayDividers(entry.items, from));
  historyStart(list, entry);
  missedWhileUp = 0;
  if (entry.scrollTop === null) followLatest(list, list);
  else list.scrollTop = entry.scrollTop;
  updateJumpButton();
}

// The fallback button belongs to the scrollable history, including on short pages.
function historyStart(list, entry) {
  list.querySelector(".history-start")?.remove();
  if (!entry.loaded || !entry.hasMore) return;
  const row = document.createElement("li");
  row.className = "history-start";
  const button = document.createElement("button");
  button.type = "button";
  button.id = "history-more";
  button.textContent = tr("Показать более ранние");
  button.onclick = () => {
    const conversation = conversationOf(state.current);
    if (conversation) loadOlder(conversation);
  };
  row.appendChild(button);
  list.prepend(row);
}

/** Просит следующую страницу — более старую, чем всё, что уже есть. */
function loadOlder(conversation) {
  const entry = chat(conversation);
  if (entry.loading || !entry.hasMore) return;
  entry.loading = true;
  submit({ type: "history", conversation, limit: PAGE_SIZE, before: entry.oldest });
}

/**
 * Проигрыватель голосового.
 *
 * Кнопка своя, а не `<audio controls>`: системный проигрыватель тянет за собой
 * собственную вёрстку, которая не подчиняется ни теме, ни скруглениям, и
 * ломает пузырь по ширине.
 */
function voiceBubble(content) {
  const wrap = document.createElement("div");
  wrap.className = "voice-message";

  const audio = new Audio(`data:${content.mime};base64,${content.data}`);
  const play = document.createElement("button");
  play.type = "button";
  play.className = "voice-play";
  play.textContent = "▶";
  play.setAttribute("aria-label", tr("Проиграть голосовое"));

  const track = document.createElement("div");
  track.className = "voice-track";
  const fill = document.createElement("i");
  track.appendChild(fill);

  const time = document.createElement("span");
  time.className = "voice-time";
  time.textContent = clock(content.duration ?? 0);

  play.addEventListener("click", () => {
    if (audio.paused) audio.play().catch((error) => toast(trTemplate`Не удалось проиграть: ${error}`));
    else audio.pause();
  });
  audio.addEventListener("play", () => (play.textContent = "❚❚"));
  audio.addEventListener("pause", () => (play.textContent = "▶"));
  audio.addEventListener("ended", () => {
    play.textContent = "▶";
    fill.style.width = "0";
    time.textContent = clock(content.duration ?? 0);
    // Следующее — только если о нём просили и оно есть. Порядок спрашиваем у
    // самой ленты: у проигрывателя есть лишь текущий файл.
    if (!preferences.voiceAutoplay) return;
    const buttons = [...document.querySelectorAll("#messages .voice-play")];
    const next = buttons[buttons.indexOf(play) + 1];
    if (next) setTimeout(() => next.click(), 250);
  });
  audio.addEventListener("timeupdate", () => {
    // Длительность берём из сообщения: у потокового webm её в метаданных нет,
    // и audio.duration до конца воспроизведения возвращает Infinity.
    const total = content.duration || audio.duration || 0;
    if (total > 0) fill.style.width = `${Math.min(100, (audio.currentTime / total) * 100)}%`;
    time.textContent = clock(audio.currentTime);
  });

  wrap.append(play, track, time);
  return wrap;
}

function clock(seconds) {
  const whole = Math.max(0, Math.round(seconds));
  return `${Math.floor(whole / 60)}:${String(whole % 60).padStart(2, "0")}`;
}

// --- запись голосового --------------------------------------------------------

/** Дольше не пишем: закодированное сообщение обязано пролезть в один кадр. */
const MAX_VOICE_SEC = 120;

$("record-voice").addEventListener("click", async () => {
  if (state.recorder) return stopRecording(true);
  if (!state.current) return;

  let stream;
  try {
    stream = await navigator.mediaDevices.getUserMedia({ audio: true });
  } catch (error) {
    toast(trTemplate`Микрофон недоступен: ${error}`);
    return;
  }

  const mime = ["audio/webm;codecs=opus", "audio/webm", "audio/ogg;codecs=opus"]
    .find((candidate) => MediaRecorder.isTypeSupported(candidate));
  if (!mime) {
    stream.getTracks().forEach((track) => track.stop());
    toast(tr("Этот WebView не умеет записывать звук"));
    return;
  }

  const chunks = [];
  // 24 кбит/с достаточно для речи и даёт примерно 180 КБ на две минуты — это
  // укладывается в один кадр вместе с накладными расходами MLS.
  const recorder = new MediaRecorder(stream, { mimeType: mime, audioBitsPerSecond: 24000 });
  const startedAt = Date.now();
  const peer = state.current;

  recorder.addEventListener("dataavailable", (event) => {
    if (event.data.size > 0) chunks.push(event.data);
  });
  recorder.addEventListener("stop", async () => {
    stream.getTracks().forEach((track) => track.stop());
    clearInterval(state.recorder?.ticker);
    const keep = state.recorder?.keep;
    state.recorder = null;
    $("recording-bar").classList.add("hidden");
    document.querySelector(".composer")?.classList.remove("is-recording");
    $("record-voice").classList.remove("recording");

    const duration = (Date.now() - startedAt) / 1000;
    if (!keep || duration < 0.6) return;

    try {
      const data = await blobToBase64(new Blob(chunks, { type: mime }));
      if (data.length > 700000) throw new Error(tr("запись слишком длинная"));
      const body = encodeContent({
        type: "voice",
        id: logicalId(),
        mime,
        data,
        duration: Math.round(duration),
      });
      if (await submit({ type: "send", recipient_device: peer, body })) {
        appendMessage({ outgoing: true, body, created_at: Date.now() }, conversationOf(state.current));
      }
    } catch (error) {
      toast(trTemplate`Не удалось отправить голосовое: ${error}`);
    }
  });

  const ticker = setInterval(() => {
    const elapsed = (Date.now() - startedAt) / 1000;
    $("recording-time").textContent = clock(elapsed);
    if (elapsed >= MAX_VOICE_SEC) stopRecording(true);
  }, 200);

  state.recorder = { recorder, ticker, keep: true };
  $("recording-time").textContent = "0:00";
  $("recording-bar").classList.remove("hidden");
  document.querySelector(".composer")?.classList.add("is-recording");
  $("record-voice").classList.add("recording");
  recorder.start();
});

function stopRecording(keep) {
  if (!state.recorder) return;
  state.recorder.keep = keep;
  state.recorder.recorder.stop();
}

$("recording-stop").addEventListener("click", () => stopRecording(true));
$("recording-cancel").addEventListener("click", () => stopRecording(false));

function blobToBase64(blob) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onerror = () => reject(reader.error);
    reader.onload = () => resolve(String(reader.result).split(",")[1]);
    reader.readAsDataURL(blob);
  });
}

$("attach-image").addEventListener("click", () => $("message-image-file").click());
$("message-image-file").addEventListener("change", (event) => {
  const file = event.target.files?.[0];
  event.target.value = "";
  if (file && state.current) openEditor(file, "message");
});

function peerOf(conversation) {
  for (const [peer, entry] of state.conversations) {
    if (entry.conversation === conversation) return peer;
  }
  return null;
}

// --- события ядра -------------------------------------------------------------

let linkedRefresh;
const dirtyLinkedChats = new Set();
const lanToggle = document.querySelector("[data-lan-sync]");
lanToggle.checked = localStorage.getItem("valanium.lanSync") !== "false";
lanToggle.onchange = () => {
  localStorage.setItem("valanium.lanSync",String(lanToggle.checked));
  submit({type:"lan_sync",enabled:lanToggle.checked});
  if (!lanToggle.checked) handlers.lan_status({state:"off"});
};
const callChecks = new Map();
const handlers = {
  call_audio(event) { audioCalls?.event(event); },
  pairing(event) { pairing?.event(event); },
  pairing_found(event) { pairing?.event(event); },
  lan_status(event) {
    $("lan-status").textContent = tr(!lanToggle.checked ? "Синхронизация выключена" :
      event.state === "connected" ? "Подключено · чаты синхронизируются" :
      event.state === "searching" ? "Поиск связанного устройства в локальной сети…" :
      "Подключите устройство по QR для синхронизации");
  },
  lan_changed({conversation}) {
    dirtyLinkedChats.add(conversation);
    if (!linkedRefresh) linkedRefresh = setTimeout(() => {
      linkedRefresh = null;
      submit({type:"conversations"});
      submit({type:"groups"});
      for (const id of dirtyLinkedChats) {
        history.delete(id);
        if (id === conversationOf(state.current)) loadOlder(id);
      }
      dirtyLinkedChats.clear();
    },180);
  },
  diagnostics(event) {
    const labels={connection:tr("Подключение"),authentication:tr("Авторизация"),queue:tr("Очередь"),acknowledgement:tr("Подтверждение сервера")};
    $("delivery-timings").textContent=Object.entries(event.report||{}).filter(([key,value])=>labels[key]&&value?.count).map(([key,v])=>`${labels[key]}: ${v.last_ms} ms · p50 ${v.p50_ms} · p95 ${v.p95_ms}`).join("\n")||tr("Замеров пока нет");
  },
  status(event) {
    if (!event.has_identity) state.device = "";
    pairing?.start(event.has_identity);
    submit({type:"lan_sync",enabled:lanToggle.checked && event.has_identity});
    if (!lanToggle.checked) handlers.lan_status({state:"off"});
    if (!event.has_identity) {
      showScreen(localStorage.getItem(ONBOARDING_COMPLETE) === "1" ? "screen-entry" : "screen-language");
      $("entry-submit").disabled = false;
      $("entry-submit").textContent = tr("Зарегистрироваться");
      return;
    }

    localStorage.setItem(ONBOARDING_COMPLETE, "1");
    state.device = event.device;
    state.identity = event.identity;
    $("profile-identity").textContent = short(event.identity);
    $("profile-identity").title = event.identity;
    $("my-device").title = event.device;
    $("profile-device").textContent = short(event.device);
    $("profile-device").title = event.device;
    showScreen("screen-main");
    submit({ type: "fingerprint", identity: event.identity });
    submit({ type: "conversations" });
    submit({ type: "groups" });
    submit({ type: "privacy_get" });
    submit({ type: "directory_list" });
    submit({ type: "access_get" });
    setConnection("connecting", tr("подключаемся…"));
    void connectSelectedRoute();
  },

  connected(event) {
    state.decorSupported = Boolean(event.decor);
    renderDecor();
    state.profilesSupported = Boolean(event.profiles);
    setConnection("connecting", tr("проверяем ключи…"));
  },

  support(event) {
    renderSupport(event.report ?? {});
  },

  admin(event) {
    renderAdmin(event.report ?? {});
  },

  storage(event) {
    renderStorage(event);
  },

  devices_revoked(event) {
    toast(trTemplate`Другие устройства отключены: ${Number(event.count || 0)}`);
  },

  account_exported(event) {
    $("export-password").value = "";
    // Напрямую invoke, а не windowCommand: путь к файлу нужен нам самим, а
    // windowCommand ошибку проглатывает и возвращает undefined.
    invoke("save_account_export", { contents: event.data })
      .then((path) => {
        $("export-status").textContent = trTemplate`Файл на ${event.messages} сообщений: ${path}`;
        toast(tr("Файл переноса сохранён"));
      })
      .catch((error) => {
        $("export-status").textContent = trTemplate`Не удалось сохранить: ${error}`;
      });
  },

  account_imported(event) {
    $("export-status").textContent = trTemplate`Перенесено сообщений: ${event.messages}`;
    toast(trTemplate`Аккаунт перенесён · сообщений: ${event.messages}`);
    // База сменилась целиком — перечитываем то, что показано на экране.
    submit({ type: "status" });
    submit({ type: "conversations" });
  },

  group(event) {
    const known = state.groups.get(event.group);
    state.groups.set(event.group, {
      history_only: Boolean(event.history_only),
      kind: event.kind,
      title: event.title,
      owner: event.owner,
      members: event.members ?? known?.members ?? [],
      unread: known?.unread ?? 0,
    });
    if (state.pendingInviteAfterCreate && event.owner === state.device) {
      const query = state.pendingInviteAfterCreate;
      state.pendingInviteAfterCreate = null;
      inviteToGroup(event.group, query);
    }
    renderConversations();
    // Название могло приехать позже самой группы — обновляем открытую шапку.
    if (state.current === groupKey(event.group)) selectConversation(state.current);
  },

  group_forgotten(event) {
    state.groups.delete(event.group);
    if (state.current === groupKey(event.group)) {
      state.current = null;
      $("messages").replaceChildren();
      $("chat-empty").classList.remove("hidden");
    }
    renderConversations();
  },

  authenticated(event) {
    // Панель открывает сервер, а не клиент: сам себе прав он выдать не может.
    state.admin = Boolean(event.admin);
    // Вкладка «Сервер» появляется только у владельца, и решает это сервер.
    $("nav-server").hidden = !state.admin;
    if (state.admin) submit({ type: "admin_get", offset: 0 });
    setConnection("online", event.queued > 0 ? trTemplate`в сети · в очереди ${event.queued}` : tr("в сети"));
    // Экран с фразой не смахиваем: AUTH_OK приходит сразу за регистрацией, и
    // без этой проверки человек увидел бы свои 24 слова на долю секунды.
    if (!backupWizardOpen()) showScreen("screen-main");
    if (!presenceTimer) renewPresence();
    submit({ type: "conversations" });
  },

  registered(event) {
    recoveryWords.fill("");
    $("recovery-word-grid").replaceChildren();
    $("recover-code").value = "";
    // Ядро присылает registered после любого AUTH_OK — в том числе при каждом
    // обычном запуске. Новым считаем аккаунт лишь после register из этой формы.
    const justRegistered = state.registrationPending;
    state.registrationPending = false;
    if (justRegistered) {
      state.freshAccount = true;
      submit({ type: "recovery_code" });
    }

    state.device = event.device;
    state.identity = event.identity;
    $("profile-identity").textContent = short(event.identity);
    $("profile-identity").title = event.identity;
    $("my-device").title = event.device;
    $("profile-device").textContent = short(event.device);
    $("profile-device").title = event.device;
    submit({ type: "fingerprint", identity: event.identity });
  },

  fingerprint(event) {
    state.fingerprint = event.fingerprint;
    $("my-fingerprint").textContent = event.fingerprint;
    $("my-fingerprint").title = event.fingerprint;
  },

  conversations(event) {
    for (const item of event.items) {
      const existing = state.conversations.get(item.peer_device);
      state.conversations.set(item.peer_device, {
        conversation: item.conversation,
        unread: existing?.unread ?? 0,
        preview: previewText(item.last_body)
          ? `${item.last_outgoing ? tr("Вы: ") : ""}${previewText(item.last_body)}`
          : item.last_body == null ? "" : existing?.preview || "",
        updatedAt: item.last_at ?? existing?.updatedAt ?? 0,
      });
      if (state.profilesSupported && !state.profiles.has(item.peer_device)) {
        submit({ type: "profile_get", query: item.peer_device });
      }
    }
    renderConversations();
  },

  conversation_started(event) {
    const existing = state.conversations.get(event.peer_device);
    state.conversations.set(event.peer_device, {
      conversation: event.conversation,
      unread: existing?.unread ?? 0,
      preview: existing?.preview || "",
      updatedAt: existing?.updatedAt ?? 0,
    });
    if (state.pendingPeer === event.peer_device) state.pendingPeer = null;
    renderConversations();
  },

  message(event) {
    const group = state.groups.get(event.conversation);
    const peer = group ? groupKey(event.conversation) : (peerOf(event.conversation) ?? event.sender_device);
    if (!group && !state.conversations.has(peer)) {
      state.conversations.set(peer, { conversation: event.conversation, unread: 0 });
    }
    const content = parseContent(event.body);
    if (content.type === "read") {
      applyRead(content.ids);
      renderConversations();
      return;
    }

    showDesktopNotification({
      title: displayName(event.sender_device || peer),
      text: notificationText(content),
      // В группе щелчок ведёт в группу, а не в личную переписку с тем, кто
      // написал: человек нажимает на уведомление о разговоре, который видел.
      device: group ? peer : (event.sender_device || peer),
      avatarOf: event.sender_device || peer,
    });

    // В кэш беседы кладём в любом случае — но только если он уже поднят. Иначе
    // одно сообщение притворилось бы всей перепиской, и открытие чата показало
    // бы его одно вместо истории.
    const known = history.get(event.conversation);
    appendMessage(
      { outgoing: false, body: event.body, created_at: event.server_ts, from: event.sender_device },
      event.conversation,
      { cache: Boolean(known?.loaded) },
    );

    if (peer === state.current) {
      if (!group && typingPeers.has(peer)) showTyping(peer, false);
      // В группе отчёт о прочтении отправлять некому одному: адресата у него
      // нет, и слать его каждому участнику значило бы рассказывать всем, кто
      // что открыл. В диалоге всё как было.
      if (content.id && !group) scheduleVisibleReads();
    } else if (group) {
      group.unread += 1;
    } else {
      state.conversations.get(peer).unread += 1;
    }
    renderConversations();
  },

  verification(event) {
    // Ответ асинхронный: не показываем код устройства A уже после перехода в
    // диалог B, иначе правильный код получает неправильную подпись.
    if (event.peer_device !== state.current) return;
    if ($("screen-main").classList.contains("hidden") || isGroupKey(state.current)) return;
    keyDialog.dataset.peer = event.peer_device;
    $("verification-peer").textContent = displayName(event.peer_device);
    $("safety-number").textContent = event.safety_number;
    $("key-details").open = false;
    $("epoch-code").textContent = trTemplate`${event.epoch_code} · эпоха ${event.epoch}`;
    verificationState(event.verified);
    proof.value = "";
    proofError("");
    keyDialog.showModal();
    keyDialog.scrollTop = 0;
    proof.focus({preventScroll:true});
  },

  verification_checked(event) {
    if (!keyDialog.open || event.peer_device !== state.current || event.peer_device !== keyDialog.dataset.peer) return;
    if (event.verified) {
      verificationState(true);
      proof.value = "";
      proofError("");
      $("verification-close").focus();
    } else {
      verificationState(false);
      proofError(tr("Коды не совпадают. Проверка не пройдена."));
      proof.select();
    }
  },

  delivery(event) {
    state.deliveryStates.set(`${event.conversation}:${event.id}`, event.state);
    const nodes = new Set([...document.querySelectorAll("[data-message-id]"),
      ...chat(event.conversation).items.map(item => item.node)]);
    for (const node of nodes) {
      if (node.dataset.messageId !== event.id || node.dataset.deliveryConversation !== event.conversation) continue;
      const label = node.querySelector(".delivery");
      if (label) paintDelivery(label, event.state, state.readIds.has(event.id));
    }
  },

  anomaly(event) {
    const banner = $("anomaly");
    banner.textContent = trTemplate`Возможное вмешательство · ${event.kind}: ${event.detail}`;
    banner.classList.remove("hidden");
  },

  history(event) {
    const entry = chat(event.conversation);
    const extending = entry.loaded && entry.oldest !== null && entry.items.length > 0;
    entry.loading = false;
    entry.loaded = true;
    entry.hasMore = event.has_more;
    if (event.messages.length) entry.oldest = event.messages[event.messages.length - 1].cursor;

    // Ядро отдаёт новейшие первыми — на экране порядок обратный.
    const ordered = [...event.messages].reverse();
    const latestVisible = event.messages.find((item) => previewText(item.body));
    if (latestVisible && !extending) {
      setConversationPreview(event.conversation, latestVisible.body, latestVisible.created_at, latestVisible.outgoing);
      renderConversations();
    }

    // Отметки о прочтении разбираем до сборки пузырей: иначе галочки на уже
    // построенных сообщениях останутся одинарными до следующего события.
    for (const item of ordered) {
      const content = parseContent(item.body);
      if (content.type === "read") {
        applyRead(content.ids);
        if (item.outgoing) (content.ids ?? []).forEach((id) => state.sentReadIds.add(id));
      }
    }

    const page = [];
    const peer = peerOf(event.conversation);
    for (const item of ordered) {
      const built = buildMessage(item, peer, event.conversation);
      if (!built) continue;
      page.push({ created_at: item.created_at, node: built.node });
    }
    // Страница всегда старше того, что уже лежит в кэше.
    entry.items.unshift(...page);

    // Ответ мог опоздать: пока он шёл, человек успел уйти в другой чат.
    if (event.conversation !== conversationOf(state.current)) return;

    const list = $("messages");
    if (extending) {
      // Догрузка вверх: держим содержимое на месте, а не прыгаем.
      const anchor = list.scrollHeight - list.scrollTop;
      if (page.length) {
        const firstDay = list.querySelector(".day-divider");
        if (firstDay?.dataset.day === new Date(page.at(-1).created_at).toDateString()) firstDay.remove();
        list.prepend(...withDayDividers(page));
      }
      historyStart(list, entry);
      list.scrollTop = list.scrollHeight - anchor;
    } else {
      entry.scrollTop = null;
      paintConversation(event.conversation);
    }

    scheduleVisibleReads();
  },

  profile(event) {
    state.profiles.set(event.device, event);
    if (event.device === peerCard) paintPeerCard(peerCard);
    if (event.device === state.device) {
      if(!avatarThumbnailPending&&event.avatar_base64){
        avatarThumbnailPending=true;const generation=avatarEditGeneration;
        avatarThumbnail(event.avatar_mime,event.avatar_base64).then(data=>{if(data&&generation===avatarEditGeneration&&state.profiles.get(state.device)?.avatar_base64===event.avatar_base64)return submit({type:"profile_set",avatar_mime:"image/jpeg",avatar_base64:data});}).catch(()=>{}).finally(()=>{avatarThumbnailPending=false;});
      }
      state.chatCode = event.chat_code;
      let editName = document.getElementById("edit-display-name");
      if (!editName) {
        editName = document.createElement("button"); editName.id = "edit-display-name";
        editName.className = "ghost-button"; editName.type = "button";
        editName.addEventListener("click", () => editDisplayName(state.device, true));
        $("profile-chat-code").parentElement.appendChild(editName);
      }
      editName.textContent = event.display_name || tr("Указать имя профиля");
      $("my-chat-code").textContent = event.chat_code;
      $("profile-chat-code").textContent = event.chat_code;
      applyAvatar(document.querySelector("#my-device .profile-avatar"), state.device);
      $("avatar-upload").style.backgroundImage = event.avatar_base64
        ? `url(data:${event.avatar_mime};base64,${event.avatar_base64})`
        : "";
      $("avatar-upload").classList.toggle("has-avatar", Boolean(event.avatar_base64));
      $("profile-avatar-text").textContent = event.avatar_base64 ? "" : initials(state.device);
      paintTint($("avatar-upload"), event.color);
      state.emblem = event.emblem ?? "none";
      state.color = event.color ?? "none";
      renderDecor();
    }
    const invite = state.pendingGroupInvite;
    if (invite && invite.query.toUpperCase() === event.chat_code) {
      state.pendingGroupInvite = null;
      submit({ type: "group_invite", group: invite.group, members: [event.device] });
      toast(tr("Приглашение отправлено"));
      return;
    }
    if (state.pendingChatCode === event.chat_code) {
      state.pendingChatCode = null;
      $("omni").value = "";
      if (event.device === state.device) {
        toast(tr("Это ваш собственный код"));
      } else {
        if (!state.conversations.has(event.device)) {
          state.conversations.set(event.device, { conversation: null, unread: 0 });
        }
        selectConversation(event.device);
      }
    }
    if (state.current === event.device) {
      paintName($("peer-device"), event.device);
      applyAvatar($("peer-avatar"), event.device);
    }
    renderConversations();
  },

  pin_accepted(event) {
    const pending = state.pendingPinAction;
    if (!pending || pending.query !== event.name || pending.device !== event.device) return;
    state.pendingPinAction = null;
    completePinnedAction(pending);
  },

  directory(event) {
    directory.clear();
    for (const item of event.entries) directory.set(item.device, item);
    renderDirectory();
    renderConversations();
    if (state.current && directory.has(state.current)) {
      paintName($("peer-device"), state.current);
      applyAvatar($("peer-avatar"), state.current);
    }
    if (peerCard) paintPeerCard(peerCard);
  },

  peer_typing(event) {
    showTyping(event.peer_device, event.active);
  },

  peer_online(event) {
    clearTimeout(seenOnline.get(event.peer_device));
    seenOnline.set(event.peer_device, setTimeout(() => {
      seenOnline.delete(event.peer_device);
      if (event.peer_device === state.current) refreshPeerState();
      renderConversations();
    }, 100000));
    if (event.peer_device === state.current) refreshPeerState();
    renderConversations();
  },

  edited(event) {
    applyEdit(event.conversation, event.id, event.body);
  },

  deleted(event) {
    const entry = history.get(event.conversation);
    for (const id of event.ids) {
      document.querySelectorAll(`[data-message-id="${CSS.escape(id)}"]`).forEach((n) => n.remove());
      if (entry) {
        entry.items = entry.items.filter((item) => item.node.dataset.messageId !== id);
      }
    }
  },

  conversation_cleared(event) {
    history.delete(event.conversation);
    if (event.forgotten) {
      const peer = peerOf(event.conversation);
      if (peer) state.conversations.delete(peer);
      if (peer === state.current) {
        state.current = null;
        $("messages").classList.add("hidden");
        $("chat-empty").classList.remove("hidden");
      }
      renderConversations();
    } else if (event.conversation === conversationOf(state.current)) {
      $("messages").replaceChildren();
    }
    toast(event.forgotten ? tr("Чат удалён") : tr("Переписка очищена"));
  },

  access(event) {
    access = event;
    renderInvites();
  },

  privacy_maximized(event) { ownEcho = false; handlers.privacy(event); },

  privacy(event) {
    const previousPresence = JSON.stringify(privacy?.presence);
    privacy = event.privacy;
    if (previousPresence !== JSON.stringify(privacy?.presence)) renewPresence();
    scheduleVisibleReads();
    if (maximumPrivacyPending && event.type === "privacy_maximized") {
      maximumPrivacyPending = false;
      $("privacy-maximize").disabled = false;
      preferences.transport = "onion";
      savePreferences();
      applyPreferences();
      void connectSelectedRoute({ disconnect: true });
      toast(tr("Профиль сохранён. Серверные ограничения обновятся при подключении через Onion."));
    }
    if (ownEcho) {
      // Подтверждение собственной записи: на экране всё уже так и есть,
      // обновить надо только счётчики исключений.
      ownEcho = false;
      updatePrivacyCounts();
      return;
    }
    renderPrivacy();
    if (exceptionsFor) renderExceptions();
  },

  queue_done() {
    setConnection("online", tr("в сети"));
  },

  disconnected(event) {
    state.lastDisconnectReason = event.reason || tr("соединение прервано");
    setConnection("offline", tr("переподключаемся…"));
    if (state.device && $("screen-entry").classList.contains("hidden") && !backupWizardOpen()) {
      showScreen("screen-main");
    }
    if (!$("screen-entry").classList.contains("hidden")) {
      $("entry-error").textContent = trTemplate`Не удалось подключиться: ${event.reason}`;
      $("entry-submit").disabled = false;
      $("entry-submit").textContent = tr("Повторить");
    }
  },

  recovery_code(event) {
    state.recoveryWords = event.words;

    if (state.freshAccount) {
      // Первый показ — на своём экране, а не строкой в настройках.
      state.freshAccount = false;
      openBackupWizard();
      return;
    }

    if (!settingsPage.classList.contains("hidden") && !document.querySelector('.settings-section[data-section="security"]').classList.contains("hidden")) {
      $("recovery-code-box").classList.remove("hidden");
    } else {
      state.recoveryWords = "";
      return;
    }
    $("copy-recovery-code").classList.remove("hidden");
    $("recovery-code-text").textContent = event.words;
    $("show-recovery-code").textContent = tr("Скрыть");
  },

  call_status(event) {
    audioCalls?.event({type:"call_status",...event});
    noteCall(event.peer_device, event.status);
    const id=event.call_id;
    if(event.status==="checking") {
      toast(tr("Проверяем поддержку звонков по защищённому каналу…"));
      callChecks.set(event.peer_device,id);
      setTimeout(()=>{if(callChecks.get(event.peer_device)===id){callChecks.delete(event.peer_device);toast(tr("Нет ответа на проверку звонка. Проверьте сеть, версию приложения и разрешение звонков у собеседника."));}},95000);
    } else if(event.status==="media_unavailable"&&callChecks.get(event.peer_device)===id) {
      callChecks.delete(event.peer_device);
      toast(tr("Защищённая сигнализация работает. Передача звука ещё не доступна."));
    }
  },
  failed(event) {
    if (event.code === "verification" && keyDialog.open) {
      proofError(tr("Не удалось сверить код. Попробуйте ещё раз."));
      return;
    }
    if (event.code?.startsWith("call_")) audioCalls?.failure();
    if (event.code === "pairing") { pairing?.failed(event.message); return; }
    if (event.code === "privacy_preset") { maximumPrivacyPending = false; $("privacy-maximize").disabled = false; }
    if (event.code === "anonymous_delivery_waiting") { toast(getLanguage() === "en" ? "Anonymous delivery is pending. The app will retry through Tor." : event.message); return; }
    if (event.code === "pin_not_pending" || (event.code === "storage" && state.pendingPinAction)) {
      state.pendingPinAction = null;
      toast(tr("Новый ключ не подтверждён: действие остановлено"));
      return;
    }
    const friendly = FRIENDLY_ERRORS[event.code];
    if (friendly) { toast(friendly); return; }
    const recovery = recoveryError(event);
    if (recovery && !$("screen-recover").classList.contains("hidden")) {
      $("recover-error").textContent = recovery;
      resetRecoveryButtons();
      return;
    }
    const message = entryError(event);
    if (message) {
      state.registrationPending = false;

      showScreen("screen-entry");
      $("entry-error").textContent = message;
      $("entry-submit").disabled = false;
      $("entry-submit").textContent = tr("Зарегистрироваться");
    } else {
      toast(`${event.code}: ${getLanguage() === "en" && /[А-Яа-яЁё]/.test(event.message ?? "") ? "Operation failed. Check the connection and try again." : event.message}`);
    }
  },
};

/** Отказы восстановления показываются на своём экране, а не в общем тосте. */
function recoveryError(event) {
  const known = {
    bad_recovery_code: tr("Код набран с ошибкой — проверьте символы"),
    recovery_rate_limited: tr("Слишком много попыток. Попробуйте через час"),
    identity_exists: tr("На этом устройстве уже есть аккаунт"),
    recover: tr("Не удалось восстановить доступ"),
  };
  return known[event.code];
}

/** Понятные причины отказа вместо машинных кодов. */
const FRIENDLY_ERRORS = {
  call_probe_pending: tr("Проверка звонка уже идёт. Дождитесь ответа или завершения ожидания."),
  call_no_conversation: tr("Сначала начните личную переписку с этим человеком."),
  dm_not_allowed: tr("Этот человек не принимает сообщения от незнакомых. Нужна его ссылка-приглашение."),
  passes_full: tr("Слишком много выпущенных приглашений. Отзовите ненужные."),
  username_taken: tr("Это имя уже занято."),
  bad_username: tr("Имя не подходит: латиница, цифры и подчёркивание, от 3 до 20 символов, не с цифры."),
  search_rate_limited: tr("Слишком много поисков подряд. Подождите минуту."),
};

function entryError(event) {
  const known = {
    entry_required: tr("Для этого устройства нужен новый инвайт-код"),
    invite_invalid: tr("Инвайт не найден, уже использован или просрочен"),
    handle_taken: tr("Это имя уже занято"),
    bad_handle: tr("Имя: 3–20 символов из a-z, 0-9 и _"),
    device_conflict: tr("Ключ устройства уже связан с другой личностью"),
  };
  return known[event.code];
}

// --- локальные действия -------------------------------------------------------

$("anomaly").addEventListener("click", () => $("anomaly").classList.add("hidden"));
$("my-device").addEventListener("click", () => {
  openSettingsSection("profile");
  settingsPage.classList.remove("hidden");
  syncWindowTitle();
});
$("copy-fingerprint").addEventListener("click", () => copyText(state.fingerprint, tr("Отпечаток скопирован")));
$("profile-device").addEventListener("click", () => copyText(state.device, tr("Адрес устройства скопирован")));
$("profile-chat-code").addEventListener("click", () => copyText(state.chatCode, tr("Код для чата скопирован")));

$("logout-account").addEventListener("click", async () => {
  const confirmed = window.confirm(
    tr("Выйти из профиля на этом компьютере?\n\n")
      + tr("Локальные ключи и переписка исчезнут из приложения, но останутся на этом компьютере. ")
      + tr("Сам аккаунт на сервере не удалится. Для повторного входа понадобятся 24 слова или логин и пароль."),
  );
  if (!confirmed) return;

  const button = $("logout-account");
  button.disabled = true;
  button.textContent = tr("Выходим…");
  try {
    await invoke("logout_local_account");
    localStorage.removeItem("valanium.preferences");
    window.location.reload();
  } catch (error) {
    button.disabled = false;
    button.textContent = tr("Выйти");
    toast(trTemplate`Не удалось выйти: ${String(error)}`);
  }
});

// --- экран «что делать, если устройство пропадёт» ------------------------------

/** Сохранение сид-фразы после создания нового аккаунта. */
function openBackupWizard() {
  showScreen("screen-backup");

  // Фраза не появляется ни на экране, ни в разметке без явного действия.
  $("backup-words").replaceChildren();
  $("backup-secret").classList.add("hidden");
  $("backup-words-reveal").classList.remove("hidden");

  $("backup-written").checked = false;
  $("backup-next").disabled = true;
}

/** Открыт ли мастер: пока он на экране, его нельзя перебивать. */
/**
 * Пришло ли событие из поля ввода.
 *
 * Через `event.target` напрямую нельзя: когда фокуса нет ни на чём, целью
 * оказывается сам документ, у которого нет `closest`, и обработчик падает
 * молча — вместе со всем, что стояло после него.
 */
function inTextField(target) {
  return target instanceof Element && Boolean(target.closest("input, textarea"));
}

function backupWizardOpen() {
  return !$("screen-backup").classList.contains("hidden");
}

function finishBackupWizard() {
  // Фраза со экрана уходит вместе с ним: держать её в разметке незачем.
  $("backup-words").replaceChildren();
  $("backup-secret").classList.add("hidden");
  state.recoveryWords = "";
  showScreen("screen-main");
}

$("backup-words-reveal").addEventListener("click", () => {
  const list = $("backup-words");
  list.replaceChildren();
  for (const word of (state.recoveryWords || "").split(/\s+/).filter(Boolean)) {
    const item = document.createElement("li");
    item.textContent = word;
    list.appendChild(item);
  }
  $("backup-words-reveal").classList.add("hidden");
  $("backup-secret").classList.remove("hidden");
});

$("backup-written").addEventListener("change", () => {
  $("backup-next").disabled = !$("backup-written").checked;
});

$("backup-words-copy").addEventListener("click", () =>
  copyText(state.recoveryWords, tr("Фраза скопирована — вставьте в надёжное место и очистите буфер")));

$("backup-next").addEventListener("click", () => finishBackupWizard());

$("show-recovery-code").addEventListener("click", () => {
  const box = $("recovery-code-box");
  if (!box.classList.contains("hidden")) {
    // Код не должен оставаться на экране: его слишком легко снять камерой.
    box.classList.add("hidden");
    $("copy-recovery-code").classList.add("hidden");
    $("recovery-code-text").textContent = "—";
    state.recoveryWords = "";
      $("show-recovery-code").textContent = tr("Показать фразу");
    return;
  }
  submit({ type: "recovery_code" });
});

$("copy-recovery-code").addEventListener("click", () =>
  copyText(state.recoveryWords, tr("Фраза скопирована — вставьте в надёжное место и очистите буфер")),
);

$("avatar-upload").addEventListener("click", () => $("avatar-file").click());
$("avatar-file").addEventListener("change", () => {
  const file = $("avatar-file").files?.[0];
  $("avatar-file").value = "";
  // Тот же редактор, что и для фото, но кадр заперт квадратом: аватар всё
  // равно показывается в круге, и обрезать его вслепую — значит промахиваться.
  if (file) openEditor(file, "avatar");
});

const settingsPage = $("settings-page");
const preferenceDefaults = {
  transport: "onion",
  theme: "dark",
  accent: "#485fff",
  accentText: "#ffffff",
  fontSize: 14,
  scale: 100,
  autoScale: true,
  radius: 18,
  bubbleRadius: 20,
  messageWidth: 72,
  blur: 24,
  panelOpacity: 82,
  compact: false,
  squareAvatars: false,
  dividers: "full",
  wallpaper: "none",
  wallpaperIntensity: 45,
  uiFont: "inter",
  sidebarWidth: 340,
  tails: false,
  motion: "full",
  clock: "24",
  sendKey: "enter",
  confirmDelete: true,
  voiceAutoplay: false,
  // 85 — не «поменьше на всякий случай», а рабочий размер: на 100 карточка
  // перекрывает угол экрана и читается как диалоговое окно, а не как
  // уведомление.
  notificationSize: 85,
  notificationColor: "graphite",
  notificationPosition: "top",
  notificationSound: true,
  notificationContent: "hidden",
};

const ROUTE_MIGRATION_NOTICE = "valanium.route-migrated-from-multihop";

function loadPreferences() {
  try {
    const saved = JSON.parse(localStorage.getItem("valanium.preferences") || "{}");
    if (!saved.onionDefaultVersion) {
      if (!saved.transport || saved.transport === "auto") saved.transport = "onion";
      saved.onionDefaultVersion = 1;
      localStorage.setItem("valanium.preferences", JSON.stringify(saved));
    }
    if (!["auto", "onion"].includes(saved.transport)) saved.transport = "onion";
    delete saved.multihopNode;
    localStorage.setItem("valanium.preferences", JSON.stringify(saved));
    // До этой версии белый был не выбором пользователя, а значением по
    // умолчанию. Однократно переводим такие установки на новый фиолетовый
    // акцент; после этого любой цвет, включая белый, сохраняется буквально.
    if (!saved.accentVersion && (!saved.accent || saved.accent.toLowerCase() === "#f4f4f4")) {
      saved.accent = preferenceDefaults.accent;
      saved.accentText = preferenceDefaults.accentText;
    }
    saved.accentVersion = 2;
    return { ...preferenceDefaults, ...saved };
  } catch {
    return { ...preferenceDefaults };
  }
}

let preferences = loadPreferences();
$("delivery-diagnostics").addEventListener("click",()=>submit({type:"diagnostics"}));
$("network-metrics").addEventListener("toggle", event => {
  if (event.currentTarget.open) $("delivery-diagnostics").click();
});
function displayWallpaperPhoto(blob) {
  const previous=wallpaperPhotoUrl;
  wallpaperPhotoUrl=blob?URL.createObjectURL(blob):"";
  document.documentElement.style.setProperty("--custom-wallpaper-image",blob?`url("${wallpaperPhotoUrl}")`:"none");
  $("wallpaper-custom").classList.toggle("hidden",!blob);
  $("wallpaper-remove").classList.toggle("hidden",!blob);
  $("wallpaper-custom-preview").style.backgroundImage=blob?`url("${wallpaperPhotoUrl}")`:"none";
  if(previous)URL.revokeObjectURL(previous);
}
wallpaperPhoto().then(blob=>{displayWallpaperPhoto(blob);}).catch(()=>toast(tr("Не удалось загрузить обои")));
$("wallpaper-upload").addEventListener("click",()=>$("wallpaper-file").click());
$("wallpaper-file").addEventListener("change",async()=>{
  const file=$("wallpaper-file").files?.[0];$("wallpaper-file").value="";if(!file)return;
  $("wallpaper-upload").disabled=true;
  try {
    const photo=await prepareWallpaper(file);await wallpaperPhoto(photo);displayWallpaperPhoto(photo);
    preferences.wallpaper="custom";savePreferences();applyPreferences();
  } catch {toast(tr("Не удалось загрузить обои"));}
  finally {$("wallpaper-upload").disabled=false;}
});
$("wallpaper-remove").addEventListener("click",async()=>{
  try {await wallpaperPhoto(null);displayWallpaperPhoto(null);if(preferences.wallpaper==="custom")preferences.wallpaper="none";savePreferences();applyPreferences();}
  catch {toast(tr("Не удалось загрузить обои"));}
});

function savePreferences() {
  localStorage.setItem("valanium.preferences", JSON.stringify(preferences));
}

function accentTextFor(color) {
  const value = color.slice(1);
  const [red, green, blue] = [0, 2, 4].map((offset) => Number.parseInt(value.slice(offset, offset + 2), 16));
  return (red * 299 + green * 587 + blue * 114) / 1000 > 160 ? "#080808" : "#ffffff";
}

function applyPreferences() {
  const root = document.documentElement;
  root.dataset.theme = preferences.theme;
  root.style.setProperty("--accent", preferences.accent);
  root.style.setProperty("--accent-text", preferences.accentText);
  root.style.setProperty("--message-font-size", `${preferences.fontSize}px`);
  root.style.setProperty("--radius", `${preferences.radius}px`);
  root.style.setProperty("--bubble-radius", `${preferences.bubbleRadius}px`);
  root.style.setProperty("--message-width", `${preferences.messageWidth}%`);
  root.style.setProperty("--blur", `${preferences.blur}px`);
  root.style.setProperty("--panel-opacity", `${preferences.panelOpacity}%`);
  const shell = $("screen-main");
  // Макет уже рассчитан на обычный широкий desktop (1920 CSS px). Раньше
  // автоскейл включался с 1700 px и раздувал весь интерфейс на 18% именно на
  // самом распространённом Full HD: карточки становились выше макета, а пять
  // элементов композера переставали помещаться в строку. Масштаб нужен только
  // на действительно больших CSS-вьюпортах.
  const detectedScale = window.innerWidth >= 2400 ? 1.18
    : window.innerWidth <= 1050 ? 0.92 : 1;
  const scale = (preferences.scale / 100) * (preferences.autoScale ? detectedScale : 1);
  if (scale === 1) {
    shell.style.removeProperty("zoom");
    shell.style.removeProperty("width");
    shell.style.removeProperty("height");
  } else {
    // Экран начинается под title bar. Прежние 100% считались от всего
    // viewport и добавляли эти 40 px снизу ещё раз.
    const inverse = 1 / scale;
    shell.style.zoom = String(scale);
    shell.style.width = `${100 * inverse}vw`;
    shell.style.height = `calc(${100 * inverse}vh - ${40 * inverse}px)`;
  }
  const settingsBody = document.querySelector(".settings-body");
  // CSS zoom already scales percentage dimensions relative to the parent.
  settingsBody.style.zoom = String(Math.min(scale, Math.max(.85, window.innerWidth / 790)));
  root.style.setProperty("--sidebar-width", `${preferences.sidebarWidth}px`);
  root.style.setProperty("--wallpaper-intensity", String(preferences.wallpaperIntensity));
  document.body.dataset.dividers = preferences.dividers;
  document.body.dataset.wallpaper = preferences.wallpaper;
  document.body.dataset.font = preferences.uiFont;
  document.body.dataset.motion = preferences.motion;
  document.body.classList.toggle("compact", preferences.compact);
  document.body.classList.toggle("square-avatars", preferences.squareAvatars);
  document.body.classList.toggle("tails", preferences.tails);
  // Выбор второго узла имеет смысл только в Multi-hop: в остальных режимах
  // второго узла нет вовсе, и показывать переключатель значило бы обещать
  // настройку, которая ни на что не влияет.
  renderEntryConnection();

  for (const button of document.querySelectorAll("#theme-segment [data-theme]")) {
    button.classList.toggle("active", button.dataset.theme === preferences.theme);
  }
  for (const button of document.querySelectorAll(".settings-colors [data-color]")) {
    button.style.setProperty("--swatch", button.dataset.color);
    button.classList.toggle("active", button.dataset.color.toLowerCase() === preferences.accent.toLowerCase());
  }
  $("network-mode").textContent = preferences.transport === "onion" ? tr("Режим Tor") : tr("Режим Auto");
  for (const [selector, attribute, current] of [
    ["#transport-segment [data-transport]", "transport", preferences.transport],
    ["#divider-segment [data-dividers]", "dividers", preferences.dividers],
    ["#wallpaper-grid [data-wallpaper]", "wallpaper", preferences.wallpaper],
    ["#font-segment [data-font]", "font", preferences.uiFont],
    ["#motion-segment [data-motion]", "motion", preferences.motion],
    ["#clock-segment [data-clock]", "clock", preferences.clock],
    ["#sendkey-segment [data-sendkey]", "sendkey", preferences.sendKey],
  ]) {
    for (const button of document.querySelectorAll(selector)) {
      button.classList.toggle("active", button.dataset[attribute] === current);
      if (attribute === "transport") {
        button.setAttribute("aria-checked", String(button.dataset.transport === current));
        button.tabIndex = button.dataset.transport === current ? 0 : -1;
      }
    }
  }
  $("custom-accent").value = preferences.accent;
  const controls = [
    ["font", preferences.fontSize, " px"],
    ["scale", preferences.scale, "%"],
    ["radius", preferences.radius, " px"],
    ["bubble", preferences.bubbleRadius, " px"],
    ["width", preferences.messageWidth, "%"],
    ["blur", preferences.blur, " px"],
    ["opacity", preferences.panelOpacity, "%"],
    ["wallpaper", preferences.wallpaperIntensity, "%"],
    ["sidebar", preferences.sidebarWidth, " px"],
  ];
  for (const [name, value, suffix] of controls) {
    $(`${name}-range`).value = String(value);
    $(`${name}-value`).textContent = `${value}${suffix}`;
  }
  $("toggle-confirm-delete").classList.toggle("on", preferences.confirmDelete);
  $("toggle-voice-autoplay").classList.toggle("on", preferences.voiceAutoplay);
  $("auto-scale-toggle").classList.toggle("on", preferences.autoScale);
  $("notification-sound-toggle").classList.toggle("on", preferences.notificationSound);
  for (const button of document.querySelectorAll("#notification-content [data-notification-content]")) {
    button.classList.toggle("active", button.dataset.notificationContent === preferences.notificationContent);
  }
  $("notification-size-range").value = String(preferences.notificationSize);
  $("notification-size-value").textContent = `${preferences.notificationSize}%`;
  for (const button of document.querySelectorAll("#notification-colors [data-notification-color]")) {
    button.classList.toggle("active", button.dataset.notificationColor === preferences.notificationColor);
  }
  for (const button of document.querySelectorAll("#notification-position [data-notification-position]")) {
    button.classList.toggle("active", button.dataset.notificationPosition === preferences.notificationPosition);
  }
  $("compact-toggle").classList.toggle("on", preferences.compact);
  $("square-toggle").classList.toggle("on", preferences.squareAvatars);
  $("tails-toggle").classList.toggle("on", preferences.tails);
}

/**
 * Сколько непрочитанного всего — в заголовок, на панель задач и в трей.
 *
 * Считаем по всем беседам сразу: человеку важно «есть ли что-то», а не в каком
 * именно чате. Зовётся из renderConversations — то есть отовсюду, где счётчики
 * меняются, и добавлять вызов к каждому событию не придётся.
 */
function syncUnread() {
  let total = 0;
  for (const entry of state.conversations.values()) total += entry.unread ?? 0;
  for (const group of state.groups.values()) total += group.unread ?? 0;
  if (total === syncUnread.last) return;
  syncUnread.last = total;
  $("desk-unread").hidden = !total;
  $("desk-unread").textContent = total > 99 ? "99+" : String(total);
  invoke("set_unread", { count: total }).catch(() => {});
}

function syncWindowTitle() {
  $("window-title").textContent = settingsPage.classList.contains("hidden") ? "Valanium" : tr("Valanium — Настройки");
}

$("appearance-open").addEventListener("click", () => {
  settingsPage.classList.remove("hidden");
  syncWindowTitle();
});
$("appearance-close").addEventListener("click", () => {
  settingsPage.classList.add("hidden");
  hideSecurityValues();
  scheduleVisibleReads();
  syncWindowTitle();
});

for (const button of document.querySelectorAll("#theme-segment [data-theme]")) {
  button.addEventListener("click", () => {
    preferences.theme = button.dataset.theme;
    applyPreferences();
    savePreferences();
  });
}

for (const button of document.querySelectorAll(".settings-colors [data-color]")) {
  button.addEventListener("click", () => {
    preferences.accent = button.dataset.color;
    preferences.accentText = button.dataset.text;
    applyPreferences();
    savePreferences();
  });
}

for (const button of document.querySelectorAll("#divider-segment [data-dividers]")) {
  button.addEventListener("click", () => {
    preferences.dividers = button.dataset.dividers;
    applyPreferences();
    savePreferences();
  });
}

$("custom-accent").addEventListener("input", (event) => {
  preferences.accent = event.target.value;
  preferences.accentText = accentTextFor(preferences.accent);
  applyPreferences();
  savePreferences();
});

/**
 * Переключатели «одна кнопка — одно значение». Все устроены одинаково, поэтому
 * и заводятся одинаково: отдельный обработчик на каждый набор означал бы шесть
 * копий одного и того же кода.
 */
for (const [selector, attribute, property] of [
  ["#wallpaper-grid [data-wallpaper]", "wallpaper", "wallpaper"],
  ["#font-segment [data-font]", "font", "uiFont"],
  ["#motion-segment [data-motion]", "motion", "motion"],
  ["#clock-segment [data-clock]", "clock", "clock"],
  ["#sendkey-segment [data-sendkey]", "sendkey", "sendKey"],
]) {
  for (const button of document.querySelectorAll(selector)) {
    button.addEventListener("click", () => {
      preferences[property] = button.dataset[attribute];
      applyPreferences();
      savePreferences();
      // Время подписано в уже собранных пузырях: чтобы формат сменился и в
      // открытой переписке, кэш приходится собрать заново.
      if (property === "clock") rebuildHistory();
    });
  }
}

$("tails-toggle").addEventListener("click", () => {
  preferences.tails = !preferences.tails;
  applyPreferences();
  savePreferences();
});

$("auto-scale-toggle").addEventListener("click", () => {
  preferences.autoScale = !preferences.autoScale;
  applyPreferences();
  savePreferences();
});

$("notification-size-range").addEventListener("input", (event) => {
  preferences.notificationSize = Number(event.target.value);
  applyPreferences();
  savePreferences();
});

for (const button of document.querySelectorAll("#notification-colors [data-notification-color]")) {
  button.addEventListener("click", () => {
    preferences.notificationColor = button.dataset.notificationColor;
    applyPreferences();
    savePreferences();
  });
}

for (const button of document.querySelectorAll("#notification-position [data-notification-position]")) {
  button.addEventListener("click", () => {
    preferences.notificationPosition = button.dataset.notificationPosition;
    applyPreferences();
renderAutostart();
    savePreferences();
  });
}

/*
  Автозапуск.

  Состояние спрашиваем у системы, а не храним в своих настройках: ключ реестра
  человек может убрать чем угодно — чистильщиком, руками, другой сборкой, — и
  наша галочка тогда показывала бы то, чего нет.
*/
async function renderAutostart() {
  const on = await invoke("autostart_enabled").catch(() => false);
  $("autostart-toggle").classList.toggle("on", Boolean(on));
}

$("autostart-toggle").addEventListener("click", async () => {
  const button = $("autostart-toggle");
  const next = !button.classList.contains("on");
  button.disabled = true;
  try {
    await invoke("set_autostart", { enabled: next });
  } catch (error) {
    toast(trTemplate`Автозапуск: ${error}`);
  } finally {
    button.disabled = false;
    // Перечитываем, а не верим себе: если реестр отказал, галочка обязана
    // вернуться туда, где была.
    renderAutostart();
  }
});

for (const button of document.querySelectorAll("#notification-content [data-notification-content]")) {
  button.addEventListener("click", () => {
    preferences.notificationContent = button.dataset.notificationContent;
    applyPreferences();
    savePreferences();
  });
}

$("notification-sound-toggle").addEventListener("click", () => {
  preferences.notificationSound = !preferences.notificationSound;
  applyPreferences();
  savePreferences();
});

$("notification-test").addEventListener("click", () => {
  showDesktopNotification({ title: "Valanium", text: tr("Так будет выглядеть новое сообщение") });
});

/** Сбрасывает собранные пузыри, оставляя список бесед на месте. */
function rebuildHistory() {
  const open = conversationOf(state.current);
  history.clear();
  if (open) {
    $("messages").replaceChildren();
    loadOlder(open);
  }
}

for (const [name, property] of [
  ["font", "fontSize"], ["scale", "scale"], ["radius", "radius"], ["bubble", "bubbleRadius"],
  ["width", "messageWidth"], ["blur", "blur"], ["opacity", "panelOpacity"],
  ["wallpaper", "wallpaperIntensity"], ["sidebar", "sidebarWidth"],
]) {
  $(`${name}-range`).addEventListener("input", (event) => {
    preferences[property] = Number(event.target.value);
    applyPreferences();
    savePreferences();
  });
}

for (const [id, key] of [["toggle-confirm-delete", "confirmDelete"],
                         ["toggle-voice-autoplay", "voiceAutoplay"]]) {
  $(id).addEventListener("click", () => {
    preferences[key] = !preferences[key];
    applyPreferences();
    savePreferences();
  });
}

$("compact-toggle").addEventListener("click", () => {
  preferences.compact = !preferences.compact;
  applyPreferences();
  savePreferences();
});
$("square-toggle").addEventListener("click", () => {
  preferences.squareAvatars = !preferences.squareAvatars;
  applyPreferences();
  savePreferences();
});
$("settings-reset").addEventListener("click", () => {
  preferences = { ...preferenceDefaults };
  applyPreferences();
  savePreferences();
  toast(tr("Оформление сброшено"));
});
applyPreferences();

/*
  Вставка картинки из буфера.

  Слушаем на документе, а не на поле ввода: снимок экрана делают и вставляют не
  целясь курсором, и требовать сперва щёлкнуть по полю — лишний шаг там, где
  его никто не ждёт. Если в буфере текст, обработчик молча уходит и вставка
  идёт как обычно.
*/
/*
  Щелчок по уведомлению открывает беседу.

  Окно к этому моменту уже поднято командой в Rust: событие только выбирает
  беседу. Если её ещё нет в списке — заводим, иначе уведомление о первом
  сообщении от нового собеседника вело бы в пустоту.
*/
listen("valanium:open-chat", ({ payload }) => {
  const peer = typeof payload === "string" ? payload : payload?.device;
  if (!peer) return;
  if (!state.conversations.has(peer) && !isGroupKey(peer)) {
    state.conversations.set(peer, { conversation: null, unread: 0 });
    renderConversations();
  }
  selectConversation(peer);
});

document.addEventListener("paste", (event) => {
  // В настройках и модальных окнах вставлять картинку в переписку не нужно.
  if (!settingsPage.classList.contains("hidden")) return;
  if (document.querySelector("dialog[open],.modal:not(.hidden)")) return;
  if (!state.current) return;

  const file = [...(event.clipboardData?.items ?? [])]
    .find((item) => item.kind === "file" && item.type.startsWith("image/"))
    ?.getAsFile();
  if (!file) return;

  event.preventDefault();
  // Тот же редактор, что и у кнопки: вставка не должна быть вторым путём
  // отправки со своими правилами сжатия и своим качеством.
  openEditor(file, "message");
});

document.addEventListener("keydown", (event) => {
  if (event.target.closest?.("dialog[open]")) return;
  // Ctrl+Z возвращает последнее удалённое. В поле ввода не перехватываем:
  // там та же комбинация отменяет набор текста, и это ожидаемее.
  if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === "z") {
    if (inTextField(event.target)) return;
    if (undoLast()) event.preventDefault();
    return;
  }

  if (event.key !== "Escape") return;
  if (bulkSelection.kind) { clearBulkSelection(); return; }
  if (!$("image-viewer").classList.contains("hidden")) return closeImageViewer();
  // Закрываем по одному слою за нажатие: Escape в открытом окне исключений не
  // должен заодно захлопывать и настройки под ним.
  if (emojiPanel) return closeEmoji();
  if (!$("chat-search").classList.contains("hidden")) {
    $("chat-search").classList.add("hidden");
    return closeSearch();
  }
  if (editing) return cancelEdit();
  if (!$("exceptions-modal").classList.contains("hidden")) return closeExceptions();
  if (!$("photo-editor").classList.contains("hidden")) return closeEditor();
  settingsPage.classList.add("hidden");
  hideSecurityValues();
  scheduleVisibleReads();
  syncWindowTitle();
});

audioCalls = createCalls({send:submit,tr,nameOf:displayName,paintAvatar:applyAvatar,notify:showDesktopNotification,ringEnabled:()=>Boolean(preferences.notificationSound)});
$("profile-link-device").addEventListener("click", () => $("pairing-settings").click());
pairing = createPairing({ send: submit, invoke, tr, hasIdentity: () => Boolean(state.device),
  onion: () => preferences.transport === 'onion', prepareTor: ensureOnionize });
listen("valanium:incoming", ({payload}) => pairing.incoming(payload));
listen("valanium:pairing-foreground", ({ payload }) => {
  if (!payload) pairing.stop();
  else if ($("screen-locked").classList.contains("hidden") && $("screen-boot").classList.contains("hidden")) pairing.start(Boolean(state.device));
});
boot();

// --- редактор фото -----------------------------------------------------------

/**
 * Правка снимка перед отправкой: кадр, поворот, отражение, тон.
 *
 * Всё считается на месте, в canvas. Исходник никуда не уходит и нигде не
 * остаётся: наружу выходит только пережатый JPEG, который и попадает в
 * шифрованное сообщение. Метаданные снимка — EXIF с геопозицией, моделью
 * камеры и временем — при этом теряются. Это не побочный эффект, а одна из
 * причин гнать фотографию через canvas, а не отправлять файл как есть.
 */
let editorGestureCleanup = null;
const editor = {
  /** Исходник, уже повёрнутый и отражённый, в рабочем разрешении. */
  work: null,
  strokes: [], drawing: false, zoom: 1, panX: 0, panY: 0,
  /** Кадр в координатах `work`. */
  crop: null,
  rotation: 0,
  flipped: false,
  ratio: 0,
  source: null,
  /** Куда уедет результат: в переписку или в аватар. */
  target: "message",
  /** Размер холста на экране — для перевода координат рамки. */
  view: { width: 0, height: 0 },
};

/** Длинная сторона рабочего изображения. Больше в переписке не нужно. */
const WORK_MAX_SIDE = 1600;
/** Потолок base64 у фотографии в сообщении. */
const PHOTO_MAX_BASE64 = 700000;
/** У аватара свой потолок: сервер принимает не больше 256 КиБ после декода. */
const AVATAR_MAX_BASE64 = 80000;
/** Минимальная сторона кадра: меньше уже не кадрирование, а промах. */
const MIN_CROP = 48;

function debounce(fn, ms) {
  let timer = 0;
  return () => {
    clearTimeout(timer);
    timer = setTimeout(fn, ms);
  };
}

function clamp(value, min, max) {
  return Math.min(Math.max(value, min), Math.max(min, max));
}

function filterString() {
  const value = (id) => Number($(id).value);
  return `brightness(${value("editor-brightness")}%) contrast(${value("editor-contrast")}%) `
    + `saturate(${value("editor-saturation")}%)`;
}

/** Пересобирает `work` из исходника с учётом поворота и отражения. */
function rebuildWork() {
  const bitmap = editor.source;
  const swapped = editor.rotation % 180 !== 0;
  const sourceWidth = swapped ? bitmap.height : bitmap.width;
  const sourceHeight = swapped ? bitmap.width : bitmap.height;

  const scale = Math.min(1, WORK_MAX_SIDE / Math.max(sourceWidth, sourceHeight));
  const width = Math.max(1, Math.round(sourceWidth * scale));
  const height = Math.max(1, Math.round(sourceHeight * scale));

  const canvas = document.createElement("canvas");
  canvas.width = width;
  canvas.height = height;
  const ctx = canvas.getContext("2d", { alpha: false });
  ctx.fillStyle = "#000";
  ctx.fillRect(0, 0, width, height);

  ctx.translate(width / 2, height / 2);
  ctx.rotate((editor.rotation * Math.PI) / 180);
  if (editor.flipped) ctx.scale(-1, 1);
  const drawWidth = swapped ? height : width;
  const drawHeight = swapped ? width : height;
  ctx.drawImage(bitmap, -drawWidth / 2, -drawHeight / 2, drawWidth, drawHeight);

  editor.work = canvas;
}

/** Кадр по умолчанию: всё изображение, подрезанное под выбранное соотношение. */
function resetCrop() {
  editor.zoom = 1; editor.panX = editor.panY = 0;
  const { width, height } = editor.work;
  if (!editor.ratio) {
    editor.crop = { x: 0, y: 0, width, height };
    return;
  }
  let cropWidth = width;
  let cropHeight = width / editor.ratio;
  if (cropHeight > height) {
    cropHeight = height;
    cropWidth = height * editor.ratio;
  }
  editor.crop = {
    x: (width - cropWidth) / 2,
    y: (height - cropHeight) / 2,
    width: cropWidth,
    height: cropHeight,
  };
}

function drawEditor() {
  const canvas = $("editor-canvas");
  const stage = $("editor-stage");
  const work = editor.work;

  // Холст показываем вписанным в сцену явным масштабом, а не «как ляжет по
  // CSS»: рамка кадра живёт в этих же координатах, и без известного масштаба
  // её нечем переводить в пиксели изображения.
  const maxWidth = Math.max(120, stage.clientWidth - 2);
  const maxHeight = Math.max(160, Math.round(window.innerHeight * 0.46));
  const scale = Math.min(maxWidth / work.width, maxHeight / work.height, 1);
  const width = Math.max(1, Math.round(work.width * scale));
  const height = Math.max(1, Math.round(work.height * scale));

  canvas.width = width;
  canvas.height = height;
  const ctx = canvas.getContext("2d", { alpha: false });
  ctx.filter = filterString();
  ctx.drawImage(work, 0, 0, width, height);
  ctx.filter = "none";
  ctx.save(); ctx.scale(width/work.width, height/work.height); drawEditorStrokes(ctx); ctx.restore();
  $("editor-viewport").style.width = `${width}px`;
  $("editor-viewport").style.height = `${height}px`;
  stage.style.height = `${height}px`;
  updateEditorViewport();
  editor.view = { width, height };

  positionCrop();
  scheduleEstimate();
}

function positionCrop() {
  const box = $("editor-crop");
  const canvas = $("editor-canvas");
  const scale = editor.view.width / editor.work.width;

  box.style.left = `${canvas.offsetLeft + editor.crop.x * scale}px`;
  box.style.top = `${canvas.offsetTop + editor.crop.y * scale}px`;
  box.style.width = `${editor.crop.width * scale}px`;
  box.style.height = `${editor.crop.height * scale}px`;
}

/** Итоговый JPEG. Качество снижается, пока результат не влезет в лимит. */
function renderPhoto(maxBase64, startQuality) {
  const crop = editor.crop;
  const canvas = document.createElement("canvas");
  const scale=Math.min(1,(editor.target === "avatar" || editor.target === "channel-icon" ? 384 : 1600)/Math.max(crop.width,crop.height));
  canvas.width = Math.max(1, Math.round(crop.width*scale));
  canvas.height = Math.max(1, Math.round(crop.height*scale));

  const ctx = canvas.getContext("2d", { alpha: false });
  ctx.fillStyle = "#000";
  ctx.fillRect(0, 0, canvas.width, canvas.height);
  ctx.filter = filterString();
  ctx.drawImage(editor.work, crop.x, crop.y, crop.width, crop.height,
    0, 0, canvas.width, canvas.height);

  ctx.filter = "none";
  ctx.save(); ctx.scale(canvas.width/crop.width, canvas.height/crop.height);
  ctx.translate(-crop.x, -crop.y); drawEditorStrokes(ctx); ctx.restore();

  let quality = startQuality;
  let data = "";
  do {
    data = canvas.toDataURL("image/jpeg", quality).split(",")[1];
    quality -= 0.1;
  } while (data.length > maxBase64 && quality >= 0.4);

  return { data, width: canvas.width, height: canvas.height, tooBig: data.length > maxBase64 };
}

function editorLimit() {
  return editor.target === "avatar" || editor.target === "channel-icon"
    ? AVATAR_MAX_BASE64 : PHOTO_MAX_BASE64;
}

/** Показывает вес результата: иначе «слишком большое» прилетает уже при отправке. */
function updateEstimate() {
  if (!editor.work) return;
  const { data, width, height, tooBig } = renderPhoto(editorLimit(), Number($("editor-quality").value) / 100);
  const kb = Math.round((data.length * 0.75) / 1024);
  $("editor-size").textContent = tooBig
    ? tr("не помещается — уменьшите кадр")
    : trTemplate`${width}×${height} · ${kb} КБ`;
  $("editor-send").disabled = tooBig;
}

const scheduleEstimate = debounce(updateEstimate, 160);

function syncEditorOutputs() {
  $("editor-brightness-value").textContent = `${$("editor-brightness").value}%`;
  $("editor-contrast-value").textContent = `${$("editor-contrast").value}%`;
  $("editor-saturation-value").textContent = `${$("editor-saturation").value}%`;
  $("editor-quality-value").textContent = $("editor-quality").value;
}

async function openEditor(file, target, recipient = state.current) {
  editor.recipient = recipient;
  try {
    editor.source = await createImageBitmap(file);
  } catch {
    toast(tr("Не удалось прочитать изображение"));
    return;
  }
  editor.target = target;
  editor.strokes = []; editor.drawing = false;
  $("editor-draw").classList.remove("active");
  editor.rotation = 0;
  editor.flipped = false;
  const square = target === "avatar" || target === "channel-icon";
  editor.ratio = square ? 1 : 0;

  for (const input of ["editor-brightness", "editor-contrast", "editor-saturation"]) {
    $(input).value = "100";
  }
  $("editor-quality").value = square ? "86" : "82";
  syncEditorOutputs();
  $("editor-caption").value = "";
  $("editor-caption").classList.toggle("hidden", square);
  $("editor-title").textContent = target === "avatar" ? tr("Аватар")
    : target === "channel-icon" ? tr("Значок канала") : tr("Фото");
  // У аватара кадр всегда квадратный — выбор соотношения только запутывал бы.
  $("editor-ratios").classList.toggle("hidden", square);
  for (const button of $("editor-ratios").querySelectorAll("button")) {
    button.classList.toggle("active", Number(button.dataset.ratio) === editor.ratio);
  }

  rebuildWork();
  resetCrop();
  $("photo-editor").classList.remove("hidden");
  drawEditor();
}

function closeEditor() {
  editorGestureCleanup?.();
  $("photo-editor").classList.add("hidden");
  editor.source?.close?.();
  editor.source = null;
  editor.work = null;
  editor.strokes = [];
}

// --- перетаскивание рамки -----------------------------------------------------

/**
 * Тянем углы и саму рамку указателем.
 *
 * Pointer events, а не mouse: они одинаково работают с мышью, пером и
 * тачпадом, а слушатели на window не теряют жест, если курсор ушёл за край
 * рамки, — без этого она залипала бы в последнем положении.
 */
function drawEditorStrokes(ctx) {
  ctx.lineCap = "round"; ctx.lineJoin = "round";
  for (const stroke of editor.strokes) {
    ctx.strokeStyle = stroke.color; ctx.lineWidth = stroke.width;
    ctx.beginPath(); ctx.moveTo(stroke.points[0].x, stroke.points[0].y);
    for (const point of stroke.points) ctx.lineTo(point.x, point.y);
    ctx.stroke();
  }
}
function updateEditorViewport() {
  $("editor-viewport").style.transform = `translate(${editor.panX}px, ${editor.panY}px) scale(${editor.zoom})`;
  $("editor-zoom").value = editor.zoom;
  $("editor-zoom-value").textContent = `${editor.zoom.toFixed(1)}×`;
}
$("editor-zoom").addEventListener("input", event => {
  editor.zoom = Number(event.target.value); editor.panX = editor.panY = 0; updateEditorViewport();
});
$("editor-draw").addEventListener("click", () => {
  editor.drawing = !editor.drawing; $("editor-draw").classList.toggle("active", editor.drawing);
});
$("editor-undo-stroke").addEventListener("click", () => { editor.strokes.pop(); drawEditor(); });
$("editor-stage").addEventListener("pointerdown", event => {
  if (!editor.drawing && !(editor.zoom > 1 && !event.target.dataset.handle)) return;
  if (event.button !== 0) return;
  event.preventDefault(); event.stopPropagation();
  const start = { x: event.clientX, y: event.clientY, panX: editor.panX, panY: editor.panY };
  const bounds = $("editor-canvas").getBoundingClientRect();
  const point = e => ({ x: clamp((e.clientX-bounds.left)/bounds.width*editor.work.width, 0, editor.work.width),
    y: clamp((e.clientY-bounds.top)/bounds.height*editor.work.height, 0, editor.work.height) });
  const stroke = editor.drawing ? { color: $("editor-ink").value, width: Number($("editor-brush").value), points: [point(event)] } : null;
  if (stroke) { const first = stroke.points[0]; stroke.points.push({ x: first.x+.01, y: first.y }); editor.strokes.push(stroke); drawEditor(); }
  const move = e => {
    if (stroke) { stroke.points.push(point(e)); drawEditor(); }
    else {
      const maxX = editor.view.width*(editor.zoom-1)/2, maxY = editor.view.height*(editor.zoom-1)/2;
      editor.panX = clamp(start.panX+e.clientX-start.x, -maxX, maxX);
      editor.panY = clamp(start.panY+e.clientY-start.y, -maxY, maxY); updateEditorViewport();
    }
  };
  const up = () => { window.removeEventListener("pointermove", move); window.removeEventListener("pointerup", up); window.removeEventListener("pointercancel", up); editorGestureCleanup = null; scheduleEstimate(); };
  editorGestureCleanup?.(); editorGestureCleanup = up;
  window.addEventListener("pointermove", move); window.addEventListener("pointerup", up); window.addEventListener("pointercancel", up);
}, true);

$("editor-crop").addEventListener("pointerdown", (event) => {
  const handle = event.target.dataset ? event.target.dataset.handle : null;
  const scale = editor.view.width / editor.work.width * editor.zoom;
  // Точка начала жеста и исходный кадр — раздельно. В одном объекте поля `x` и
  // `y` у них называются одинаково, и кадр затирал бы позицию указателя: жест
  // считался бы от угла картинки, а рамка дёргалась бы к краю вместо того,
  // чтобы следовать за курсором.
  const origin = { x: event.clientX, y: event.clientY };
  const start = { ...editor.crop };
  event.preventDefault();

  const onMove = (move) => {
    const dx = (move.clientX - origin.x) / scale;
    const dy = (move.clientY - origin.y) / scale;
    editor.crop = handle ? resizeCrop(start, handle, dx, dy) : moveCrop(start, dx, dy);
    positionCrop();
    scheduleEstimate();
  };
  const onUp = () => {
    window.removeEventListener("pointermove", onMove);
    window.removeEventListener("pointerup", onUp);
    window.removeEventListener("pointercancel", onUp);
    editorGestureCleanup = null;
  };
  editorGestureCleanup?.(); editorGestureCleanup = onUp;
  window.addEventListener("pointermove", onMove);
  window.addEventListener("pointerup", onUp);
  window.addEventListener("pointercancel", onUp);
});

function moveCrop(start, dx, dy) {
  const { width, height } = editor.work;
  return {
    x: clamp(start.x + dx, 0, width - start.width),
    y: clamp(start.y + dy, 0, height - start.height),
    width: start.width,
    height: start.height,
  };
}

function resizeCrop(start, handle, dx, dy) {
  const { width: maxWidth, height: maxHeight } = editor.work;
  let { x, y, width, height } = start;

  if (handle.includes("w")) {
    const nx = clamp(start.x + dx, 0, start.x + start.width - MIN_CROP);
    width = start.x + start.width - nx;
    x = nx;
  } else {
    width = clamp(start.width + dx, MIN_CROP, maxWidth - start.x);
  }

  if (handle.includes("n")) {
    const ny = clamp(start.y + dy, 0, start.y + start.height - MIN_CROP);
    height = start.y + start.height - ny;
    y = ny;
  } else {
    height = clamp(start.height + dy, MIN_CROP, maxHeight - start.y);
  }

  if (editor.ratio) {
    // Соотношение ведёт ширина; высота подстраивается и, если упёрлась в край,
    // тянет ширину обратно — иначе рамка вылезала бы за изображение.
    height = width / editor.ratio;
    if (y + height > maxHeight) {
      height = maxHeight - y;
      width = height * editor.ratio;
    }
    if (handle.includes("n")) y = start.y + start.height - height;
    if (handle.includes("w")) x = start.x + start.width - width;
  }

  return {
    x: clamp(x, 0, maxWidth - width),
    y: clamp(y, 0, maxHeight - height),
    width,
    height,
  };
}

// --- органы управления --------------------------------------------------------

$("editor-close").addEventListener("click", closeEditor);
$("photo-editor").addEventListener("click", (event) => {
  if (event.target === $("photo-editor")) closeEditor();
});

$("editor-rotate").addEventListener("click", () => {
  const oldWidth = editor.work.width, oldHeight = editor.work.height;
  for (const stroke of editor.strokes) for (const point of stroke.points) {
    const x = point.x; point.x = oldHeight-point.y; point.y = x;
  }
  editor.rotation = (editor.rotation + 90) % 360;
  rebuildWork();
  resetCrop();
  drawEditor();
});

$("editor-flip").addEventListener("click", () => {
  for (const stroke of editor.strokes) for (const point of stroke.points) {
    if (editor.rotation % 180 === 0) point.x = editor.work.width-point.x;
    else point.y = editor.work.height-point.y;
  }
  editor.flipped = !editor.flipped;
  rebuildWork();
  drawEditor();
});

$("editor-reset").addEventListener("click", () => {
  editor.strokes = [];
  editor.rotation = 0;
  editor.flipped = false;
  for (const input of ["editor-brightness", "editor-contrast", "editor-saturation"]) {
    $(input).value = "100";
  }
  syncEditorOutputs();
  rebuildWork();
  resetCrop();
  drawEditor();
});

for (const button of $("editor-ratios").querySelectorAll("button")) {
  button.addEventListener("click", () => {
    editor.ratio = Number(button.dataset.ratio);
    for (const other of $("editor-ratios").querySelectorAll("button")) {
      other.classList.toggle("active", other === button);
    }
    resetCrop();
    positionCrop();
    updateEstimate();
  });
}

for (const id of ["editor-brightness", "editor-contrast", "editor-saturation", "editor-quality"]) {
  $(id).addEventListener("input", () => {
    syncEditorOutputs();
    if (id === "editor-quality") scheduleEstimate();
    else drawEditor();
  });
}

$("editor-send").addEventListener("click", async () => {
  const quality = Number($("editor-quality").value) / 100;

  if (editor.target === "avatar") {
    const { data, tooBig } = renderPhoto(AVATAR_MAX_BASE64, quality);
    if (tooBig) {
      toast(tr("Аватар не помещается — уменьшите кадр"));
      return;
    }
    closeEditor();
    avatarEditGeneration++;
    await submit({ type: "profile_set", avatar_mime: "image/jpeg", avatar_base64: data });
    toast(tr("Аватар загружается…"));
    return;
  }

  const peer = editor.recipient;
  if (!peer) {
    closeEditor();
    return;
  }
  const { data, width, height, tooBig } = renderPhoto(PHOTO_MAX_BASE64, quality);
  if (tooBig) {
    toast(tr("Фото не помещается — уменьшите кадр"));
    return;
  }

  const caption = $("editor-caption").value.trim();
  closeEditor();

  const content = { type: "image", id: logicalId(), mime: "image/jpeg", data, width, height };
  if (caption) content.caption = caption;
  const body = encodeContent(content);
  if (await submit({ type: "send", recipient_device: peer, body })) {
    appendMessage({ outgoing: true, body, created_at: Date.now() }, conversationOf(peer));
  }
});

// --- настройки: категории ------------------------------------------------------

for (const button of document.querySelectorAll("#settings-nav button[data-section]")) {
  button.addEventListener("click", () => openSettingsSection(button.dataset.section));
}

$("transport-segment").addEventListener("keydown", event => {
  if (!["ArrowLeft","ArrowRight","ArrowUp","ArrowDown"].includes(event.key)) return;
  event.preventDefault();
  const next = event.currentTarget.querySelector('[aria-checked="false"]');
  next?.focus();
  next?.click();
});
for (const button of document.querySelectorAll("#transport-segment [data-transport]")) {
  button.addEventListener("click", () => {
    const mode = button.dataset.transport;
    if (!SERVER_URLS[mode] || mode === preferences.transport) return;
    preferences.transport = mode;
    savePreferences(); applyPreferences();
    void connectSelectedRoute({ disconnect: true });
  });
}
$("network-retry").addEventListener("click", () => { void connectSelectedRoute({ disconnect: true }); });

function renderEntryConnection() {
  const tor = preferences.transport === "onion";
  $("entry-connection").querySelector("b").textContent = tor ? "Tor" : "Auto";
  const install = $("entry-install-tor");
  install.classList.toggle("hidden", !tor || install.dataset.installed === "true");
}

async function connectSelectedRoute({ disconnect = false } = {}) {
  const generation = ++connectionGeneration;
  const mode = preferences.transport;
  const url = SERVER_URLS[mode] || SERVER_URLS.onion;
  if (disconnect) await submit({ type: "disconnect" });
  if (!state.device || generation !== connectionGeneration) return;
  setConnection("connecting", mode === "onion" ? tr("Подготавливаем Tor…") : tr("Подключаемся через Auto…"));
  if (mode === "onion") {
    try { await ensureOnionize(); }
    catch (error) {
      if (generation === connectionGeneration) setConnection("offline", String(error.message ?? error));
      return;
    }
  } else {
    // Auto connects immediately. Prepare its Tor fallback without blocking Relay
    // or initiating an executable download.
    void invoke("onionize_status").then(tor => {
      if (tor?.installed && generation === connectionGeneration && preferences.transport === "auto")
        return ensureOnionize();
    }).catch(() => {});
  }
  if (generation === connectionGeneration && preferences.transport === mode)
    await submit({ type: "connect", url });
}

/*
  Встроенный Tor.

  Проверок две, и обе обязательны. Подпись манифеста тем же ключом, что и у
  обновлений, говорит, какой файл правильный; хеш скачанного говорит, что
  приехал именно он. Одна другую не заменяет.

  Скачивание, сверка хеша и запуск живут в Rust намеренно: этот файл потом
  выполняется, и решать о его подлинности во фронтенде — не то место.
*/
let onionizeError = "";
$("entry-install-tor")?.addEventListener("click", () => {
  confirmAction(tr("Скачать Tor?"), tr("Установщик обратится к valanium.com и GitHub по обычному HTTPS. Они увидят сетевой адрес этого запроса. Данные регистрации не отправляются. После установки регистрация пойдёт только через Tor."), async () => {
    const button = $("entry-install-tor");
    button.disabled = true;
    button.textContent = tr("Скачиваем и проверяем подпись…");
    try {
      await invoke("onionize_install");
      button.textContent = tr("Tor установлен — можно регистрироваться");
      button.dataset.installed = "true";
      renderEntryConnection();
      void prewarmOnionize();
    } catch (error) {
      $("entry-error").textContent = String(error.message ?? error);
      button.textContent = tr("Повторить установку Tor (HTTPS)");
    } finally { button.disabled = false; }
  });
});

async function refreshOnionize() {
  const card = $("onionize-card");
  if (!card) return;
  const state = await invoke("onionize_status").catch(() => null);
  // Именно объект: сборка без этой команды ответит чем угодно, и трогать поля
  // у не-объекта значит показать карточку в выдуманном состоянии.
  if (!state || typeof state !== "object") {
    $("onionize-note").textContent = tr("Состояние Tor недоступно");
    for (const key of ["install","start","stop"]) $("onionize-" + key).classList.add("hidden");
    return;
  }
  const stoppedUnexpectedly = card.dataset.running === "true" && !state.running;
  card.dataset.running = String(state.running);
  if (stoppedUnexpectedly && preferences.transport === "onion")
    void connectSelectedRoute({ disconnect: true });

  $("entry-install-tor").dataset.installed = String(state.installed);
  renderEntryConnection();
  const note = $("onionize-note");
  const hint = $("onionize-hint");
  let circuitView = $("onionize-circuit");
  if (!circuitView) {
    circuitView = document.createElement("pre");
    circuitView.id = "onionize-circuit";
    circuitView.className = "tor-circuit";
    card.appendChild(circuitView);
  }
  const circuit = state.circuit;
  if (circuit && Array.isArray(circuit.hops)) {
    const rows = circuit.hops.slice(0, 8).map((ips, index) =>
      `  ${index + 1}. ${index === 0 ? tr("Входной узел") : tr("Узел Tor")}: ${Array.isArray(ips) ? ips.join(", ") : tr("IP недоступен")}`);
    circuitView.textContent = trTemplate`${circuit.active ? tr("Активная цепочка") : tr("Последняя цепочка (соединение закрыто)")}\nЭто устройство\n${rows.join("\n")}\n  → ${String(circuit.destination ?? "")}\nСерверная часть onion-цепочки скрыта. Геолокация не запрашивается.`;
  } else {
    circuitView.textContent = tr("IP появятся после onion-соединения. Для просмотра цепочки нужен Onionize 0.1.1 или новее.");
  }
  $("onionize-install").classList.toggle("hidden", state.installed);
  $("onionize-start").classList.toggle("hidden", !state.installed || state.running || onionizeWarming || Boolean(onionizeStartup));
  $("onionize-stop").classList.toggle("hidden", !state.running);

  if (onionizeError) {
    note.textContent = tr("Не удалось подготовить Tor");
    hint.textContent = onionizeError;
  } else if (onionizeWarming || onionizeStartup) {
    note.textContent = tr("Подключаемся к сети Tor…");
    hint.textContent = tr("Первый раз это занимает около минуты. Приложением можно пользоваться.");
  } else if (state.running) {
    note.textContent = tr("Запущен");
    hint.textContent = trTemplate`Локальный вход: ${state.socks ?? "—"}`;
  } else if (state.installed) {
    note.textContent = tr("Остановлен");
    hint.textContent = tr("Первый запуск строит цепь около минуты, дальше примерно десять секунд.");
  } else {
    note.textContent = tr("Установите Tor, чтобы использовать этот маршрут.");
    hint.textContent = tr("Первый запуск строит цепь Tor примерно минуту — это нормально и происходит один раз.");
  }
}

/*
  Фоновый прогрев.

  Замерено: первая цепь строится около пятидесяти секунд, последующие — около
  трёх. Начинать это по нажатию «Onion» значит показать человеку минуту
  неработающего приложения, а минута молчания читается как поломка. Поэтому
  цепь строится заранее — как только видно, что она понадобится.

  Греем только при выбранном Onion. Держать Tor поднятым на обычных маршрутах
  значило бы тратить батарею и трафик на то, чем человек не пользуется, и
  оставлять след там, где его не просили.
*/
let onionizeWarming = false;
let onionizeStartup = null;

function ensureOnionize() {
  if (onionizeStartup) return onionizeStartup;
  onionizeStartup = (async () => {
    const state = await invoke("onionize_status");
    if (!state?.installed) throw new Error(tr("Tor не установлен. Установите его в настройках подключения; загрузка требует обычного HTTPS-соединения."));
    return invoke("onionize_start");
  })().finally(() => { onionizeStartup = null; });
  return onionizeStartup;
}

async function prewarmOnionize() {
  if (onionizeWarming || preferences.transport !== "onion") return;
  const state = await invoke("onionize_status").catch(() => null);
  if (!state || typeof state !== "object") return;
  if (state.running) return;

  onionizeWarming = true;
  onionizeError = "";
  refreshOnionize();
  try {
    await ensureOnionize();
  } catch (error) {
    onionizeError = String(error.message ?? error);
  } finally {
    onionizeWarming = false;
    refreshOnionize();
  }
}

$("onionize-install")?.addEventListener("click", async () => {
  const button = $("onionize-install");
  button.disabled = true;
  const previous = button.textContent;
  onionizeError = "";
  button.textContent = tr("Скачиваем и проверяем…");
  try {
    await invoke("onionize_install");
    toast(tr("Tor установлен"));
  } catch (error) {
    onionizeError = String(error.message ?? error);
    toast(trTemplate`Не удалось установить Tor: ${error.message ?? error}`);
  } finally {
    button.disabled = false;
    button.textContent = previous;
    refreshOnionize();
    // Поставили при выбранном Onion — греем сразу, не дожидаясь, пока человек
    // упрётся в минуту ожидания.
    if (!onionizeError) {
      await prewarmOnionize();
      if (state.device && preferences.transport === "onion")
        await connectSelectedRoute({ disconnect: true });
    }
  }
});

$("onionize-start")?.addEventListener("click", async () => {
  const button = $("onionize-start");
  button.disabled = true;
  const previous = button.textContent;
  // Честный текст вместо крутилки: минута молчания читается как поломка.
  button.textContent = tr("Строим цепь Tor…");
  onionizeError = "";
  try {
    const socks = await invoke("onionize_start");
    toast(tr("Tor готов"));
    if (state.device) void connectSelectedRoute({ disconnect: true });
  } catch (error) {
    onionizeError = String(error.message ?? error);
    toast(trTemplate`Tor не запустился: ${error}`);
  } finally {
    button.disabled = false;
    button.textContent = previous;
    refreshOnionize();
  }
});

$("onionize-stop")?.addEventListener("click", async () => {
  $("onionize-card").dataset.running = "false";
  if (preferences.transport === "onion") {
    ++connectionGeneration;
    await submit({ type: "disconnect" });
    setConnection("offline", tr("Tor остановлен"));
  }
  await invoke("onionize_stop").catch((error) => toast(`Tor: ${error}`));
  refreshOnionize();
});

refreshOnionize();
prewarmOnionize();
setInterval(() => {
  const card = $("onionize-card");
  if (!document.hidden && card && (card.getClientRects().length || (preferences.transport === "onion" && state.device))) refreshOnionize();
}, 3000);

function hideSecurityValues() {
  if (!$("recovery-code-box").classList.contains("hidden")) state.recoveryWords = "";
  $("show-recovery-code").textContent = tr("Показать фразу");
  $("recovery-code-text").textContent = "";
  $("recovery-code-box").classList.add("hidden");
  $("copy-recovery-code").classList.add("hidden");
  $("lock-current").value = $("lock-next").value = "";
}
function openPrivacyGroup(index) {
  openSettingsSection("privacy");
  privacyTab = index;
  renderPrivacyTabs();
  renderPrivacy();
}
for (const shortcut of document.querySelectorAll("[data-jump]")) {
  shortcut.onclick = () => {
    if (shortcut.dataset.jump === "activity") {
      openPrivacyGroup(PRIVACY_GROUPS.findIndex(group => group.rules.some(rule => rule.key === "presence")));
    } else openSettingsSection(shortcut.dataset.jump);
  };
}
function openSettingsSection(name) {
  for (const button of document.querySelectorAll("#settings-nav button[data-section]")) {
    button.classList.toggle("active", button.dataset.section === name);
    if(button.dataset.section === name)button.setAttribute("aria-current","page");else button.removeAttribute("aria-current");
  }
  for (const section of document.querySelectorAll(".settings-section")) {
    section.classList.toggle("hidden", section.dataset.section !== name);
  }
  $("settings-content").scrollTo({top:0, behavior:"instant"});
  $("settings-search").value = "";
  $("settings-search-results").replaceChildren();
  if (name !== "security") hideSecurityValues();
  // Числа спрашиваем при открытии раздела: держать их свежими всё время —
  // значит опрашивать базу впустую.
  if (name === "data") submit({ type: "storage" });
  if (name === "transport") void refreshOnionize();
  if (name === "profile") void pairing?.refreshProfiles();
}

// --- приватность ---------------------------------------------------------------

/**
 * Описание правил, а не пятнадцать отдельных обработчиков.
 *
 * Экран собирается из этого списка, поэтому новое правило добавляется здесь и в
 * `privacy.rs` — и больше нигде. `scopes` перечисляет круги, которые вообще
 * имеют смысл для этого правила: у превью ссылок «одобренные» лишние, а у
 * последней активности лишние и они, и «одобренные».
 */
const PRIVACY_GROUPS = [
  {
    title: tr("Сообщения"),
    rules: [
      {
        key: "direct_messages",
        label: tr("Личные сообщения"),
        hint: tr("Кто может вам написать. Сервер не ставит конверты посторонних в очередь. Перед ограничением входящих дождитесь обмена пропусками: оба устройства должны быть подключены."),
        scopes: ["everyone", "approved", "contacts", "nobody"],
      },
    ],
  },
  {
    title: tr("Вложения и звонки"),
    rules: [
      { key: "media", label: tr("Фото и видео"), hint: tr("Вложения от незнакомых людей не будут показаны и сохранены.") },
      { key: "voice", label: tr("Голосовые сообщения"), hint: "" },
      { key: "files", label: tr("Файлы"), hint: "" },
      { key: "calls", label: tr("Звонки"), hint: tr("Кто может вам звонить."), scopes: ["everyone", "approved", "contacts", "nobody"] },
      {
        key: "link_previews",
        label: tr("Превью ссылок"),
        hint: tr("Чтобы показать превью, нужно сходить на чужой сайт — и он увидит, что ссылку открыли именно вы. Поэтому по умолчанию выключено."),
        scopes: ["everyone", "contacts", "nobody"],
      },
    ],
  },
  {
    title: tr("Активность"),
    rules: [
      { key: "presence", label: tr("Сейчас в сети"), hint: "", scopes: ["everyone", "contacts", "nobody"] },
      {
        key: "last_seen",
        label: tr("Последняя активность"),
        hint: tr("По времени появления восстанавливают распорядок дня. По умолчанию — никому."),
        scopes: ["everyone", "contacts", "nobody"],
      },
      {
        key: "read_receipts",
        label: tr("Отчёты о прочтении"),
        hint: tr("Кому показывать доставку и прочтение ваших входящих сообщений."),
        scopes: ["everyone", "contacts", "nobody"],
      },
      { key: "typing", label: tr("Индикатор набора текста"), hint: "", scopes: ["everyone", "contacts", "nobody"] },
      { key: "voice_recording_hint", label: tr("Показывать запись голосового"), hint: "", scopes: ["everyone", "contacts", "nobody"] },
    ],
  },
  {
    title: tr("Профиль и поиск"),
    rules: [
      { key: "profile_avatar", label: tr("Аватар"), hint: "", scopes: ["everyone", "approved", "contacts", "nobody"] },
      { key: "profile_name", label: tr("Имя профиля"), hint: "", scopes: ["everyone", "contacts", "nobody"] },
    ],
  },
];

const SCOPE_LABELS = {
  everyone: tr("Все"),
  approved: tr("Одобренные"),
  contacts: tr("Контакты"),
  nobody: tr("Никто"),
};

const DEFAULT_SCOPES = ["everyone", "approved", "contacts", "nobody"];

/**
 * Правила, которые сервер пока не проверяет.
 *
 * Список повторяет `Privacy::server_enforced` в ядре. Дублируется намеренно:
 * интерфейс обязан подписать такое правило честно даже до того, как ядро
 * ответит, — а обещать защиту, которой нет, нельзя.
 */
const CLIENT_ONLY_RULES = new Set();

const CLIENT_ONLY_NOTE = tr("Проверяется на этом устройстве. Сервер о правиле пока не знает: ")
  + tr("сообщение всё равно доедет, но показано не будет.");

/** Текущий документ правил. Приходит из ядра, туда же и уезжает. */
let privacy = null;
let maximumPrivacyPending = false;
$("privacy-maximize").addEventListener("click", async () => {
  if (maximumPrivacyPending) return;
  maximumPrivacyPending = true;
  $("privacy-maximize").disabled = true;
  if (!await submit({ type: "privacy_maximize" })) {
    maximumPrivacyPending = false;
    $("privacy-maximize").disabled = false;
  }
});

/** Какая группа правил открыта. Пятнадцать правил одним списком не читаются. */
let privacyTab = 0;

function renderPrivacyTabs() {
  const host = $("privacy-tabs");
  host.replaceChildren();
  PRIVACY_GROUPS.forEach((group, index) => {
    const button = document.createElement("button");
    button.type = "button";
    button.setAttribute("role", "tab");
    button.textContent = group.title;
    button.classList.toggle("active", index === privacyTab);
    button.setAttribute("aria-selected", String(index === privacyTab));
    button.addEventListener("click", () => {
      privacyTab = index;
      renderPrivacyTabs();
      renderPrivacy();
    });
    host.appendChild(button);
  });
}

function renderPrivacy() {
  const host = $("privacy-groups");
  host.replaceChildren();
  if (!privacy) return;
  if ($("privacy-tabs").childElementCount === 0) renderPrivacyTabs();

  for (const [index, group] of PRIVACY_GROUPS.entries()) {
    if (index !== privacyTab) continue;
    const block = document.createElement("div");
    block.className = "privacy-group";

    const card = document.createElement("div");
    card.className = "settings-card";
    for (const rule of group.rules) card.appendChild(privacyRow(rule));
    block.appendChild(card);
    host.appendChild(block);
  }
}

function privacyRow(spec) {
  const current = privacy[spec.key];
  const row = document.createElement("div");
  row.className = "privacy-rule";
  row.dataset.rule = spec.key;

  const label = document.createElement("b");
  label.textContent = spec.label;
  row.appendChild(label);

  if (spec.hint) {
    const hint = document.createElement("small");
    hint.textContent = spec.hint;
    row.appendChild(hint);
  }

  const scopes = document.createElement("div");
  scopes.className = "privacy-scopes";
  scopes.setAttribute("role", "group");
  scopes.setAttribute("aria-label", spec.label);
  for (const scope of spec.scopes ?? DEFAULT_SCOPES) {
    const button = document.createElement("button");
    button.type = "button";
    button.textContent = SCOPE_LABELS[scope];
    button.classList.toggle("active", current.scope === scope);
    button.setAttribute("aria-pressed", String(current.scope === scope));
    button.addEventListener("click", () => {
      privacy[spec.key].scope = scope;
      savePrivacy();
      if (spec.key === "presence") renewPresence();
      if (spec.key === "typing") stopTyping();
      // Core synchronizes the persisted document with the server.
      // Обновляем только этот переключатель. Полная перерисовка списка
      // сбрасывала бы фокус в его начало, и пройти настройки с клавиатуры было
      // бы нельзя: каждый выбор возвращал бы к первому правилу.
      for (const sibling of scopes.querySelectorAll("button")) {
        const chosen = sibling === button;
        sibling.classList.toggle("active", chosen);
        sibling.setAttribute("aria-pressed", String(chosen));
      }
      button.focus();
    });
    scopes.appendChild(button);
  }
  row.appendChild(scopes);

  if (CLIENT_ONLY_RULES.has(spec.key)) {
    const note = document.createElement("p");
    note.className = "privacy-note";
    note.textContent = CLIENT_ONLY_NOTE;
    row.appendChild(note);
  }

  const foot = document.createElement("div");
  foot.className = "privacy-foot";

  const counts = document.createElement("span");
  counts.className = "privacy-counts";
  counts.textContent = exceptionSummary(current);
  foot.appendChild(counts);

  const open = document.createElement("button");
  open.type = "button";
  open.className = "ghost-button";
  open.textContent = tr("Исключения");
  open.addEventListener("click", () => openExceptions(spec));
  foot.appendChild(open);

  row.appendChild(foot);
  return row;
}

/** Освежает только подписи об исключениях — разметку не трогает. */
function updatePrivacyCounts() {
  if (!privacy) return;
  const specs = PRIVACY_GROUPS[privacyTab]?.rules ?? [];
  const rows = document.querySelectorAll("#privacy-groups .privacy-rule");
  rows.forEach((row, index) => {
    const spec = specs[index];
    if (!spec) return;
    const counts = row.querySelector(".privacy-counts");
    if (counts) counts.textContent = exceptionSummary(privacy[spec.key]);
  });
}

function exceptionSummary(rule) {
  const parts = [];
  if (rule.allow.length) parts.push(trTemplate`всегда разрешено: ${rule.allow.length}`);
  if (rule.deny.length) parts.push(trTemplate`никогда: ${rule.deny.length}`);
  return parts.length ? parts.join(" · ") : tr("исключений нет");
}

// --- окно исключений -----------------------------------------------------------

let exceptionsFor = null;

/**
 * Собеседники выбираются из списка, а не вводятся строкой.
 *
 * Ключ устройства — 64 символа шестнадцатеричного текста; правило, набранное
 * руками с опечаткой, молча не сработало бы и выглядело бы как работающее.
 */
function openExceptions(spec) {
  exceptionsFor = spec;
  $("exceptions-title").textContent = spec.label;
  $("exceptions-hint").textContent =
    tr("Запрет сильнее разрешения, а разрешение сильнее выбранного круга.");
  renderExceptions();
  $("exceptions-modal").classList.remove("hidden");
  $("exceptions-close").focus();
}

function renderExceptions() {
  const host = $("exceptions-list");
  host.replaceChildren();
  const rule = privacy[exceptionsFor.key];

  // Показываем всех, о ком вообще знаем, плюс тех, кто уже упомянут в правиле,
  // — иначе снять исключение с удалённого диалога было бы нечем.
  const peers = new Set([...state.conversations.keys(), ...rule.allow, ...rule.deny]);
  if (peers.size === 0) {
    const empty = document.createElement("p");
    empty.className = "exceptions-empty";
    empty.textContent = tr("Пока некого добавить: список появится вместе с диалогами.");
    host.appendChild(empty);
    return;
  }

  for (const peer of peers) {
    const row = document.createElement("div");
    row.className = "exception-row";

    const avatar = document.createElement("span");
    avatar.className = "conversation-avatar";
    applyAvatar(avatar, peer);
    row.appendChild(avatar);

    const copy = document.createElement("div");
    const name = document.createElement("b");
    name.textContent = displayName(peer);
    const address = document.createElement("small");
    address.textContent = short(peer);
    copy.append(name, address);
    row.appendChild(copy);

    const choice = document.createElement("div");
    choice.className = "exception-choice";
    const currently = rule.deny.includes(peer) ? "deny" : rule.allow.includes(peer) ? "allow" : "none";
    for (const [value, caption] of [["allow", tr("Всегда")], ["none", tr("По кругу")], ["deny", tr("Никогда")]]) {
      const button = document.createElement("button");
      button.type = "button";
      button.dataset.choice = value;
      button.textContent = caption;
      button.classList.toggle("active", currently === value);
      button.setAttribute("aria-pressed", String(currently === value));
      button.addEventListener("click", () => {
        setException(rule, peer, value);
        savePrivacy();
        // Обновляем только эту строку. Полная перерисовка сбрасывала бы фокус
        // на первый элемент списка, и пройти исключения с клавиатуры было бы
        // нельзя: каждый выбор возвращал бы в начало.
        for (const sibling of choice.querySelectorAll("button")) {
          const chosen = sibling.dataset.choice === value;
          sibling.classList.toggle("active", chosen);
          sibling.setAttribute("aria-pressed", String(chosen));
        }
        button.focus();
        updatePrivacyCounts();
      });
      choice.appendChild(button);
    }
    row.appendChild(choice);
    host.appendChild(row);
  }
}

function setException(rule, peer, choice) {
  rule.allow = rule.allow.filter((entry) => entry !== peer);
  rule.deny = rule.deny.filter((entry) => entry !== peer);
  if (choice === "allow") rule.allow.push(peer);
  if (choice === "deny") rule.deny.push(peer);
}

$("exceptions-close").addEventListener("click", closeExceptions);
$("exceptions-modal").addEventListener("click", (event) => {
  if (event.target === $("exceptions-modal")) closeExceptions();
});

function closeExceptions() {
  $("exceptions-modal").classList.add("hidden");
  exceptionsFor = null;
}

/**
 * Правила уезжают целиком: экран всё равно держит весь набор.
 *
 * Ядро отвечает на запись тем же документом. Флаг помечает этот ответ как свой,
 * чтобы не перерисовывать по нему открытый экран: перерисовка тут же убивала бы
 * фокус на кнопке, которую человек только что нажал.
 */
let ownEcho = false;

function savePrivacy() {
  ownEcho = true;
  void submit({ type: "privacy_set", privacy });
}

// --- прочее по разделам --------------------------------------------------------

function renderStorage(event) {
  const size = (bytes) => bytes < 1024
    ? `${bytes} B`
    : bytes < 1024 * 1024
      ? `${Math.round(bytes / 1024)} KB`
      : `${(bytes / 1024 / 1024).toFixed(1)} MB`;
  $("storage-report").textContent = trTemplate`База: ${size(event.database_bytes ?? 0)}\n`
    + trTemplate`Переписок: ${event.conversations ?? 0}\n`
    + trTemplate`Сообщений: ${event.messages ?? 0}`;
}

$("storage-refresh").addEventListener("click", () => submit({ type: "storage" }));

$("wipe-conversations").addEventListener("click", () => {
  confirmAction(
    tr("Стереть все переписки?"),
    tr("История всех бесед исчезнет с этого устройства. У собеседников их копии останутся: они нам не принадлежат. Отменить это нечем."),
    () => {
      for (const [, entry] of state.conversations) {
        if (entry.conversation) {
          submit({ type: "delete_conversation", conversation: entry.conversation });
        }
      }
      submit({ type: "storage" });
    },
  );
});

$("data-path").addEventListener("click", () => {
  toast(tr("База лежит в каталоге данных приложения и открывается только паролем этого устройства"));
});

const EMBLEM_LABELS = {
  none: tr("Без значка"), star: tr("Звезда"), moon: tr("Луна"), leaf: tr("Лист"),
  flame: tr("Пламя"), drop: tr("Капля"), bolt: tr("Молния"), heart: tr("Сердце"),
  anchor: tr("Якорь"), crown: tr("Корона"), orbit: tr("Орбита"), shield: tr("Щит"),
};

$("profile-emblem").addEventListener("change", (event) => {
  state.emblem = event.target.value;
  submit({ type: "profile_decor", emblem: state.emblem });
  renderDecor();
});

$("profile-color").addEventListener("change", (event) => {
  state.color = event.target.value;
  submit({ type: "profile_decor", color: state.color });
  renderDecor();
});

function renderDecor() {
  const emblems = $("profile-emblem");
  const colors = $("profile-color");
  if (!emblems.options.length) {
    for (const [key, glyph] of EMBLEMS) {
      emblems.add(new Option(key === "none" ? EMBLEM_LABELS[key] : `${glyph} ${EMBLEM_LABELS[key]}`, key));
    }
    for (const [key, label] of PROFILE_COLORS) {
      colors.add(new Option(label, key));
    }
  }
  emblems.value = EMBLEMS.some(([key]) => key === state.emblem) ? state.emblem : "none";
  colors.value = PROFILE_COLORS.some(([key]) => key === state.color) ? state.color : "none";
  emblems.disabled = colors.disabled = state.decorSupported === false;

  const preview = $("profile-decor-preview");
  const previewColor = profileColor(state.color) || "var(--muted)";
  preview.style.setProperty("--decor-color", previewColor);
  preview.querySelector("span").textContent = "ME";
  preview.querySelector("i").textContent = emblemGlyph(state.emblem);
}

// --- панель владельца сервера ---------------------------------------------------

const ADMIN_LABELS = {
  users: tr("Аккаунтов"),
  devices: tr("Устройств"),
  profiles: tr("Профилей"),
  usernames: tr("Юзернеймов занято"),
  recoveries: tr("Настроено восстановлений"),
  blocked: tr("Заблокировано"),
  queued: tr("В очереди доставки"),
  seenDay: tr("Заходило за сутки"),
};

/** С какого места списка показан текущий разворот. */
let adminOffset = 0;

function renderAdminUsers(report) {
  const host = $("admin-users");
  host.replaceChildren();
  const users = report.users ?? [];
  if (users.length === 0) {
    const empty = document.createElement("p");
    empty.className = "admin-empty";
    empty.textContent = tr("Пока никого.");
    host.appendChild(empty);
  }

  for (const user of users) {
    const row = document.createElement("div");
    row.className = user.blocked ? "admin-user blocked" : "admin-user";

    const copy = document.createElement("div");
    const title = document.createElement("b");
    // Код чата — то, чем владелец узнаёт человека. Ключ личности показываем
    // сокращённо: полностью он нужен разве что для .env, и там его берут из
    // своего профиля.
    title.textContent = user.chatCode ?? tr("без кода");
    const details = document.createElement("small");
    const seen = user.lastSeen ? new Date(user.lastSeen).toLocaleString() : tr("не заходил");
    details.textContent = trTemplate`устройств: ${user.devices} · заходил: ${seen}`
      + (user.hasUsername ? tr(" · юзернейм занят") : "");
    const key = document.createElement("code");
    key.textContent = short(user.identity);
    key.title = user.identity;
    copy.append(title, details, key);

    const action = document.createElement("button");
    action.type = "button";
    action.className = user.blocked ? "ghost-button" : "ghost-button danger";
    action.textContent = user.blocked ? tr("Открыть вход") : tr("Закрыть вход");
    action.addEventListener("click", () => {
      const verb = user.blocked ? "unblock" : "block";
      const detail = user.blocked
        ? tr("Человек снова сможет входить на сервер.")
        : tr("Человек перестанет входить на сервер. Переписки это не касается: она у собеседников на устройствах, и прочитать её нельзя.");
      confirmAction(user.blocked ? tr("Открыть вход?") : tr("Закрыть вход?"), detail,
        () => submit({ type: "admin_action", action: verb, reference: user.identity }));
    });

    row.append(copy, action);
    host.appendChild(row);
  }

  adminOffset = report.offset ?? 0;
  $("admin-users-prev").disabled = adminOffset === 0;
  $("admin-users-next").disabled = !report.more;
}

function renderAdmin(report) {
  const host = $("admin-counts");
  host.replaceChildren();
  for (const [key, value] of Object.entries(report.counts ?? {})) {
    const row = document.createElement("div");
    const label = document.createElement("span");
    label.textContent = ADMIN_LABELS[key] ?? key;
    const count = document.createElement("b");
    count.textContent = String(value);
    row.append(label, count);
    host.appendChild(row);
  }
  const online = document.createElement("div");
  const onlineLabel = document.createElement("span");
  onlineLabel.textContent = tr("Устройств на связи");
  const onlineValue = document.createElement("b");
  onlineValue.textContent = String(report.online ?? 0);
  online.append(onlineLabel, onlineValue);
  host.appendChild(online);

  renderAdminUsers(report);

  if (report.done) {
    $("admin-status").textContent = report.done === "block"
      ? tr("Вход закрыт.") : tr("Вход открыт.");
    $("admin-reference").value = "";
  }
}

let supportOffset = 0;
let supportOpen = null;

/*
  Список писем и одна переписка в одном месте.

  Открытая переписка разворачивается прямо в строке, а не отдельным окном:
  писем тут единицы, и гонять человека по модальным окнам ради двух абзацев —
  это работа, которой можно не быть.
*/
function renderSupport(report) {
  const host = $("support-threads");
  host.replaceChildren();

  const badge = $("support-badge");
  const unread = Number(report.unreadThreads ?? 0);
  badge.textContent = unread > 0 ? String(unread) : "";
  badge.classList.toggle("hidden", unread === 0);

  if (report.thread) {
    supportOpen = report.thread.id;
    host.appendChild(renderSupportThread(report));
    return;
  }

  const threads = report.threads ?? [];
  if (threads.length === 0) {
    const empty = document.createElement("p");
    empty.className = "admin-empty";
    empty.textContent = tr("Писем пока нет.");
    host.appendChild(empty);
  }
  for (const thread of threads) {
    const row = document.createElement("div");
    row.className = "support-thread" + (thread.unread > 0 ? " unread" : "") + (thread.closed ? " closed" : "");

    const copy = document.createElement("div");
    const title = document.createElement("b");
    title.textContent = thread.subject;
    const who = document.createElement("small");
    who.textContent = `${thread.address} · ${new Date(thread.updatedAt).toLocaleString()}`
      + (thread.closed ? tr(" · закрыта") : "");
    copy.append(title, who);

    const open = document.createElement("button");
    open.type = "button";
    open.className = "ghost-button";
    open.textContent = tr("Открыть");
    open.addEventListener("click", () => submit({ type: "support_get", thread: thread.id }));

    row.append(copy, open);
    host.appendChild(row);
  }

  supportOffset = report.offset ?? 0;
  $("support-prev").disabled = supportOffset === 0;
  $("support-next").disabled = !report.more;
}

function renderSupportThread(report) {
  const wrap = document.createElement("div");
  wrap.className = "support-open";

  const head = document.createElement("div");
  head.className = "support-open-head";
  const title = document.createElement("b");
  title.textContent = report.thread.subject;
  const who = document.createElement("small");
  who.textContent = report.thread.address;
  const back = document.createElement("button");
  back.type = "button";
  back.className = "ghost-button";
  back.textContent = tr("К списку");
  back.addEventListener("click", () => {
    supportOpen = null;
    submit({ type: "support_get", offset: supportOffset });
  });
  head.append(title, who, back);
  wrap.appendChild(head);

  for (const message of report.messages ?? []) {
    const item = document.createElement("div");
    item.className = "support-msg in";
    const when = document.createElement("small");
    when.textContent = new Date(message.createdAt).toLocaleString();
    const body = document.createElement("p");
    // textContent, а не innerHTML: письмо пишет посторонний, и разметка из
    // него в нашем окне — это чужой текст, притворяющийся нашим.
    body.textContent = message.body;
    item.append(when, body);
    wrap.appendChild(item);
  }

  // Отвечать отсюда нельзя, и обещать этого не будем: сервер письма только
  // принимает. Копия каждого лежит в почтовом ящике владельца — оттуда и
  // отвечают обычным «ответить» в почтовом клиенте.
  const note = document.createElement("p");
  note.className = "admin-empty";
  note.textContent = trTemplate`Отвечать — из своего почтового ящика: копия письма от ${report.thread.address} лежит там.`;
  wrap.appendChild(note);

  const actions = document.createElement("div");
  actions.className = "setting-actions";
  const close = document.createElement("button");
  close.type = "button";
  close.className = "ghost-button";
  close.textContent = report.thread.closed ? tr("Открыть заново") : tr("Пометить решённым");
  close.addEventListener("click", () =>
    submit({ type: "support_mark", thread: report.thread.id, closed: !report.thread.closed }));
  actions.appendChild(close);
  wrap.appendChild(actions);

  return wrap;
}

$("support-refresh").addEventListener("click", () => {
  $("support-status").textContent = "";
  submit(supportOpen ? { type: "support_get", thread: supportOpen } : { type: "support_get", offset: supportOffset });
});
$("support-prev").addEventListener("click", () => {
  supportOffset = Math.max(0, supportOffset - 40);
  submit({ type: "support_get", offset: supportOffset });
});
$("support-next").addEventListener("click", () => {
  supportOffset += 40;
  submit({ type: "support_get", offset: supportOffset });
});

$("admin-users-prev").addEventListener("click", () => {
  submit({ type: "admin_get", offset: Math.max(0, adminOffset - 40) });
});
$("admin-users-next").addEventListener("click", () => {
  submit({ type: "admin_get", offset: adminOffset + 40 });
});

// Выбор значка и цвета рисуется сразу: ждать ответа сервера, чтобы показать
// список из двенадцати картинок, незачем.
renderDecor();
syncWindowTitle();

let scaleResizeTimer;
window.addEventListener("resize", () => {
  clearTimeout(scaleResizeTimer);
  scaleResizeTimer = setTimeout(() => {
    if (preferences.autoScale) applyPreferences();
  }, 120);
});

for (const [id, command] of [["window-minimize", "window_minimize"],
                            ["window-maximize", "window_toggle_maximize"],
                            ["window-close", "window_close"]]) {
  $(id).addEventListener("click", () => windowCommand(command));
}

// Явный drag нужен WebView2: после интерактивных элементов одного
// data-tauri-drag-region недостаточно для стабильного удержания.
document.querySelector(".titlebar").addEventListener("mousedown", (event) => {
  if (event.button === 0 && !event.target.closest(".titlebar-actions")) {
    windowCommand("window_drag");
  }
});

function compareVersions(left, right) {
  const a = String(left).split(".").map(Number);
  const b = String(right).split(".").map(Number);
  for (let i = 0; i < Math.max(a.length, b.length); i += 1) {
    const delta = (a[i] || 0) - (b[i] || 0);
    if (delta) return delta;
  }
  return 0;
}

/*
  Проверка обновлений.

  Обновление предлагается только по подписанному манифесту. Сервер может
  назвать любую версию и любую ссылку — но подписать их нечем: ключ живёт
  офлайн и на сервере его нет. Не сошлась подпись — говорим прямо и ничего не
  предлагаем: молча вести человека за неподтверждённой сборкой хуже, чем не
  обновиться, потому что подменённый клиент обесценивает и шифрование, и
  замок, и всё остальное разом.
*/
const updater = createUpdater({
  invoke, version: () => invoke("app_version"), isOnion: () => preferences.transport === "onion",
  prepareTor: ensureOnionize, status: $("update-status"), button: $("update-download"), notify: toast, tr,
});
$("update-check").addEventListener("click", () => updater.check(true));
setTimeout(() => updater.check(false), 1800);
setInterval(() => updater.check(false), 60000);
window.addEventListener("focus", () => updater.check(false));
window.addEventListener("online", () => { void connectSelectedRoute({ disconnect: true }); });
window.addEventListener("offline", () => {
  ++connectionGeneration;
  setConnection("offline", tr("переподключаемся…"));
  void submit({ type: "disconnect" });
});


// Края тянутся системной рамкой: она у окна осталась, даже когда перестала
// рисоваться. Свои полоски поверх неё только перехватывали бы нажатия.

// Перетаскивание за полосу: своей рамки у окна нет, а системная его больше не
// двигает. Кнопки исключены — по ним нажимают, а не тянут.
document.querySelector(".titlebar")?.addEventListener("mousedown", (event) => {
  if (event.button !== 0 || event.target.closest(".window-button")) return;
  windowCommand("window_drag");
});

$("profile-identity").addEventListener("click", () => {
  if (state.identity) copyText(state.identity, tr("Ключ личности скопирован"));
});

/**
 * Создание группы или канала.
 *
 * Разница между ними одна: в канале пишет только владелец. Криптографически это
 * одна и та же группа MLS — сервер о ней не знает ничего, включая сам факт её
 * существования.
 */
$("new-group").addEventListener("click", () => {
  const modal = document.createElement("div");
  modal.className = "modal";
  modal.innerHTML = trTemplate`<div class="modal-card"><div class="modal-header"><h2>Новая группа</h2></div>`
    + `<div class="group-form">`
    + trTemplate`<input data-title type="text" placeholder="Название" maxlength="60" />`
    + `<div class="kinds">`
    + trTemplate`<button type="button" data-kind="chat" class="active"><b>Группа</b><small>пишут все участники</small></button>`
    + trTemplate`<button type="button" data-kind="channel"><b>Канал</b><small>пишет только владелец</small></button>`
    + `</div>`
    + trTemplate`<input data-members type="text" placeholder="Кого позвать: OBS-код или адрес" />`
    + `</div>`
    + trTemplate`<p class="modal-copy">Состав знает только ваше устройство и устройства участников. Серверу группа не видна: он по-прежнему возит конверты между устройствами.</p>`
    + `<div class="setting-actions peer-actions">`
    + trTemplate`<button class="ghost-button" data-no>Отмена</button>`
    + trTemplate`<button class="ghost-button" data-yes>Создать</button></div></div>`;

  let kind = "chat";
  for (const button of modal.querySelectorAll("[data-kind]")) {
    button.addEventListener("click", () => {
      kind = button.dataset.kind;
      for (const other of modal.querySelectorAll("[data-kind]")) {
        other.classList.toggle("active", other === button);
      }
    });
  }

  const close = () => modal.remove();
  modal.querySelector("[data-no]").addEventListener("click", close);
  modal.querySelector("[data-yes]").addEventListener("click", () => {
    const title = modal.querySelector("[data-title]").value.trim();
    if (!title) return modal.querySelector("[data-title]").focus();
    const invite = modal.querySelector("[data-members]").value.trim();
    close();
    submit({ type: "group_create", title, kind, members: [] });
    // Приглашение уходит вторым шагом: сначала надо узнать адрес устройства.
    if (invite) state.pendingInviteAfterCreate = invite;
  });
  document.body.appendChild(modal);
  modal.querySelector("[data-title]").focus();
});

/** Зовёт человека в группу по коду чата или адресу устройства. */
function inviteToGroup(group, query) {
  const raw = query.trim();
  if (/^[0-9a-f]{64}$/i.test(raw)) {
    submit({ type: "group_invite", group, members: [raw.toLowerCase()] });
    return;
  }
  state.pendingGroupInvite = { group, query: raw };
  submit({ type: "profile_get", query: raw.toUpperCase() });
}

$("invite-to-group").addEventListener("click", () => {
  const group = currentGroup();
  if (!group) return;
  const modal = document.createElement("div");
  modal.className = "modal";
  modal.innerHTML = `<div class="modal-card"><div class="modal-header"><h2 data-group-title></h2></div>`
    + trTemplate`<div class="group-form"><input data-query type="text" placeholder="OBS-код или адрес устройства" /></div>`
    + trTemplate`<p class="modal-copy">Приглашённый получит ключи группы и сможет читать то, что будет написано дальше. Прежние сообщения ему не откроются.</p>`
    + trTemplate`<div class="setting-actions peer-actions"><button class="ghost-button" data-no>Отмена</button>`
    + trTemplate`<button class="ghost-button" data-yes>Позвать</button></div></div>`;
  modal.querySelector("[data-group-title]").textContent = trTemplate`Позвать в «${group.title}»`;
  const close = () => modal.remove();
  modal.querySelector("[data-no]").addEventListener("click", close);
  modal.querySelector("[data-yes]").addEventListener("click", () => {
    const query = modal.querySelector("[data-query]").value.trim();
    if (!query) return;
    close();
    inviteToGroup(groupIdOf(state.current), query);
  });
  document.body.appendChild(modal);
  modal.querySelector("[data-query]").focus();
});

$("leave-group").addEventListener("click", () => {
  const group = currentGroup();
  if (!group) return;
  confirmAction(
    tr("Забыть группу?"),
    tr("Группа и её переписка исчезнут с этого устройства. Остальные участники ничего не заметят: сказать им об уходе нечем."),
    () => submit({ type: "group_forget", group: groupIdOf(state.current) }),
  );
});

$("admin-refresh").addEventListener("click", () => {
  submit({ type: "admin_get", offset: adminOffset });
  submit({ type: "support_get", offset: 0 });
});
for (const [id, action] of [["admin-block", "block"], ["admin-unblock", "unblock"]]) {
  $(id).addEventListener("click", () => {
    const reference = $("admin-reference").value.trim();
    if (!reference) {
      $("admin-status").textContent = tr("Укажите код чата, адрес устройства или ключ личности.");
      return;
    }
    submit({ type: "admin_action", action, reference });
  });
}

// --- подтверждение контакта по коду --------------------------------------------

/** `@имя` уходит в поиск, всё остальное — прежним путём, по коду или адресу. */
function showSearchResult(node) {
  const host = $("search-result");
  host.replaceChildren(node);
  host.classList.remove("hidden");
}

function hideSearchResult() {
  $("search-result").classList.add("hidden");
  $("search-result").replaceChildren();
}

function completePinnedAction(action) {
  if (action.kind === "group_invite") {
    submit({ type: "group_invite", group: action.group, members: [action.device] });
    hideSearchResult();
    toast(trTemplate`@${action.query} приглашён`);
    return;
  }
  if (!state.conversations.has(action.device)) {
    state.conversations.set(action.device, { conversation: null, unread: 0 });
  }
  submit({ type: "directory_set", device: action.device, standing: "approved" });
  hideSearchResult();
  $("omni").value = "";
  selectConversation(action.device);
}

function renderSearchHit(event) {
  const card = document.createElement("div");

  const found = document.createElement("div");
  found.className = "found";
  const avatar = document.createElement("span");
  avatar.className = "conversation-avatar";
  if (event.avatar_base64 && event.avatar_mime) {
    avatar.style.backgroundImage = `url(data:${event.avatar_mime};base64,${event.avatar_base64})`;
    avatar.style.backgroundSize = "cover";
    avatar.textContent = "";
  } else {
    avatar.textContent = initials(event.device);
  }
  const copy = document.createElement("div");
  const name = document.createElement("b");
  name.textContent = displayName(event.device);
  name.title = tr("Локальное имя контакта");
  name.addEventListener("click", () => editDisplayName(event.device, false));
  const handle = document.createElement("small");
  handle.textContent = event.chat_code || event.query || short(event.device);
  copy.append(name, handle);
  found.append(avatar, copy);
  card.appendChild(found);

  /*
    Ключ под этим именем сменился.

    Показывается до кнопки и вместо неё: пока человек не решил, переписка не
    начинается. Смена бывает законной — переставил систему, сменил телефон, —
    поэтому это вопрос, а не отказ. Но и не мелкая пометка сбоку: подмена ключа
    сервером выглядит ровно так же, и отличить одно от другого может только тот,
    кто знает этого человека.
  */
  const changed = event.pin === "changed";
  if (changed) {
    const alarm = document.createElement("p");
    alarm.className = "warning-strip";
    alarm.textContent = tr("У этого имени другой ключ устройства, чем прежде.")
      + tr(" Так бывает, когда человек переставил систему или сменил телефон —")
      + tr(" и так же выглядит подмена. Спросите его любым другим способом,")
      + tr(" прежде чем продолжать.");
    card.appendChild(alarm);
  }

  const actions = document.createElement("div");
  actions.className = "setting-actions";
  const start = document.createElement("button");
  start.type = "button";
  start.className = "ghost-button";
  start.textContent = changed ? tr("Это правда он — продолжить") : tr("Отправить запрос");
  start.addEventListener("click", () => {
    const action = {
      kind: event.after_pin?.kind ?? "chat",
      group: event.after_pin?.group,
      query: event.query,
      device: event.device,
    };
    if (changed) {
      if (state.pendingPinAction) return;
      state.pendingPinAction = action;
      start.disabled = true;
      start.textContent = tr("Сохраняем новый ключ…");
      submit({ type: "pin_accept", name: event.query, device: event.device });
      return;
    }
    completePinnedAction(action);
  });
  const dismiss = document.createElement("button");
  dismiss.type = "button";
  dismiss.className = "ghost-button";
  dismiss.textContent = tr("Скрыть");
  dismiss.addEventListener("click", hideSearchResult);
  actions.append(start, dismiss);
  card.appendChild(actions);

  showSearchResult(card);
}

// --- книга отношений ------------------------------------------------------------

/** Кто нам кто. Приходит из ядра, лежит в запечатанной базе. */

function standingOf(device) {
  return directory.get(device)?.standing ?? null;
}

function renderDirectory() {
  const list = $("requests");
  list.replaceChildren();
  const pending = [...directory.entries()].filter(([, entry]) => entry.standing === "pending");

  const badge = $("requests-count");
  badge.textContent = String(pending.length);
  badge.classList.toggle("zero", pending.length === 0);

  if (pending.length === 0) {
    const empty = document.createElement("li");
    empty.className = "empty-list";
    empty.textContent = tr("Запросов нет");
    list.appendChild(empty);
    return;
  }

  for (const [device, entry] of pending) {
    list.appendChild(requestCard(device, entry));
  }
}

function requestCard(device, entry) {
  const card = document.createElement("li");
  card.className = "request-card";

  const found = document.createElement("div");
  found.className = "found";
  const avatar = document.createElement("span");
  avatar.className = "conversation-avatar";
  applyAvatar(avatar, device);
  const copy = document.createElement("div");
  const name = document.createElement("b");
  name.textContent = entry.display_name || displayName(device);
  const handle = document.createElement("small");
  handle.textContent = short(device);
  copy.append(name, handle);
  found.append(avatar, copy);
  card.appendChild(found);

  if (entry.origin) {
    const origin = document.createElement("p");
    origin.className = "origin";
    origin.textContent = entry.origin;
    card.appendChild(origin);
  }

  const actions = document.createElement("div");
  actions.className = "setting-actions";
  for (const [caption, standing, danger] of [
    [tr("Принять"), "approved", false],
    [tr("Отклонить"), null, false],
    [tr("Заблокировать"), "blocked", true],
  ]) {
    const button = document.createElement("button");
    button.type = "button";
    button.className = danger ? "ghost-button danger" : "ghost-button";
    button.textContent = caption;
    button.addEventListener("click", () => {
      if (standing === null) submit({ type: "directory_forget", device });
      else submit({ type: "directory_set", device, standing });
      if (standing === "approved") selectConversation(device);
    });
    actions.appendChild(button);
  }
  card.appendChild(actions);
  return card;
}

/** Переключает раздел списка. */
$("desk-calls").onclick = () => openTab("calls");
$("desk-chats").onclick = () => openTab("chats");

function openTab(list) {
  const calls = list === "calls";
  clearBulkSelection();
  $("desk-calls").setAttribute("aria-pressed", String(calls));
  $("desk-chats").setAttribute("aria-pressed", String(!calls));
  $("section-tabs").classList.toggle("hidden", calls);
  renderConversations();
  const order = ["chats", "requests"];
  const active = document.querySelector("#section-tabs button.active")?.dataset.list ?? "chats";
  const sidebar = document.querySelector("#screen-main .sidebar");
  if (sidebar && active !== list) {
    sidebar.dataset.paneDirection = order.indexOf(list) > order.indexOf(active) ? "next" : "prev";
  }
  for (const other of document.querySelectorAll("#section-tabs button[data-list]")) {
    const chosen = other.dataset.list === list;
    other.classList.toggle("active", chosen);
    other.setAttribute("aria-selected", String(chosen));
  }
  $("conversations").classList.toggle("hidden", list === "requests");
  $("requests").classList.toggle("hidden", list !== "requests");
}

for (const tab of document.querySelectorAll("#section-tabs button[data-list]")) {
  tab.addEventListener("click", () => openTab(tab.dataset.list));
}

// --- перенос аккаунта -----------------------------------------------------------

/*
  Файл переноса — это ключи и вся история под отдельным паролем. Ядро отдаёт
  его строкой, окно только сохраняет: путь выбирает человек, а не библиотека.
*/
$("export-account").addEventListener("click", () => {
  const password = $("export-password").value;
  const unlock = $("export-unlock").value;
  if (password.length < 8) {
    toast(tr("Пароль файла — от восьми знаков"));
    return;
  }
  /*
    Пароль устройства спрашивается здесь, а не в ядре «на всякий случай».

    База уже открыта — значит, для экспорта всего аккаунта достаточно чужих
    рук на разблокированной машине, а окно настроек в трёх кликах от рабочего
    стола. Подтверждение паролем — единственное, что между этим стоит; проверяет
    его ядро, здесь только поле.
  */
  if (unlock.length === 0) {
    toast(tr("Введите пароль этого устройства"));
    return;
  }
  confirmAction(
    tr("Сохранить файл со всем аккаунтом?"),
    tr("В файл попадут ключи личности и устройства и вся переписка. Кто получит файл")
    + tr(" и пароль к нему, сможет читать вашу переписку и писать от вашего имени."),
    async () => {
      $("export-status").textContent = tr("Собираем файл…");
      await submit({ type: "account_export", password, unlock });
      $("export-unlock").value = "";
    },
  );
});

$("import-account").addEventListener("click", () => {
  if ($("import-password").value.length < 8) {
    toast(tr("Введите пароль файла переноса"));
    return;
  }
  $("import-file").click();
});

$("import-file").addEventListener("change", async () => {
  const file = $("import-file").files?.[0];
  $("import-file").value = "";
  if (!file) return;
  const password = $("import-password").value;
  $("import-password").value = "";
  let contents;
  try {
    contents = (await file.text()).trim();
  } catch {
    toast(tr("Не удалось прочитать файл"));
    return;
  }
  confirmAction(tr("Перенести аккаунт сюда?"),
    tr("Ключи и история из файла лягут в эту базу. Со старого устройства после этого писать нельзя: состояние шифрования у копий разойдётся."),
    () => submit({ type: "account_import", password, data: contents }));
});

/** Число со словом в нужном падеже: «1 подписчик», «2 подписчика», «5 подписчиков». */
function plural(count, one, few, many) {
  const tail = count % 100;
  const last = count % 10;
  if (tail > 10 && tail < 20) return `${count} ${many}`;
  if (last === 1) return `${count} ${one}`;
  if (last >= 2 && last <= 4) return `${count} ${few}`;
  return `${count} ${many}`;
}

function escapeHtml(raw) {
  return String(raw).replace(/[&<>"']/g, (ch) => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;",
  })[ch]);
}

// --- проверка правил на входящем ------------------------------------------------

/**
 * Решает по тому же порядку, что и ядро: запрет, разрешение, круг.
 *
 * Логика повторяет `Rule::permits` из `privacy.rs`. Дублирование осознанное:
 * ядро не разбирает формат содержимого — для него тело сообщения непрозрачно, —
 * а тип вложения виден только здесь. Порядок проверок обязан совпадать, поэтому
 * он вынесен в одну функцию, а не размазан по местам применения.
 */
function permits(ruleName, peer) {
  const rule = privacy?.[ruleName];
  // Правила ещё не пришли из ядра — не мешаем показывать переписку.
  if (!rule || !peer) return !["presence", "last_seen", "typing", "read_receipts", "voice_recording_hint"].includes(ruleName);
  if (rule.deny.includes(peer)) return false;
  if (rule.allow.includes(peer)) return true;

  const standing = standingOf(peer);
  switch (rule.scope) {
    case "everyone": return true;
    case "approved": return standing === "contact" || standing === "approved";
    case "contacts": return standing === "contact";
    default: return false;
  }
}

/** Какое правило отвечает за этот тип содержимого. */
const CONTENT_RULE = { image: "media", voice: "voice", file: "files" };

const CONTENT_LABEL = { image: tr("Фото"), voice: tr("Голосовое сообщение"), file: tr("Файл") };

/**
 * Заглушка вместо скрытого вложения.
 *
 * Именно заглушка, а не тишина: молча выброшенное вложение выглядело бы как
 * потерянное сообщение, и человек не понял бы, что сработала его же настройка.
 * Показать можно — решение остаётся за получателем.
 */
function blockedAttachment(content, rebuild) {
  const wrap = document.createElement("div");
  wrap.className = "blocked-attachment";

  const title = document.createElement("b");
  title.textContent = trTemplate`${CONTENT_LABEL[content.type] ?? tr("Вложение")} скрыто`;

  const why = document.createElement("small");
  why.textContent = tr("По вашим правилам приватности от этого собеседника такие вложения не показываются.");

  const show = document.createElement("button");
  show.type = "button";
  show.className = "ghost-button";
  show.textContent = tr("Показать");
  show.addEventListener("click", rebuild);

  wrap.append(title, why, show);
  return wrap;
}

// --- приглашения -----------------------------------------------------------------

/** Политика и выпущенные ссылки. Приходят из ядра. */
let access = null;

$("invite-create").addEventListener("click", () => {
  const label = $("invite-label").value.trim();
  submit({
    type: "pass_invite",
    label: label || null,
    one_time: $("invite-once").checked,
    ttl_sec: Number($("invite-ttl").value),
  });
  $("invite-label").value = "";
});

function renderInvites() {
  const host = $("invite-list");
  host.replaceChildren();
  const invites = access?.invites ?? [];

  if (invites.length === 0) {
    const empty = document.createElement("p");
    empty.className = "invite-empty";
    empty.textContent = tr("Пока ни одной.");
    host.appendChild(empty);
    return;
  }

  for (const invite of invites) {
    const row = document.createElement("div");
    row.className = "invite-row";

    const copy = document.createElement("div");
    const title = document.createElement("b");
    title.textContent = invite.label || tr("Без заметки");
    const terms = document.createElement("small");
    terms.textContent = [
      invite.one_time ? tr("одноразовая") : tr("многоразовая"),
      invite.ttl_sec === 0 ? tr("бессрочно") : trTemplate`на ${humanTtl(invite.ttl_sec)}`,
    ].join(" · ");
    const link = document.createElement("code");
    link.textContent = `valanium://invite/${invite.pass}`;
    copy.append(title, terms, link);
    row.appendChild(copy);

    const actions = document.createElement("div");
    actions.className = "invite-actions";

    const copyButton = document.createElement("button");
    copyButton.type = "button";
    copyButton.className = "ghost-button";
    copyButton.textContent = tr("Скопировать");
    copyButton.addEventListener("click", () =>
      copyText(`valanium://invite/${invite.pass}`, tr("Ссылка скопирована")));

    const revoke = document.createElement("button");
    revoke.type = "button";
    revoke.className = "ghost-button danger";
    revoke.textContent = tr("Отозвать");
    revoke.addEventListener("click", () => submit({ type: "pass_revoke", hash: invite.hash }));

    actions.append(copyButton, revoke);
    row.appendChild(actions);
    host.appendChild(row);
  }
}

function humanTtl(seconds) {
  if (seconds >= 604800) return trTemplate`${Math.round(seconds / 604800)} нед.`;
  if (seconds >= 86400) return trTemplate`${Math.round(seconds / 86400)} дн.`;
  if (seconds >= 3600) return trTemplate`${Math.round(seconds / 3600)} ч.`;
  return trTemplate`${Math.round(seconds / 60)} мин.`;
}

// --- профиль собеседника ---------------------------------------------------------

let peerCard = null;

$("peer-open").addEventListener("click", () => {
  if (state.current) openPeerCard(state.current);
});

function openPeerCard(device) {
  peerCard = device;
  paintPeerCard(device);
  $("contact-more").open = isGroupKey(device);
  $("contact-feedback").textContent = "";
  $("peer-modal").showModal();
  $("peer-modal").scrollTop = 0;
}

function paintPeerCard(device) {
  const profile = profileFor(device);
  const standing = directory.get(device)?.standing;
  const group = state.groups.get(groupIdOf(device));
  const blocked = standing === "blocked";
  const avatar = $("peer-modal-avatar");
  for (const id of ["peer-rename","contact-identifiers","contact-actions","peer-block","peer-repair","peer-delete"]) {
    $(id).hidden = Boolean(group);
  }
  $("peer-clear").disabled = !conversationOf(device);
  if (group) {
    $("peer-modal-name").textContent = group.title || tr("Без названия");
    $("peer-modal-standing").textContent = tr(group.kind === "channel" ? "Канал" : "Группа");
    avatar.style.backgroundImage = avatarGradient(device);
    avatar.textContent = group.kind === "channel" ? "◈" : "◇";
    return;
  }
  const name = displayName(device);
  $("peer-modal-name").textContent = name === profile?.chat_code ? tr("Профиль") : name;
  applyAvatar(avatar, device);
  $("peer-modal-standing").textContent = STANDING_LABELS[standing] ?? tr("Не в контактах");
  $("peer-modal-code").hidden = !profile?.chat_code;
  $("peer-modal-code").querySelector("b").textContent = profile?.chat_code || "";
  $("peer-modal-device").querySelector("b").textContent = short(device);
  $("peer-verify").disabled = !conversationOf(device);
  $("peer-contact").hidden = blocked;
  $("peer-contact").querySelector("span").textContent = tr(standing === "contact" ? "Убрать из контактов" : "В контакты");
  $("peer-contact").classList.toggle("in-contacts", standing === "contact");
  $("peer-block").querySelector("span").textContent = tr(blocked ? "Разблокировать" : "Заблокировать");
  $("peer-delete").disabled = !conversationOf(device);
}

const STANDING_LABELS = {
  contact: tr("В контактах"),
  approved: tr("Запрос принят"),
  pending: tr("Ждёт вашего решения"),
  blocked: tr("Заблокирован"),
};

$("peer-modal-close").addEventListener("click", closePeerCard);
$("peer-modal").addEventListener("close", () => {
  if (!$("peer-modal").open) peerCard = null;
});
function closePeerCard() {
  $("peer-modal").close();
}
$("peer-rename").onclick = () => {
  const device = peerCard;
  closePeerCard();
  if (device) editDisplayName(device, false);
};
async function copyPeerValue(value, label) {
  const device = peerCard;
  if (!device || !value) return;
  try {
    await navigator.clipboard.writeText(value);
  } catch {
    label = tr("Не удалось скопировать");
  }
  if (device !== peerCard) return;
  $("contact-feedback").textContent = label;
  clearTimeout(copyPeerValue.timer);
  copyPeerValue.timer = setTimeout(() => { $("contact-feedback").textContent = ""; }, 2000);
}
$("peer-modal-code").onclick = () => copyPeerValue(profileFor(peerCard)?.chat_code, tr("Код скопирован"));
$("peer-modal-device").onclick = () => copyPeerValue(peerCard, tr("Адрес устройства скопирован"));

$("peer-contact").addEventListener("click", () => {
  if (!peerCard) return;
  const current = directory.get(peerCard)?.standing;
  submit({ type: "directory_set", device: peerCard, standing: current === "contact" ? "approved" : "contact" });
  closePeerCard();
});

$("peer-verify").addEventListener("click", () => {
  if (peerCard) submit({ type: "verify", peer_device: peerCard });
  closePeerCard();
});

$("peer-block").addEventListener("click", () => {
  if (!peerCard) return;
  const device = peerCard;
  closePeerCard();
  if (directory.get(device)?.standing === "blocked") {
    submit({ type: "directory_set", device, standing: "approved" });
    return;
  }
  confirmAction(tr("Заблокировать?"), tr("Его сообщения перестанут приходить и не будут сохраняться."),
    () => submit({ type: "directory_set", device, standing: "blocked" }));
});

$("peer-repair").addEventListener("click", () => {
  const recipient_device = peerCard;
  closePeerCard();
  if (!recipient_device) return;
  confirmAction(tr("Восстановить доставку?"), tr("Будет создан новый защищённый канал с тем же собеседником. Аккаунт и история сохранятся. Непрочитанные старые сообщения может потребоваться отправить повторно."),
    () => submit({type:"repair_channel", recipient_device}));
});

$("peer-clear").addEventListener("click", () => {
  const conversation = conversationOf(peerCard);
  closePeerCard();
  if (!conversation) return;
  confirmAction(tr("Очистить переписку?"), tr("Сообщения исчезнут с этого устройства. У собеседника они останутся."),
    () => submit({ type: "clear_conversation", conversation }));
});

$("peer-delete").addEventListener("click", () => {
  const device = peerCard;
  const conversation = conversationOf(device);
  closePeerCard();
  if (!conversation) return;
  confirmAction(tr("Удалить чат?"), tr("Переписка и сама беседа исчезнут с этого устройства. Чтобы написать снова, диалог придётся завести заново."),
    () => submit({ type: "delete_conversation", conversation }));
});

/**
 * Подтверждение своим окном, а не системным.
 *
 * `confirm()` в WebView2 выглядит чужеродно и не подчиняется ни теме, ни
 * настройкам оформления — а спрашивают им как раз о необратимом.
 */
function confirmAction(title, detail, onYes) {
  const modal = document.createElement("div");
  modal.className = "modal action-confirm";
  modal.setAttribute("role", "alertdialog");
  modal.setAttribute("aria-label", title);
  modal.innerHTML = `<div class="modal-card"><div class="modal-header"><h2></h2></div>`
    + `<p class="modal-copy"></p><div class="setting-actions peer-actions">`
    + trTemplate`<button class="ghost-button" data-no>Отмена</button>`
    + trTemplate`<button class="ghost-button danger" data-yes>Да</button></div></div>`;
  modal.querySelector("h2").textContent = title;
  modal.querySelector(".modal-copy").textContent = detail;
  modal.addEventListener("keydown", event => {
    if (event.key === "Escape") {
      event.stopPropagation();
      modal.remove();
    }
  });
  modal.querySelector("[data-no]").addEventListener("click", () => modal.remove());
  modal.querySelector("[data-yes]").addEventListener("click", () => {
    modal.remove();
    onYes();
  });
  modal.addEventListener("click", (event) => {
    if (event.target === modal) modal.remove();
  });
  document.body.appendChild(modal);
  modal.querySelector("[data-no]").focus();
}

function showRouteMigrationNotice() {
  const modal = document.createElement("div");
  modal.className = "modal";
  modal.innerHTML = trTemplate`<div class="modal-card"><div class="modal-header"><h2>Маршрут изменён</h2></div>
    <p class="modal-copy">Подключение переведено на Tor. Доступны только Tor и Auto; изменить выбор можно в настройках подключения.</p>
    <div class="setting-actions peer-actions"><button class="ghost-button" type="button">Понятно</button></div></div>`;
  modal.querySelector("button").addEventListener("click", () => modal.remove());
  document.body.appendChild(modal);
  modal.querySelector("button").focus();
}


// --- эмодзи ------------------------------------------------------------------

/*
  Набор свой и небольшой.

  Полный Unicode тянуть незачем: он весит мегабайты, требует таблиц имён для
  поиска и всё равно рисуется системным шрифтом. Здесь то, чем пользуются
  каждый день, разложенное по смыслу, — а редкий знак человек вставит через
  системную панель по Win+точка, которая никуда не делась.
*/
const EMOJI_CATEGORIES = [
  ["😀", tr("Лица"), "😀 😃 😄 😁 😆 😅 😂 🤣 🥲 😊 😇 🙂 🙃 😉 😌 😍 🥰 😘 😗 😙 😚 😋 😛 😝 😜 🤪 🤨 🧐 🤓 😎 🥸 🤩 🥳 🙂‍↕️ 😏 😒 🙂‍↔️ 😞 😔 😟 😕 🙁 ☹️ 😣 😖 😫 😩 🥺 😢 😭 😮‍💨 😤 😠 😡 🤬 🤯 😳 🥵 🥶 😱 😨 😰 😥 😓 🤗 🤔 🫣 🤭 🫢 🫡 🤫 🫠 🤥 😶 🫥 😐 🫤 😑 🫨 😬 🙄 😯 😦 😧 😮 😲 🥱 😴 🤤 😪 😵 😵‍💫 🤐 🥴 🤢 🤮 🤧 😷 🤒 🤕 🤑 🤠 😈 👿 👹 👺 🤡 💩 👻 💀 ☠️ 👽 👾 🤖 🎃"],
  ["👋", tr("Люди и жесты"), "👋 🤚 🖐️ ✋ 🖖 🫱 🫲 🫳 🫴 🫷 🫸 👌 🤌 🤏 ✌️ 🤞 🫰 🤟 🤘 🤙 👈 👉 👆 🖕 👇 ☝️ 🫵 👍 👎 ✊ 👊 🤛 🤜 👏 🙌 🫶 👐 🤲 🤝 🙏 ✍️ 💅 🤳 💪 🦾 🦿 🦵 🦶 👂 🦻 👃 🧠 🫀 🫁 🦷 🦴 👀 👁️ 👅 👄 🫦 👶 🧒 👦 👧 🧑 👱 👨 🧔 👩 🧓 👴 👵 🙍 🙎 🙅 🙆 💁 🙋 🧏 🙇 🤦 🤷 👮 👷 💂 🕵️ 👩‍⚕️ 👩‍🌾 👩‍🍳 👩‍🎓 👩‍🎤 👩‍🏫 👩‍🏭 👩‍💻 👩‍💼 👩‍🔧 👩‍🔬 👩‍🎨 👩‍🚒 👩‍✈️ 👩‍🚀 👩‍⚖️ 🦸 🦹 🧙 🧚 🧛 🧜 🧝 🧞 🧟 🧌 💆 💇 🚶 🧍 🧎 🏃 💃 🕺 🕴️ 👯 🧖 🧗 🤺 🏇 ⛷️ 🏂 🏌️ 🏄 🚣 🏊 ⛹️ 🏋️ 🚴 🚵 🤸 🤼 🤽 🤾 🤹 🧘 🛀 🛌"],
  ["🐻", tr("Животные и природа"), "🐵 🐒 🦍 🦧 🐶 🐕 🦮 🐕‍🦺 🐩 🐺 🦊 🦝 🐱 🐈 🐈‍⬛ 🦁 🐯 🐅 🐆 🐴 🫎 🫏 🐎 🦄 🦓 🦌 🦬 🐮 🐂 🐃 🐄 🐷 🐖 🐗 🐽 🐏 🐑 🐐 🐪 🐫 🦙 🦒 🐘 🦣 🦏 🦛 🐭 🐁 🐀 🐹 🐰 🐇 🐿️ 🦫 🦔 🦇 🐻 🐻‍❄️ 🐨 🐼 🦥 🦦 🦨 🦘 🦡 🐾 🦃 🐔 🐓 🐣 🐤 🐥 🐦 🐧 🕊️ 🦅 🦆 🦢 🦉 🦤 🪶 🦩 🦚 🦜 🪽 🐦‍⬛ 🪿 🐦‍🔥 🐸 🐊 🐢 🦎 🐍 🐲 🐉 🦕 🦖 🐳 🐋 🐬 🦭 🐟 🐠 🐡 🦈 🐙 🐚 🪸 🪼 🐌 🦋 🐛 🐜 🐝 🪲 🐞 🦗 🪳 🕷️ 🦂 🦟 🪰 🪱 🦠 💐 🌸 💮 🪷 🌹 🥀 🌺 🌻 🌼 🌷 🪻 🌱 🪴 🌲 🌳 🌴 🌵 🌾 🌿 ☘️ 🍀 🍁 🍂 🍃 🍄 🪨 🌍 🌎 🌏 🌕 🌙 ⭐ 🌟 ✨ ⚡ ☄️ 🔥 🌪️ 🌈 ☀️ 🌤️ ⛅ 🌧️ ⛈️ ❄️ ☃️ 💧 🌊"],
  ["🍕", tr("Еда и напитки"), "🍏 🍎 🍐 🍊 🍋 🍋‍🟩 🍌 🍉 🍇 🍓 🫐 🍈 🍒 🍑 🥭 🍍 🥥 🥝 🍅 🍆 🥑 🫛 🥦 🥬 🥒 🌶️ 🫑 🌽 🥕 🫒 🧄 🧅 🥔 🍠 🫚 🥐 🥯 🍞 🥖 🥨 🧀 🥚 🍳 🧈 🥞 🧇 🥓 🥩 🍗 🍖 🌭 🍔 🍟 🍕 🫓 🥪 🥙 🧆 🌮 🌯 🫔 🥗 🥘 🫕 🥫 🍝 🍜 🍲 🍛 🍣 🍱 🥟 🦪 🍤 🍙 🍚 🍘 🍥 🥠 🥮 🍢 🍡 🍧 🍨 🍦 🥧 🧁 🍰 🎂 🍮 🍭 🍬 🍫 🍿 🍩 🍪 🌰 🥜 🍯 🥛 🍼 🫖 ☕ 🍵 🧃 🥤 🧋 🍶 🍺 🍻 🥂 🍷 🥃 🍸 🍹 🧉 🍾 🧊 🥄 🍴 🍽️"],
  ["⚽", tr("Спорт и занятия"), "⚽ 🏀 🏈 ⚾ 🥎 🎾 🏐 🏉 🥏 🎱 🪀 🏓 🏸 🏒 🏑 🥍 🏏 🪃 🥅 ⛳ 🪁 🏹 🎣 🤿 🥊 🥋 🎽 🛹 🛼 🛷 ⛸️ 🥌 🎿 ⛷️ 🏂 🪂 🏋️ 🤼 🤸 ⛹️ 🤺 🤾 🏌️ 🏇 🧘 🎪 🎭 🩰 🎨 🎬 🎤 🎧 🎼 🎹 🥁 🪘 🎷 🎺 🪗 🎸 🪕 🎻 🪈 🎲 ♟️ 🎯 🎳 🎮 🕹️ 🧩 🧸 🪅 🪩 🪆 🃏 🀄 🎴"],
  ["🚀", tr("Путешествия"), "🚗 🚕 🚙 🚌 🚎 🏎️ 🚓 🚑 🚒 🚐 🛻 🚚 🚛 🚜 🏍️ 🛵 🚲 🛴 🛹 🛼 🚨 🚔 🚍 🚘 🚖 🚡 🚠 🚟 🚃 🚋 🚞 🚝 🚄 🚅 🚈 🚂 🚆 🚇 🚊 🚉 ✈️ 🛫 🛬 🛩️ 💺 🛰️ 🚀 🛸 🚁 🛶 ⛵ 🚤 🛥️ 🛳️ ⛴️ 🚢 ⚓ 🛟 ⛽ 🚧 🚦 🗺️ 🗿 🗽 🗼 🏰 🏯 🏟️ 🎡 🎢 🎠 ⛲ ⛱️ 🏖️ 🏝️ 🏜️ 🌋 ⛰️ 🏕️ 🏠 🏢 🏥 🏦 🏨 🏫 🏭 ⛪ 🕌 🛕 🕍 ⛩️ 🕋 🌅 🌄 🌠 🎇 🎆 🌆 🌃 🌌 🌉"],
  ["💡", tr("Предметы"), "⌚ 📱 💻 ⌨️ 🖥️ 🖨️ 🖱️ 🖲️ 🕹️ 🗜️ 💽 💾 💿 📀 📼 📷 📸 📹 🎥 📽️ 🎞️ 📞 ☎️ 📟 📠 📺 📻 🎙️ 🎚️ 🎛️ 🧭 ⏱️ ⏲️ ⏰ 🕰️ ⌛ ⏳ 📡 🔋 🪫 🔌 💡 🔦 🕯️ 🧯 🛢️ 💸 💵 💶 💷 💳 🪙 💎 ⚖️ 🪜 🧰 🪛 🔧 🔨 ⚒️ 🛠️ ⛏️ 🪚 🔩 ⚙️ 🪤 🧱 ⛓️ ⛓️‍💥 🧲 🔫 💣 🧨 🪓 🔪 🗡️ ⚔️ 🛡️ 🚬 ⚰️ 🪦 ⚱️ 🔮 📿 🧿 🪬 💈 ⚗️ 🔭 🔬 🕳️ 🩹 🩺 🩻 🚪 🛗 🪞 🪟 🛏️ 🛋️ 🪑 🚽 🪠 🚿 🛁 🪥 🧴 🧷 🧹 🧺 🧻 🪣 🧼 🫧 🪥 🧽 🧯 🛒 🎁 🎈 🎀 🪄 🪅 ✉️ 📩 📨 📧 💌 📦 🏷️ 🪧 📪 📫 📬 📭 📮 📜 📃 📄 📑 🧾 📊 📈 📉 🗒️ 🗓️ 📆 📅 🗑️ 📇 🗃️ 🗳️ 🗄️ 📋 📁 📂 🗂️ 📰 📓 📔 📒 📕 📗 📘 📙 📚 📖 🔖 🧷 🔗 📎 🖇️ 📐 📏 🧮 📌 📍 ✂️ 🖊️ 🖋️ ✒️ 🖌️ 🖍️ 📝 ✏️ 🔍 🔎 🔏 🔐 🔒 🔓"],
  ["❤️", tr("Символы"), "❤️ 🩷 🧡 💛 💚 💙 🩵 💜 🤎 🖤 🩶 🤍 💔 ❤️‍🔥 ❤️‍🩹 ❣️ 💕 💞 💓 💗 💖 💘 💝 💟 ☮️ ✝️ ☪️ 🕉️ ☸️ ✡️ 🔯 🕎 ☯️ ☦️ 🛐 ⛎ ♈ ♉ ♊ ♋ ♌ ♍ ♎ ♏ ♐ ♑ ♒ ♓ 🆔 ⚛️ 🉑 ☢️ ☣️ 📴 📳 🈶 🈚 🈸 🈺 🈷️ ✴️ 🆚 💮 🉐 ㊙️ ㊗️ 🈴 🈵 🈹 🈲 🅰️ 🅱️ 🆎 🆑 🅾️ 🆘 ❌ ⭕ 🛑 ⛔ 📛 🚫 💯 💢 ♨️ 🚷 🚯 🚳 🚱 🔞 📵 🚭 ❗ ❕ ❓ ❔ ‼️ ⁉️ 🔅 🔆 〽️ ⚠️ 🚸 🔱 ⚜️ 🔰 ♻️ ✅ 🈯 💹 ❇️ ✳️ ❎ 🌐 💠 Ⓜ️ 🌀 💤 🏧 🚾 ♿ 🅿️ 🛗 🈳 🈂️ 🛂 🛃 🛄 🛅 🚹 🚺 🚼 ⚧️ 🚻 🚮 🎦 📶 🈁 🔣 ℹ️ 🔤 🔡 🔠 🆖 🆗 🆙 🆒 🆕 🆓 0️⃣ 1️⃣ 2️⃣ 3️⃣ 4️⃣ 5️⃣ 6️⃣ 7️⃣ 8️⃣ 9️⃣ 🔟 #️⃣ *️⃣ ▶️ ⏸️ ⏯️ ⏹️ ⏺️ ⏭️ ⏮️ ⏩ ⏪ 🔀 🔁 🔂 ◀️ 🔼 🔽 ⏫ ⏬ ➡️ ⬅️ ⬆️ ⬇️ ↗️ ↘️ ↙️ ↖️ ↕️ ↔️ 🔄 ↪️ ↩️ ➿ ♾️ ✔️ ➕ ➖ ➗ ✖️ ™️ ©️ ®️"],
  ["🏳️", tr("Флаги"), "🏁 🚩 🎌 🏴 🏳️ 🏳️‍🌈 🏳️‍⚧️ 🏴‍☠️ 🇺🇳 🇷🇺 🇺🇦 🇧🇾 🇰🇿 🇦🇲 🇦🇿 🇬🇪 🇺🇿 🇹🇯 🇰🇬 🇲🇩 🇺🇸 🇨🇦 🇲🇽 🇧🇷 🇦🇷 🇨🇱 🇨🇴 🇵🇪 🇬🇧 🇮🇪 🇫🇷 🇩🇪 🇪🇸 🇵🇹 🇮🇹 🇳🇱 🇧🇪 🇨🇭 🇦🇹 🇵🇱 🇨🇿 🇸🇰 🇭🇺 🇷🇴 🇧🇬 🇬🇷 🇹🇷 🇸🇪 🇳🇴 🇫🇮 🇩🇰 🇮🇸 🇪🇪 🇱🇻 🇱🇹 🇷🇸 🇭🇷 🇸🇮 🇧🇦 🇲🇪 🇲🇰 🇦🇱 🇨🇾 🇲🇹 🇯🇵 🇨🇳 🇰🇷 🇮🇳 🇮🇩 🇹🇭 🇻🇳 🇸🇬 🇲🇾 🇵🇭 🇵🇰 🇧🇩 🇮🇱 🇸🇦 🇦🇪 🇮🇷 🇮🇶 🇪🇬 🇿🇦 🇳🇬 🇰🇪 🇲🇦 🇩🇿 🇹🇳 🇦🇺 🇳🇿"],
];

const EMOJI_TONES = ["🏻", "🏼", "🏽", "🏾", "🏿"];
const TONE_BASES = "👋 🤚 🖐️ ✋ 🖖 🫱 🫲 🫳 🫴 🫷 🫸 👌 🤌 🤏 ✌️ 🤞 🫰 🤟 🤘 🤙 👈 👉 👆 🖕 👇 ☝️ 🫵 👍 👎 ✊ 👊 🤛 🤜 👏 🙌 🫶 👐 🤲 🙏 ✍️ 💅 🤳 💪 🦵 🦶 👂 👃 👶 🧒 👦 👧 🧑 👱 👨 🧔 👩 🧓 👴 👵".split(" ");
EMOJI_CATEGORIES.splice(2, 0, ["🎨", tr("Оттенки кожи"), null]);

let emojiPanel = null;

function closeEmoji() {
  emojiPanel?._emojiObserver?.disconnect();
  emojiPanel?.remove();
  emojiPanel = null;
}

$("emoji-open").addEventListener("click", (event) => {
  event.stopPropagation();
  if (emojiPanel) return closeEmoji();

  const panel = document.createElement("div");
  panel.className = "emoji-panel";
  const tabs = document.createElement("div");
  tabs.className = "emoji-tabs";
  tabs.setAttribute("role", "tablist");
  const scroll = document.createElement("div");
  scroll.className = "emoji-scroll";
  panel.append(tabs, scroll);

  function openEmojiCategory(index) {
    panel._emojiObserver?.disconnect();
    tabs.querySelectorAll("button").forEach((button, at) => button.classList.toggle("active", at === index));
    const [, title, row] = EMOJI_CATEGORIES[index];
    const values = row === null
      ? TONE_BASES.flatMap((base) => EMOJI_TONES.map((tone) => `${base.replace("️", "")}${tone}`))
      : row.split(" ");
    const heading = document.createElement("p");
    heading.className = "emoji-title";
    heading.textContent = title;
    const grid = document.createElement("div");
    grid.className = "emoji-grid";
    const sentinel = document.createElement("div");
    sentinel.className = "emoji-sentinel";
    scroll.replaceChildren(heading, grid, sentinel);
    scroll.scrollTop = 0;
    let rendered = 0;
    const renderChunk = () => {
      const fragment = document.createDocumentFragment();
      for (const symbol of values.slice(rendered, rendered + 72)) {
        const button = document.createElement("button");
        button.type = "button";
        button.textContent = symbol;
        button.title = symbol;
        button.addEventListener("click", () => insertEmoji(symbol));
        fragment.appendChild(button);
      }
      rendered = Math.min(values.length, rendered + 72);
      grid.appendChild(fragment);
      if (rendered >= values.length) panel._emojiObserver?.disconnect();
    };
    renderChunk();
    const observer = new IntersectionObserver((entries) => {
      if (entries.some((entry) => entry.isIntersecting)) renderChunk();
    }, { root: scroll, rootMargin: "100px" });
    panel._emojiObserver = observer;
    if (rendered < values.length) observer.observe(sentinel);
  }

  EMOJI_CATEGORIES.forEach(([icon, title], index) => {
    const button = document.createElement("button");
    button.type = "button";
    button.textContent = icon;
    button.title = title;
    button.setAttribute("aria-label", title);
    button.addEventListener("click", () => openEmojiCategory(index));
    tabs.appendChild(button);
  });
  openEmojiCategory(0);
  // Внутри панели щелчок не должен её закрывать: выбирают часто по нескольку.
  panel.addEventListener("click", (inner) => inner.stopPropagation());
  const host = document.querySelector(".composer");
  host.appendChild(panel);
  emojiPanel = panel;
});

document.addEventListener("click", closeEmoji);

function calculateExpression(source) {
  const input = source.toLowerCase().replaceAll(",", ".").replace(/\s+/g, "");
  if (!input || input.length > 120 || /[^a-z\d.+\-*/();]/.test(input)) throw new Error(tr("Выражение не распознано"));
  const parts = input.match(/[a-z]+|(?:\d+(?:\.\d*)?|\.\d+)|[()+\-*/;]/g) || [];
  if (parts.join("") !== input) throw new Error(tr("Выражение не распознано"));
  let at = 0;
  const factor = () => {
    if (parts[at] === "+" || parts[at] === "-") {
      const sign = parts[at++] === "-" ? -1 : 1;
      return sign * factor();
    }
    if (parts[at] === "(") {
      at++;
      const value = sum();
      if (parts[at++] !== ")") throw new Error(tr("Проверьте скобки"));
      return value;
    }
    if (/^[a-z]+$/.test(parts[at] ?? "")) {
      const name = parts[at++];
      if (parts[at++] !== "(") throw new Error(tr("Проверьте функцию"));
      const args = [sum()];
      while (parts[at] === ";") { at++; args.push(sum()); }
      if (parts[at++] !== ")") throw new Error(tr("Проверьте скобки"));
      if (name === "max" && args.length >= 2) return Math.max(...args);
      if (name === "min" && args.length >= 2) return Math.min(...args);
      if (name === "abs" && args.length === 1) return Math.abs(args[0]);
      if (name === "sqrt" && args.length === 1) return Math.sqrt(args[0]);
      if (name === "log" && args.length === 1) return Math.log10(args[0]);
      throw new Error(tr("Проверьте функцию"));
    }
    const value = Number(parts[at++]);
    if (!Number.isFinite(value)) throw new Error(tr("Выражение не распознано"));
    return value;
  };
  const product = () => {
    let value = factor();
    while (parts[at] === "*" || parts[at] === "/") {
      const op = parts[at++];
      const right = factor();
      if (op === "/" && right === 0) throw new Error(tr("Деление на ноль"));
      value = op === "*" ? value * right : value / right;
    }
    return value;
  };
  const sum = () => {
    let value = product();
    while (parts[at] === "+" || parts[at] === "-") {
      const op = parts[at++];
      value += (op === "+" ? 1 : -1) * product();
    }
    return value;
  };
  const value = sum();
  if (at !== parts.length || !Number.isFinite(value)) throw new Error(tr("Выражение не распознано"));
  return String(Number(value.toPrecision(12)));
}

function updateComposerCalculation() {
  const output = $("composer-calculation");
  const field = $("composer");
  const source = field.value;
  $("composer-mirror-text").textContent = source;
  $("composer-mirror").style.top = `${-field.scrollTop}px`;
  const line = source.split("\n").at(-1).trimEnd();
  const match = line.match(/(?:^|[\s:])((?:\d|\(|(?:max|min|log|sqrt|abs)\()[a-z\d\s.,()+\-*/;]*)(=?)$/i);
  const expression = match?.[1]?.trim();
  if (!expression || !(/(?:\d|\))\s*[+\-*/]\s*(?:\d|\()/.test(expression) || /^(?:max|min|log|sqrt|abs)\(/i.test(expression))) {
    output.textContent = "";
    output.classList.add("hidden");
    return;
  }
  try {
    output.textContent = `${match[2] ? "" : "="}${calculateExpression(expression).replace(".", ",")}`;
    output.classList.remove("hidden");
  } catch {
    output.textContent = "";
    output.classList.add("hidden");
  }
}
$("composer").addEventListener("input", updateComposerCalculation);
$("composer").addEventListener("scroll", () => {
  $("composer-mirror").style.top = `${-$("composer").scrollTop}px`;
});

/** Вставляет знак туда, где стоит курсор, а не в конец строки. */
function insertEmoji(symbol) {
  const field = $("composer");
  const at = field.selectionStart ?? field.value.length;
  const to = field.selectionEnd ?? at;
  field.value = field.value.slice(0, at) + symbol + field.value.slice(to);
  const after = at + symbol.length;
  field.setSelectionRange(after, after);
  field.focus();
  field.dispatchEvent(new Event("input"));
}

// --- правка отправленного ------------------------------------------------------

/**
 * Что сейчас правится. Пусто — композер работает как обычно.
 *
 * Правка живёт рядом с ответом и цитатой: то же поле, та же кнопка отправки.
 * Отдельного окна нет намеренно — текст правят, глядя на переписку вокруг.
 */
let editing = null;

function startEdit(id, text) {
  editing = { id, was: text };
  replyingTo = null;
  const field = $("composer");
  field.value = text;
  updateComposerCalculation();
  field.focus();
  field.setSelectionRange(text.length, text.length);
  renderEditBar();
}

function cancelEdit() {
  editing = null;
  $("composer").value = "";
  updateComposerCalculation();
  renderEditBar();
}

function renderEditBar() {
  document.querySelector(".composer-edit")?.remove();
  if (!editing) return;
  const bar = document.createElement("div");
  bar.className = "composer-edit";
  const label = document.createElement("b");
  label.textContent = tr("Изменение сообщения");
  const cancel = document.createElement("button");
  cancel.type = "button";
  cancel.className = "icon-button";
  cancel.title = tr("Отменить правку");
  cancel.append(Object.assign(document.createElement("span"), { className: "ui-icon icon-cross" }));
  cancel.addEventListener("click", cancelEdit);
  bar.append(label, cancel);
  document.querySelector(".composer-wrap").prepend(bar);
}

/** Меняет тело в кэше и на экране, не трогая порядок сообщений. */
function applyEdit(conversation, id, body) {
  const entry = history.get(conversation);
  const rebuilt = buildMessage(
    { outgoing: true, body, created_at: Date.now() },
    peerOf(conversation) ?? state.current,
  );
  if (!rebuilt) return;

  for (const node of document.querySelectorAll(`[data-message-id="${CSS.escape(id)}"]`)) {
    const fresh = rebuilt.node.cloneNode(true);
    markEdited(fresh);
    node.replaceWith(fresh);
  }
  if (!entry) return;
  for (const item of entry.items) {
    if (item.node.dataset.messageId !== id) continue;
    const fresh = rebuilt.node.cloneNode(true);
    markEdited(fresh);
    item.node = fresh;
  }
}

/** Помета «изменено»: собеседник должен видеть, что текст не первоначальный. */
function markEdited(node) {
  const meta = node.querySelector(".message-meta");
  if (!meta || meta.querySelector(".edited")) return;
  const mark = document.createElement("span");
  mark.className = "edited";
  mark.textContent = tr("изменено");
  meta.appendChild(mark);
}

// --- поиск по открытой переписке ----------------------------------------------

/*
  Ищем по тому, что уже поднято в беседу, и говорим об этом прямо.

  Спрашивать ядро незачем: история подтягивается страницами, и честный поиск
  по всей переписке — это отдельная команда с чтением всей базы. Пока её нет,
  панель ищет по загруженному и предлагает подгрузить ещё.
*/
let searchHits = [];
let searchAt = -1;

function closeSearch() {
  $("chat-search").classList.add("hidden");
  $("chat-search-input").value = "";
  clearSearchMarks();
  searchHits = [];
  searchAt = -1;
}

function clearSearchMarks() {
  for (const node of document.querySelectorAll("#messages li.search-hit")) {
    node.classList.remove("search-hit", "search-current");
  }
}

function runSearch() {
  const needle = $("chat-search-input").value.trim().toLowerCase();
  clearSearchMarks();
  searchHits = [];
  searchAt = -1;

  if (needle.length >= 2) {
    for (const node of document.querySelectorAll("#messages li[data-message-id]")) {
      const body = node.querySelector(".body")?.textContent?.toLowerCase() ?? "";
      if (!body.includes(needle)) continue;
      node.classList.add("search-hit");
      searchHits.push(node);
    }
  }
  $("chat-search-count").textContent = needle.length < 2
    ? "—"
    : searchHits.length === 0 ? tr("ничего") : trTemplate`1 из ${searchHits.length}`;
  if (searchHits.length > 0) stepSearch(searchHits.length - 1);
}

function stepSearch(to) {
  if (searchHits.length === 0) return;
  searchHits[searchAt]?.classList.remove("search-current");
  searchAt = (to + searchHits.length) % searchHits.length;
  const node = searchHits[searchAt];
  node.classList.add("search-current");
  node.scrollIntoView({ block: "center", behavior: "smooth" });
  $("chat-search-count").textContent = trTemplate`${searchAt + 1} из ${searchHits.length}`;
}

$("open-search").addEventListener("click", () => {
  const panel = $("chat-search");
  const hidden = panel.classList.toggle("hidden");
  if (hidden) return closeSearch();
  $("chat-search-input").focus();
});

$("revoke-other-devices").addEventListener("click", () => {
  confirmAction(
    tr("Отключить другие устройства?"),
    tr("Их старые ключи будут заблокированы навсегда. Подключённым останется только этот компьютер."),
    () => submit({ type: "revoke_other_devices" }),
  );
});

$("call-button")?.addEventListener("click", (e) => {
  e.preventDefault();
  const callPeer=state.current;
  if(!/^[a-f0-9]{64}$/.test(callPeer??"")){toast(tr("Откройте личный диалог для проверки звонка"));return;}
  void audioCalls.start(callPeer);
});

$("chat-search-input").addEventListener("input", runSearch);
$("chat-search-next").addEventListener("click", () => stepSearch(searchAt + 1));
$("chat-search-prev").addEventListener("click", () => stepSearch(searchAt - 1));
$("chat-search-close").addEventListener("click", () => {
  $("chat-search").classList.add("hidden");
  closeSearch();
});
$("chat-search-input").addEventListener("keydown", (event) => {
  if (event.key === "Enter") {
    event.preventDefault();
    stepSearch(searchAt + (event.shiftKey ? -1 : 1));
  }
});

// --- меню сообщения ---------------------------------------------------------------

/*
  Системное меню WebView2 («Обновить», «Сохранить как…», «Просмотреть код»)
  в мессенджере не к месту: оно выдаёт браузер под окном и предлагает то, чего
  в приложении нет. Своё меню есть у сообщений; везде остальном правая кнопка
  просто ничего не делает.

  Исключение — поля ввода: там системное меню даёт вставку из буфера, и
  заменить его нечем.
*/
document.addEventListener("contextmenu", (event) => {
  if (inTextField(event.target)) return;
  event.preventDefault();
});

let replyingTo = null;

$("messages").addEventListener("contextmenu", (event) => {
  const item = event.target.closest("#messages li");
  if (!item || !item.dataset.messageId) return;
  event.preventDefault();
  openMessageMenu(item, event.clientX, event.clientY);
});

// Swipe toward the center; selection uses gesture distance, not bubble width.
let messageSwipe = null;
$("messages").addEventListener("pointerdown", (event) => {
  const item = event.target.closest("li[data-message-id]");
  if (bulkSelection.kind === "messages" || !item || event.ctrlKey || event.metaKey || event.button !== 0 || event.isPrimary === false
      || event.target.closest("button, a, input, textarea, select, audio, video")) return;
  const box = item.getBoundingClientRect();
  const list = $("messages");
  const viewport = list.getBoundingClientRect();
  const padding = getComputedStyle(list);
  const left = viewport.left + list.clientLeft + (parseFloat(padding.paddingLeft) || 0);
  const right = viewport.left + list.clientLeft + list.clientWidth - (parseFloat(padding.paddingRight) || 0);
  messageSwipe = { item, x: event.clientX, y: event.clientY, pointerId: event.pointerId,
    horizontal: false, direction: item.classList.contains("out") ? -1 : 1,
    leftRoom: Math.max(0, box.left - left), rightRoom: Math.max(0, right - box.right) };
});
$("messages").addEventListener("pointermove", (event) => {
  const gesture = messageSwipe;
  if (!gesture || gesture.pointerId !== event.pointerId) return;
  const dx = event.clientX - gesture.x;
  const dy = event.clientY - gesture.y;
  if (!gesture.horizontal && Math.abs(dy) > 12 && Math.abs(dy) > Math.abs(dx)) {
    messageSwipe = null;
    return;
  }
  if (dx * gesture.direction > 12 && Math.abs(dx) > Math.abs(dy)) {
    gesture.horizontal = true;
    if (!gesture.item.hasPointerCapture(event.pointerId)) gesture.item.setPointerCapture(event.pointerId);
  }
  if (gesture.horizontal) {
    event.preventDefault();
    const travel = gesture.direction * Math.min(70, Math.max(0, dx * gesture.direction));
    gesture.item.style.translate = `${Math.max(-gesture.leftRoom, Math.min(gesture.rightRoom, travel))}px 0`;
  }
});
function finishMessageSwipe(event) {
  const gesture = messageSwipe;
  if (!gesture || gesture.pointerId !== event.pointerId) return;
  messageSwipe = null;
  gesture.item.style.translate = "";
  if (gesture.item.hasPointerCapture(event.pointerId)) gesture.item.releasePointerCapture(event.pointerId);
  if (event.type === "pointerup" && gesture.horizontal
      && (event.clientX - gesture.x) * gesture.direction >= 48) {
    event.preventDefault();
    const box = gesture.item.getBoundingClientRect();
    openMessageMenu(gesture.item, box.left + box.width / 2, box.bottom + 4);
  }
}
document.addEventListener("pointerup", finishMessageSwipe);
document.addEventListener("pointercancel", finishMessageSwipe);

function openMessageMenu(item, x, y) {
  const menu = $("message-menu");
  menu.replaceChildren();
  document.querySelectorAll("#messages li.selected").forEach((n) => n.classList.remove("selected"));
  item.classList.add("selected");

  const id = item.dataset.messageId;
  const outgoing = item.classList.contains("out");
  const text = item.querySelector(".body")?.textContent ?? "";

  const entries = [
    [tr("Выбрать"), () => toggleBulkSelection("messages", id)],
    [tr("Ответить"), () => startReply(id, text)],
    [tr("Копировать текст"), () => copyText(text, tr("Скопировано"))],
    [tr("Удалить у себя"), () => confirmDelete(id, false), true],
  ];
  // Править можно только своё и только текст: у фотографии и голосового
  // «изменить» означало бы отправить другое, а это уже новое сообщение.
  const editable = outgoing && !item.querySelector(".message-image, .voice");
  if (editable) entries.splice(1, 0, [tr("Изменить"), () => startEdit(id, text)]);
  // Просить об удалении можно только своё: чужую копию у собеседника мы всё
  // равно не контролируем, а кнопка обещала бы обратное.
  if (outgoing) entries.push([tr("Удалить у обоих"), () => confirmDelete(id, true), true]);

  for (const [caption, action, danger] of entries) {
    const button = document.createElement("button");
    button.type = "button";
    button.textContent = caption;
    if (danger) button.className = "danger";
    button.addEventListener("click", () => {
      closeMessageMenu();
      action();
    });
    menu.appendChild(button);
  }

  menu.classList.remove("hidden");
  // Держим меню в окне: у нижних сообщений оно иначе уезжает за край.
  const box = menu.getBoundingClientRect();
  menu.style.left = `${Math.min(x, window.innerWidth - box.width - 8)}px`;
  menu.style.top = `${Math.min(y, window.innerHeight - box.height - 8)}px`;
  menu.querySelector("button")?.focus();
}

function closeMessageMenu() {
  $("message-menu").classList.add("hidden");
  document.querySelectorAll("#messages li.selected").forEach((n) => n.classList.remove("selected"));
}

document.addEventListener("click", (event) => {
  if (!$("message-menu").contains(event.target)) closeMessageMenu();
});
document.addEventListener("scroll", closeMessageMenu, true);

/**
 * Спрашивает перед удалением, если так велено в настройках.
 *
 * Отменить удаление нечем: сообщение стирается из базы, а «у обоих» ещё и
 * уходит просьбой собеседнику — выполнит её его приложение, и проверить это
 * невозможно. Поэтому вопрос включён по умолчанию.
 */
function confirmDelete(id, forBoth) {
  // Откат делает вопрос лишним: человек уже видит, что произошло, и может
  // вернуть. Настройку уважаем — кому спокойнее с вопросом, тот его оставит.
  if (!preferences.confirmDelete) return deleteMessage(id, forBoth);
  const message = forBoth
    ? tr("Ваша копия исчезнет сразу. Собеседнику уйдёт просьба удалить свою — выполнит её его приложение, и проверить это невозможно.")
    : tr("Сообщение исчезнет только на этом устройстве. У собеседника оно останется.");
  confirmAction(forBoth ? tr("Удалить у обоих?") : tr("Удалить у себя?"), message,
    () => deleteMessage(id, forBoth));
}

/**
 * Отложенное действие, которое можно отменить.
 *
 * Удаление — единственное здесь, что нельзя переиграть: сообщение уходит из
 * локальной базы, а при «удалить у обоих» ещё и просьба уезжает собеседнику.
 * Спрашивать подтверждение заранее — плохой размен: диалог мешает каждый раз,
 * а ошибаются редко. Поэтому наоборот — действие выполняется не сразу, а через
 * несколько секунд, и всё это время его можно вернуть.
 *
 * Ждём не в интерфейсе, а до отправки команды: пока таймер идёт, ядро о
 * удалении не знает вовсе, и откат ничего не восстанавливает — просто не
 * случается.
 */
const UNDO_WINDOW_MS = 6000;
let pendingUndo = null;

function deferWithUndo(label, run, revert) {
  // Второе действие подряд не отменяет первое: доводим предыдущее до конца.
  flushUndo();
  const timer = setTimeout(() => {
    pendingUndo = null;
    run();
    hideUndo();
  }, UNDO_WINDOW_MS);
  pendingUndo = { run, revert, timer };
  showUndo(label);
}

/** Выполнить отложенное немедленно — например, перед другим действием. */
function flushUndo() {
  if (!pendingUndo) return;
  clearTimeout(pendingUndo.timer);
  const { run } = pendingUndo;
  pendingUndo = null;
  hideUndo();
  run();
}

function undoLast() {
  if (!pendingUndo) return false;
  clearTimeout(pendingUndo.timer);
  const { revert } = pendingUndo;
  pendingUndo = null;
  hideUndo();
  revert?.();
  toast(tr("Отменено"));
  return true;
}

function showUndo(label) {
  const node = $("undo-bar");
  node.querySelector("span").textContent = label;
  node.classList.add("visible");
}

function hideUndo() {
  $("undo-bar").classList.remove("visible");
}

$("undo-button").addEventListener("click", undoLast);

function deleteMessage(id, forBoth) {
  const conversation = conversationOf(state.current);
  if (!conversation) return;

  // Сообщение убираем с глаз сразу — иначе отложенное удаление выглядело бы
  // как «кнопка не сработала». Узлы держим, чтобы вернуть их при откате.
  const nodes = [...document.querySelectorAll(`[data-message-id="${CSS.escape(id)}"]`)];
  const anchors = nodes.map((node) => ({ node, next: node.nextSibling, parent: node.parentNode }));
  for (const node of nodes) node.remove();

  deferWithUndo(
    forBoth ? tr("Сообщение удаляется у обоих") : tr("Сообщение удаляется"),
    () => submit({ type: "delete_message", conversation, id, for_both: forBoth }),
    () => {
      for (const { node, next, parent } of anchors) parent?.insertBefore(node, next);
    },
  );
}

function startReply(id, text) {
  replyingTo = { id, text: text.slice(0, 160) };
  renderReplyBar();
  $("composer").focus();
}

function renderReplyBar() {
  const existing = document.querySelector(".composer-reply");
  if (existing) existing.remove();
  if (!replyingTo) return;

  const bar = document.createElement("div");
  bar.className = "composer-reply";
  const label = document.createElement("span");
  label.textContent = trTemplate`Ответ на: ${replyingTo.text}`;
  const cancel = document.createElement("button");
  cancel.type = "button";
  cancel.className = "ghost-button";
  cancel.textContent = tr("Отменить");
  cancel.addEventListener("click", () => {
    replyingTo = null;
    renderReplyBar();
  });
  bar.append(label, cancel);
  $("composer").closest(".composer").before(bar);
}

// --- «печатает» ---------------------------------------------------------------------

let typingSentAt = 0, typingStop, typingRecipient, presenceTimer;
const typingPeers = new Map(), seenOnline = new Map();
const isOnline = peer => seenOnline.has(peer);

function renewPresence() {
  clearTimeout(presenceTimer);
  if (!privacy || document.hidden || connectionKind !== "online" || $("screen-main").classList.contains("hidden")) return;
  void submit({type:"announce_presence"});
  presenceTimer = setTimeout(renewPresence, 60000);
}

function stopTyping() {
  clearTimeout(typingStop);
  if (typingRecipient && connectionKind === "online" && permits("typing", typingRecipient)) {
    void submit({type:"typing", recipient_device:typingRecipient, active:false});
  }
  typingRecipient = null;
  typingSentAt = 0;
}

$("composer").addEventListener("input", () => {
  const peer = state.current;
  if (!peer || isGroupKey(peer) || !$("composer").value.trim()
      || connectionKind !== "online" || !permits("typing", peer)) return stopTyping();
  if (typingRecipient !== peer || Date.now() - typingSentAt >= 3000) {
    typingRecipient = peer;
    typingSentAt = Date.now();
    void submit({type:"typing", recipient_device:peer, active:true});
  }
  clearTimeout(typingStop);
  typingStop = setTimeout(stopTyping, 4200);
});

function resetPeerActivity() {
  stopTyping();
  for (const cache of [typingPeers, seenOnline]) {
    for (const timer of cache.values()) clearTimeout(timer);
    cache.clear();
  }
  refreshPeerState();
  renderConversations();
}

function showTyping(peer, active) {
  clearTimeout(typingPeers.get(peer));
  if (active) typingPeers.set(peer, setTimeout(() => showTyping(peer, false), 8000));
  else typingPeers.delete(peer);
  if (peer === state.current) refreshPeerState();
  renderConversations();
}

function refreshPeerState() {
  const peer = state.current, node = $("peer-state");
  if (!peer) return;
  const typing = typingPeers.has(peer);
  const online = isOnline(peer);
  node.classList.toggle("typing", typing);
  node.classList.toggle("peer-recently-online", !typing && online);
  node.textContent = typing ? tr("печатает") : online ? tr("● В сети") : tr("Сквозное шифрование");
  node.title = online ? tr("Получен недавний сигнал с устройства собеседника") : "";
  if (typing) {
    const dots = document.createElement("span");
    dots.className = "typing-dots";
    dots.append(document.createElement("i"), document.createElement("i"), document.createElement("i"));
    node.appendChild(dots);
  }
}

$("messages").addEventListener("scroll", scheduleVisibleReads, {passive:true});
window.addEventListener("focus", scheduleVisibleReads);
document.addEventListener("visibilitychange", () => {
  if (document.hidden) stopTyping();
  renewPresence();
  scheduleVisibleReads();
});
new MutationObserver(scheduleVisibleReads).observe($("messages"), {childList:true});

// --- пароль при запуске (Windows) ------------------------------------------

/*
  Ключ базы лежит под DPAPI, привязанным к учётной записи Windows. Это защищает
  от «унесли диск», но не от программы, работающей под тем же пользователем:
  она попросит Windows расшифровать файл, и Windows расшифрует.

  Пароль превращается в «энтропию» DPAPI: без неё файл не открывается вовсе.
  Сам пароль никуда не пишется — отсюда и предупреждение о невосстановимости,
  которое стоит рядом с полем.
*/
$("form-locked").addEventListener("submit", async (event) => {
  event.preventDefault();
  const password = $("lock-password").value;
  if (!password) return;
  $("lock-error").textContent = "";
  try {
    await invoke("unlock_with_password", { password });
    $("lock-password").value = "";
    showBoot(tr("Входим в аккаунт…"));
    await submit({ type: "status" });
  } catch (error) {
    $("lock-error").textContent = String(error);
    $("lock-password").select();
  }
});

async function renderLockState() {
  try {
    const enabled = await invoke("app_lock_enabled");
    $("lock-state").textContent = enabled
      ? tr("Пароль включён: без него база не откроется.")
      : tr("Пароль не задан: база открывается автоматически.");
  } catch (error) {
    $("lock-state").textContent = trTemplate`Не удалось узнать состояние: ${String(error)}`;
  }
}

$("lock-apply").addEventListener("click", async () => {
  const current = $("lock-current").value;
  const next = $("lock-next").value;
  if (next && next.length < 8) {
    toast(tr("Пароль запуска — от восьми знаков"));
    return;
  }
  const apply = async () => {
    try {
      const enabled = await invoke("set_app_lock", { current, next });
      $("lock-current").value = "";
      $("lock-next").value = "";
      await renderLockState();
      toast(enabled ? tr("Пароль при запуске включён") : tr("Пароль при запуске снят"));
    } catch (error) {
      toast(String(error));
    }
  };

  if (!next) {
    confirmAction(
      tr("Снять пароль при запуске?"),
      tr("База снова будет открываться автоматически — как и для любой программы,")
      + tr(" работающей под вашей учётной записью Windows."),
      apply,
    );
    return;
  }
  confirmAction(
    tr("Включить пароль при запуске?"),
    tr("Его нигде не сохранят и не восстановят. Забудете — переписка на этом")
    + tr(" устройстве останется закрытой навсегда."),
    apply,
  );
});

renderLockState();
if (localStorage.getItem(ROUTE_MIGRATION_NOTICE) === "1") {
  localStorage.removeItem(ROUTE_MIGRATION_NOTICE);
  window.setTimeout(showRouteMigrationNotice, 300);
}

function settingsMatches(text, query) {
  const words=text.toLocaleLowerCase(getLocale()).split(/[^\p{L}\p{N}]+/u).filter(Boolean);
  const terms=query.toLocaleLowerCase(getLocale()).split(/[^\p{L}\p{N}]+/u).filter(Boolean);
  return terms.length>0 && terms.every(term=>words.some(word=>word.startsWith(term)));
}

// Index labels only, including privacy rules whose controls are not mounted yet.
$("settings-search").addEventListener("input", () => {
  const query = $("settings-search").value.trim();
  const results = $("settings-search-results");
  results.replaceChildren();
  if (!query) return;
  const seen = new Set();
  function add(text, section, reveal, aliases = "") {
    if (seen.has(text) || seen.size >= 8 || !settingsMatches(text + " " + aliases, query)) return;
    if (section === "server" && $("nav-server").hidden) return;
    seen.add(text);
    const button = document.createElement("button");
    button.type = "button";
    button.textContent = text;
    button.onclick = () => {
      openSettingsSection(section);
      const target = reveal();
      if (!target) return;
      const fold = target.closest("details");
      if (fold) fold.open = true;
      target.scrollIntoView({block:"center", behavior:"instant"});
      target.classList.add("settings-search-hit");
      setTimeout(() => target.classList.remove("settings-search-hit"), 1600);
      target.closest(".privacy-rule,.setting-row,.setting-block,.setting-range")?.querySelector("input,button")?.focus({preventScroll:true});
    };
    results.append(button);
  }
  PRIVACY_GROUPS.forEach((group, index) => {
    for (const rule of group.rules) {
      add(rule.label, "privacy", () => {
        openPrivacyGroup(index);
        return document.querySelector('[data-rule="' + rule.key + '"]');
      }, {presence:"онлайн online",typing:"печатает typing", read_receipts:"галочки прочитано доставка read delivered"}[rule.key]);
    }
  });
  const selector = "h1,h2,h3,summary,.net-row b,.setting-block>b,.setting-row>span>b,.setting-range b,.profile-detail>span,.quick-links button,#profile-link-device";
  for (const section of document.querySelectorAll(".settings-section")) {
    for (const title of section.querySelectorAll(selector)) {
      if (title.closest("[hidden]")) continue;
      const text = (title.querySelector("b") || title).textContent.trim().replace(/\s+/g," ").slice(0,90);
      add(text, section.dataset.section, () => title);
    }
  }
  if (!seen.size) results.textContent = tr("Настройка не найдена");
});
$("settings-search").addEventListener("keydown",event=>{
  if(event.key==="Escape"){event.preventDefault();event.stopPropagation();$("settings-search").value="";$("settings-search-results").replaceChildren();}
  if(event.key==="Enter"){$("settings-search-results").querySelector("button")?.click();event.preventDefault();}
  if(event.key==="ArrowDown"){$("settings-search-results").querySelector("button")?.focus();event.preventDefault();}
});
$("settings-nav").addEventListener("keydown",event=>{
  if(!["ArrowDown","ArrowUp","Home","End"].includes(event.key)||!event.target.matches("button[data-section]"))return;
  const buttons=[...document.querySelectorAll("#settings-nav button[data-section]")].filter(button=>!button.hidden);
  let index=buttons.indexOf(event.target);index=event.key==="Home"?0:event.key==="End"?buttons.length-1:(index+(event.key==="ArrowDown"?1:-1)+buttons.length)%buttons.length;
  buttons[index]?.focus();buttons[index]?.click();event.preventDefault();
});
