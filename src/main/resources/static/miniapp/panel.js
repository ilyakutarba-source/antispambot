"use strict";

const telegram = window.Telegram?.WebApp;
const element = (id) => document.getElementById(id);
const dashboard = element("dashboard");
const feedback = element("feedback");
const refresh = element("refresh");
const tabButtons = [...document.querySelectorAll("[data-tab]")];
const filterButtons = [...document.querySelectorAll("[data-filter]")];
const secondsFormat = new Intl.NumberFormat("ru-RU", { maximumFractionDigits: 2 });
let snapshot;
let filter = "all";
let editing, confirmation, toastTimer;
let busy = false;
let stale = false;
let tab = "overview";
const root = document.documentElement;
const supports = version => telegram?.isVersionAtLeast?.(version);
const mainButton = supports("6.1") && telegram.MainButton;
const backButton = supports("6.1") && telegram.BackButton;
const dialog = element("settings-confirm");
const confirmButton = element("save-setting");
const toggleOptions = [["false", "Выключено"], ["true", "Включено"]];
const schedules = [["-", "Выключено"], ["0 0 4 * * *", "Каждый день в 04:00"], ["0 0 6 * * *", "Каждый день в 06:00"],
  ["0 0 4 * * MON", "По понедельникам в 04:00"]];

function keepUnits(text) {
  return typeof text === "string" ? text.replace(/(\d) (д|ч|с)(?=$|[.,;\s])/gu, "$1\u00a0$2") : text;
}

function node(tag, value, className) {
  const result = document.createElement(tag);
  if (value !== undefined) result.textContent = keepUnits(value);
  if (className) result.className = className;
  return result;
}

function rows(id, values) {
  element(id).replaceChildren(...values.map(([label, value]) => {
    const row = node("div", undefined, "row");
    row.append(node("dt", label), node("dd", value));
    return row;
  }));
}

function icon(name) {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  const use = document.createElementNS(svg.namespaceURI, "use");
  use.setAttribute("href", "#i-" + name);
  svg.setAttribute("aria-hidden", "true");
  svg.classList.add("icon");
  svg.append(use);
  return svg;
}

function toast(text) {
  clearTimeout(toastTimer);
  element("toast").textContent = text;
  element("toast").hidden = false;
  toastTimer = setTimeout(() => { element("toast").hidden = true; }, 4500);
}

function empty(text) {
  const item = node("li", text, "empty");
  item.prepend(icon("Inbox"));
  return item;
}

function events(id, entries) {
  const icons = { captcha: "ScanFace", settings: "Settings", spam: "Mail", cleanup: "Brush" };
  element(id).replaceChildren(...entries.map(event => {
    const item = node("li");
    const summary = node("div");
    summary.append(node("strong", event.label));
    if (event.status) summary.append(node("small", event.status));
    item.append(icon(icons[event.category] || "History"), summary, node("small", event.time));
    return item;
  }));
  if (!entries.length) element(id).append(empty("Событий пока нет"));
}

function renderJournal() {
  events("recent", snapshot.journal.slice(0, 3));
  events("events", snapshot.journal.filter(event => filter === "all" || event.category === filter));
}

function renderJoins() {
  const joins = snapshot.joins ?? [];
  element("join-events").replaceChildren(...joins.map((join) => {
    const card = node("article", undefined, "card");
    const heading = node("div", undefined, "join-heading");
    heading.append(icon("UserRoundPlus"), node("strong", "Участник " + join.user), node("span", join.time, "event-time"));
    const fields = node("dl");
    const outcome = Number.isFinite(join.kickedAfterSeconds)
      ? join.outcome + " через " + secondsFormat.format(join.kickedAfterSeconds) + " с"
      : join.outcome;
    for (const [label, value] of [["CAPTCHA", join.delivery], ["Ответ", join.answer], ["Итог", outcome]]) {
      const field = node("div", undefined, "row");
      field.append(node("dt", label), node("dd", value, label === "Итог" ? "join-outcome" : undefined));
      fields.append(field);
    }
    const reason = join.seconds === null ? join.reason : join.reason + " На ответ было " + join.seconds + " с.";
    card.append(heading, fields, node("p", reason, "join-reason"));
    return card;
  }));
  if (!joins.length) element("join-events").append(node("p", "В журнале группы пока нет вступлений.", "notice"));
}

const symbols = {
  OBSERVATION: "Eye", CAPTCHA: "Shield", CAPTCHA_SECONDS: "Timer", CAPTCHA_TIMEOUT_KICK: "Clock",
  SPAM: "Mail", AUTO_BAN: "Ban", ADVANCED_ENFORCE: "ShieldAlert", RAID: "Zap", PROBATION: "Timer",
  EDITED_MESSAGES: "Pencil", LINKS: "Link", BLACKLIST: "Lock", REPORTS: "Flag",
  CLEANUP_LIMIT: "ListFilter", CLEANUP_SCHEDULE: "CalendarDays",
};

function setting(key, label, value, options = toggleOptions, status) {
  const original = value == null ? "—" : String(value);
  const current = options ? options.find(([v]) => v === original)?.[1] ?? original : original;
  const row = node("button", undefined, "setting");
  row.dataset.key = key;
  row.append(icon(symbols[key]), node("span", label), node("small", value == null ? "—" : status ?? current), icon("ChevronRight"));
  row.disabled = stale || value == null;
  row.onclick = () => {
    if (busy || !snapshot || stale || editing) return;
    const input = node(options ? "select" : "input");
    input.id = "setting-" + key;
    input.setAttribute("aria-label", label);
    if (options) {
      if (!options.some(([v]) => v === original)) input.add(new Option(current, original));
      for (const [v, name] of options) input.add(new Option(name, v));
    } else {
      input.type = "number";
      input.inputMode = "numeric";
      input.min = key === "CAPTCHA_SECONDS" ? "15" : "1";
      input.max = key === "CAPTCHA_SECONDS" ? "240" : "99999";
      input.required = true;
    }
    input.value = original;
    input.oninput = updateEditor;
    editing = { input, key, original, current };
    element("editor").replaceChildren(input);
    if (!options) element("editor").append(node("small", "От " + input.min + " до " + input.max));
    element("confirm-title").textContent = label;
    element("context").textContent = snapshot.title;
    for (const id of ["problem", "confirm-note", "change"]) element(id).textContent = "";
    dialog.showModal();
    updateEditor();
    syncBack();
  };
  return row;
}

function updateEditor() {
  const { input, original } = editing;
  const invalidNumber = input.tagName !== "SELECT" && !/^\d{1,5}$/.test(input.value);
  const invalid = !input.validity.valid || invalidNumber;
  const disabled = busy || input.value === original || invalid;
  const hint = invalid ? "Введите целое число от " + input.min + " до " + input.max : "";
  input.setAttribute("aria-invalid", String(invalid));
  input.setAttribute("aria-describedby", "validation");
  element("validation").textContent = hint;
  const range = element("editor").querySelector("small");
  if (range) range.hidden = invalid;
  input.disabled = busy;
  element("editor").hidden = !!confirmation;
  element("cancel-setting").disabled = busy;
  confirmButton.disabled = disabled;
  confirmButton.textContent = busy ? "Подождите…" : confirmation ? "Подтвердить" :
    invalid ? "Проверьте значение" : disabled ? "Нет изменений" : "Далее";
  confirmButton.hidden = !!mainButton && !confirmation;
  if (mainButton) {
    if (confirmation) mainButton.hide();
    else {
      const dark = root.dataset.theme === "dark";
      mainButton.setParams({
        text: confirmButton.textContent, is_visible: true, is_active: !disabled,
        color: disabled ? (dark ? "#344155" : "#e0e5ec") : "#005fc9",
        text_color: disabled ? (dark ? "#dae3f0" : "#48576b") : "#ffffff"
      });
    }
  }
}

async function submit(native) {
  if (!dialog.open || busy || confirmButton.disabled || (native && confirmation)) return;
  const { input, key, current } = editing;
  const token = confirmation;
  busy = true;
  updateEditor();
  try {
    if (!token) {
      const preview = await writeSettings("preview", { key, value: input.value });
      confirmation = preview.token;
      element("confirm-title").textContent = preview.title;
      element("confirm-note").textContent = keepUnits(preview.note);
      element("change").textContent = current + " → " + (input.selectedOptions?.[0]?.text ?? input.value);
      element("problem").textContent = "";
      element("cancel-setting").disabled = false;
      element("cancel-setting").focus();
    } else {
      confirmation = undefined;
      const result = await writeSettings("confirm", { token });
      dialog.close();
      toast(result.message);
      await load();
      if (supports("6.1")) telegram.HapticFeedback?.notificationOccurred("success");
    }
  } catch (error) {
    if (error.status === 403 || error.status === 404) {
      dialog.close();
      deny();
    } else if (token) {
      dialog.close();
      toast(error.status ? error.message : "Результат не подтверждён. Проверьте настройку.");
      await load();
    } else {
      element("problem").textContent = error.status ? error.message : "Нет ответа. Попробуйте ещё раз.";
    }
  } finally {
    busy = false;
    if (dialog.open) updateEditor();
  }
}

async function writeSettings(operation, payload) {
  const response = await fetch("/miniapp/api/settings/" + operation, {
    method: "POST",
    headers: { "X-Telegram-Init-Data": telegram.initData, "Content-Type": "application/json" },
    body: JSON.stringify(payload),
    signal: AbortSignal.timeout?.(15000),
    cache: "no-store",
    redirect: "error",
  });
  const data = await response.json().catch(() => ({}));
  if (!response.ok) throw Object.assign(new Error(data.message || "Не удалось изменить настройку."), { status: response.status });
  if (operation === "preview" ? !data.token : !data.message) throw new Error();
  return data;
}

function renderHero(settings) {
  const state = settings.panic ? "panic" : stale || !settings.telegram ? "offline"
    : settings.observation ? "watch" : "active";
  const [label, note, mark] = {
    panic: ["Panic включён", "Автоматические санкции приостановлены.", "M120 45v40 M120 109v1"],
    watch: ["Режим наблюдения", "Автоматические санкции приостановлены.", "M105 55v45 M135 55v45"],
    offline: ["Нет связи", stale ? "Показан последний снимок." : "Telegram временно недоступен.", "M98 80h44"],
    active: ["Защита активна", "", "M91 80l19 19 41-45"],
  }[state];
  element("hero").dataset.state = state;
  element("mode").textContent = label;
  element("hero-note").textContent = note;
  element("mark").setAttribute("d", mark);
}

function render() {
  const { title, members, updated, settings, statistics, cleanup } = snapshot;
  const paused = settings.panic || settings.observation || !settings.telegram || stale;
  element("group-title").textContent = title;
  renderHero(settings);
  const size = members.split(" ", 1)[0];
  const metrics = [
    ["Участники", size === "UNKNOWN" ? "—" : size],
    ["Вступления · 24 ч", statistics.joins24h],
    ["Вступления · 7 д", statistics.joins7d],
    ["Прошли CAPTCHA · 7 д", statistics.passed],
    ["Не прошли CAPTCHA · 7 д", statistics.failed],
    ["Исключены при очистке · 7 д", statistics.removed],
  ];
  rows("metrics", metrics.map(([label, count]) => [label, count ?? "—"]));
  const { passed, failed } = statistics;
  if (Number.isFinite(passed) && Number.isFinite(failed) && passed + failed > 0) {
    for (const [index, count] of [[3, passed], [4, failed]]) {
      const meter = node("progress");
      meter.max = Math.max(passed, failed);
      meter.value = count;
      meter.setAttribute("aria-hidden", "true");
      element("metrics").children[index].append(meter);
    }
  }
  element("rules").replaceChildren(
    setting("CAPTCHA", "CAPTCHA", settings.captcha, toggleOptions,
      !settings.captcha ? "Выключена" : paused ? "На паузе" : "Включена"),
    setting("SPAM", "Антиспам", settings.spam, toggleOptions,
      !settings.spam ? "Выключен" : paused ? "На паузе" : "Включён"),
    setting("RAID", "Антирейд", settings.raid, toggleOptions, settings.raid ? "Включён" : "Выключен"),
    setting("CLEANUP_SCHEDULE", "Очистка", settings.cleanupSchedule, schedules,
      settings.cleanupSchedule === "-" ? "Без расписания" : undefined));
  const captchaStatus = !settings.captcha ? "Выключена" : paused ? "Приостановлена" : "Включена";
  rows("captcha", [["Состояние", captchaStatus], ["Время на ответ", settings.captchaSeconds + " с"],
    ["Без ответа", settings.captchaTimeout]]);
  element("cleanup-report").textContent = cleanup.report;
  rows("cleanup", [["Следующая проверка", settings.nextCleanup], ["Режим", settings.cleanupMode]]);
  element("protection-settings").replaceChildren(
    setting("OBSERVATION", "Режим наблюдения", settings.observation),
    setting("CAPTCHA", "CAPTCHA", settings.captcha),
    setting("CAPTCHA_SECONDS", "Время на ответ, секунды", settings.captchaSeconds, null),
    setting("CAPTCHA_TIMEOUT_KICK", "Исключение за молчание", settings.captchaTimeoutConfigured),
    setting("SPAM", "Антиспам", settings.spam),
    setting("AUTO_BAN", "Постоянные автобаны за спам", settings.autoBan));
  element("advanced-settings").replaceChildren(
    setting("ADVANCED_ENFORCE", "Санкции по расширенным правилам", settings.advancedConfigured),
    setting("RAID", "Антирейд", settings.raid),
    setting("PROBATION", "Испытательный срок", settings.probation),
    setting("EDITED_MESSAGES", "Правки сообщений", settings.edits),
    setting("LINKS", "Проверка ссылок", settings.links),
    setting("BLACKLIST", "Чёрный список", settings.blacklist),
    setting("REPORTS", "Приём жалоб", settings.reports));
  element("cleanup-settings").replaceChildren(
    setting("CLEANUP_SCHEDULE", "Расписание · " + settings.timezone, settings.cleanupSchedule, schedules),
    setting("CLEANUP_LIMIT", "Лимит исключений за запуск", settings.cleanupLimit, null));
  element("updated").textContent = "Обновлено " + updated + " · " + settings.timezone;
  renderJournal();
  renderJoins();
  dashboard.hidden = false;
  document.querySelector(".tabs").hidden = false;
}

function deny() {
  snapshot = undefined;
  dashboard.hidden = true;
  document.querySelector(".tabs").hidden = true;
  element("toast").hidden = true;
  feedback.hidden = false;
  feedback.textContent = "Панель доступна владельцу. Откройте её заново через /admin.";
  syncBack();
}

async function load() {
  if (!telegram?.initData) {
    feedback.textContent = "Откройте панель через /admin в личном чате с ботом.";
    refresh.hidden = true;
    return;
  }
  refresh.disabled = true;
  feedback.hidden = false;
  feedback.textContent = snapshot ? "Обновляем данные…" : "Загружаем состояние группы…";
  dashboard.inert = true;
  document.querySelector(".tabs").inert = true;
  root.classList.add("loading");
  try {
    const response = await fetch("/miniapp/api/snapshot", {
      method: "POST",
      headers: { "X-Telegram-Init-Data": telegram.initData },
      cache: "no-store",
      redirect: "error",
      signal: AbortSignal.timeout?.(15000),
    });
    if ([403, 404].includes(response.status)) return deny();
    if (!response.ok) throw new Error();
    const next = await response.json();
    if (!next?.settings || !next.statistics || !next.cleanup || typeof next.members !== "string"
        || !Array.isArray(next.journal) || !Array.isArray(next.joins)
        || ["telegram", "panic", "observation"].some(key => typeof next.settings[key] !== "boolean")) {
      throw new Error();
    }
    snapshot = next;
    stale = false;
    render();
    feedback.hidden = true;
    syncBack();
  } catch {
    stale = true;
    feedback.textContent = snapshot ? "Данные устарели. Обновите панель перед изменениями."
      : "Не удалось загрузить данные. Нажмите «Обновить».";
    if (snapshot) render();
  } finally {
    refresh.disabled = false;
    dashboard.inert = false;
    document.querySelector(".tabs").inert = false;
    root.classList.remove("loading");
  }
}

function syncBack() {
  if (!backButton) return;
  if (dialog.open || (!dashboard.hidden && tab !== "overview")) backButton.show();
  else backButton.hide();
}

function navigate(target) {
  const section = element(target).closest("section");
  tab = section.id;
  for (const button of tabButtons) {
    const selected = button.dataset.tab === tab;
    element(button.dataset.tab).hidden = !selected;
    if (selected) button.setAttribute("aria-current", "true");
    else button.removeAttribute("aria-current");
  }
  if (target === tab) document.querySelector(".shell").scrollTop = 0;
  else {
    element(target).focus({preventScroll: true});
    element(target).scrollIntoView();
  }
  syncBack();
}

function theme() {
  root.dataset.theme = telegram?.colorScheme ?? (matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light");
  const accent = telegram?.themeParams?.button_color;
  if (/^#[0-9a-f]{6}$/i.test(accent)) root.style.setProperty("--theme", accent);
  else root.style.removeProperty("--theme");
  if (editing && dialog.open) updateEditor();
}

function viewport() {
  if (telegram?.viewportStableHeight > 0) {
    root.style.setProperty("--stable-height", telegram.viewportStableHeight + "px");
  }
}

function fullscreenState() {
  const full = telegram.isFullscreen;
  const button = element("fullscreen");
  button.setAttribute("aria-label", full ? "Выйти из полноэкранного режима" : "На весь экран");
  button.replaceChildren(icon(full ? "Minimize" : "Maximize"));
}

for (const item of document.querySelectorAll("[data-icon]")) item.prepend(icon(item.dataset.icon));
for (const button of document.querySelectorAll("[data-tab],[data-go]")) {
  button.onclick = () => {
    if (button.dataset.go === "journal") selectFilter("all");
    navigate(button.dataset.tab ?? button.dataset.go);
  };
}
function selectFilter(value) {
  filter = value;
  for (const item of filterButtons) item.setAttribute("aria-pressed", item.dataset.filter === filter);
  if (snapshot) renderJournal();
}
for (const button of filterButtons) button.onclick = () => selectFilter(button.dataset.filter);
refresh.addEventListener("click", load);
dialog.oncancel = event => { if (busy) event.preventDefault(); };
dialog.onclose = () => {
  element("editor").replaceChildren();
  editing = confirmation = undefined;
  if (mainButton) mainButton.hide();
  syncBack();
};
element("cancel-setting").onclick = () => dialog.close();
confirmButton.onclick = () => submit(false);
if (mainButton) mainButton.onClick(() => submit(true));
if (backButton) backButton.onClick(() => {
  if (busy || refresh.disabled) return;
  if (dialog.open) dialog.close();
  else navigate("overview");
});
theme();
telegram?.onEvent?.("themeChanged", theme);
viewport();
telegram?.onEvent?.("viewportChanged", viewport);
if (supports("8.0") && telegram.requestFullscreen) {
  element("fullscreen").hidden = false;
  element("fullscreen").onclick = () => telegram.isFullscreen ? telegram.exitFullscreen() : telegram.requestFullscreen();
  telegram.onEvent("fullscreenChanged", fullscreenState);
  telegram.onEvent("fullscreenFailed", () => toast("Полноэкранный режим недоступен"));
  fullscreenState();
}
telegram?.ready();
telegram?.expand();
load();
