"use strict";

const telegram = window.Telegram?.WebApp;
const element = (id) => document.getElementById(id);
const dashboard = element("dashboard");
const feedback = element("feedback");
const refresh = element("refresh");
const tabButtons = [...document.querySelectorAll("[data-tab]")];
const filterButtons = [...document.querySelectorAll("[data-filter]")];
const enabled = (value) => value ? "Включено" : "Выключено";
const secondsFormat = new Intl.NumberFormat("ru-RU", { maximumFractionDigits: 2 });
let snapshot;
let filter = "all";
let confirmation;
const dialog = element("settings-confirm");
const confirmButton = element("save-setting");
const toggleOptions = [["false", "Выключено"], ["true", "Включено"]];
const schedules = [["-", "Выключено"], ["0 0 4 * * *", "Каждый день в 04:00"], ["0 0 6 * * *", "Каждый день в 06:00"],
  ["0 0 4 * * MON", "По понедельникам в 04:00"]];

function node(tag, value, className) {
  const result = document.createElement(tag);
  if (value !== undefined) result.textContent = value;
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

function renderJournal() {
  const matching = snapshot.journal.filter((event) => filter === "all" || event.category === filter);
  element("events").replaceChildren(...matching.map((event) => {
    const item = node("li");
    const summary = node("div");
    summary.append(node("strong", event.label));
    if (event.status) summary.append(node("span", event.status, "event-meta"));
    item.append(summary, node("span", event.time, "event-time"));
    return item;
  }));
  if (!matching.length) element("events").append(node("li", "В этом разделе пока нет событий."));
}

function renderJoins() {
  const joins = snapshot.joins ?? [];
  element("join-events").replaceChildren(...joins.map((join) => {
    const card = node("article", undefined, "card");
    const heading = node("div", undefined, "join-heading");
    heading.append(node("strong", "Участник " + join.user), node("span", join.time, "event-time"));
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

function setting(key, label, value, options = toggleOptions) {
  const field = node("div", undefined, "setting-row");
  const id = "setting-" + key;
  const caption = node("label", label);
  caption.htmlFor = id;
  const input = node(options ? "select" : "input");
  input.id = id;
  const original = String(value);
  if (options) {
    if (!options.some(([choice]) => choice === original)) {
      input.append(node("option", "Текущее расписание"));
      input.lastChild.value = original;
      input.lastChild.disabled = true;
    }
    for (const [choice, name] of options) {
      const option = node("option", name);
      option.value = choice;
      input.append(option);
    }
  } else {
    input.type = "number";
    input.min = key === "CAPTCHA_SECONDS" ? "15" : "1";
    if (key === "CAPTCHA_SECONDS") input.max = "240";
    input.step = "1";
    input.required = true;
  }
  input.value = original;
  const apply = node("button", "Применить", "apply-setting");
  apply.type = "button";
  apply.disabled = true;
  input.addEventListener("input", () => { apply.disabled = input.value === original || !input.validity.valid; });
  apply.addEventListener("click", async () => {
    apply.disabled = true;
    showSettingsFeedback("");
    try {
      const preview = await writeSettings("preview", { key, value: input.value });
      confirmation = preview.token;
      element("confirm-title").textContent = preview.title;
      element("confirm-note").textContent = preview.note;
      if (!dialog.open) dialog.showModal();
    } catch (error) {
      showSettingsFeedback(error.message);
    } finally {
      apply.disabled = input.value === original || !input.validity.valid;
    }
  });
  field.append(caption, input, apply);
  return field;
}

function showSettingsFeedback(value) {
  const feedback = element("settings-feedback");
  feedback.textContent = value;
  feedback.hidden = !value;
}

async function writeSettings(operation, payload) {
  const response = await fetch("/miniapp/api/settings/" + operation, {
    method: "POST",
    headers: { "X-Telegram-Init-Data": telegram.initData, "Content-Type": "application/json" },
    body: JSON.stringify(payload),
    cache: "no-store",
    redirect: "error",
  });
  const data = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(data.message || "Не удалось изменить настройку. Открой панель заново.");
  return data;
}

function render() {
  const { title, members, updated, settings, statistics, cleanup } = snapshot;
  const paused = settings.panic || settings.observation || !settings.telegram;
  const mode = settings.panic ? "Panic включён" : settings.observation ? "Режим наблюдения"
    : settings.telegram ? "Активная защита" : "Ожидает Telegram";
  element("group-title").textContent = title;
  element("mode").textContent = mode;
  element("hero").dataset.paused = paused;
  element("hero-note").textContent = settings.observation ? "Автоматические действия по CAPTCHA и спаму приостановлены."
    : settings.panic ? "Автоматические санкции приостановлены."
    : settings.telegram ? "CAPTCHA и антиспам работают по настройкам этой группы." : "Последние данные сохранены. Связь с Telegram временно недоступна.";
  const size = members.split(" ", 1)[0];
  const values = [
    ["Участники", size === "UNKNOWN" ? "—" : size],
    ["Вступления · 24 ч", statistics.joins24h],
    ["Прошли CAPTCHA · 7 д", statistics.passed],
    ["Исключены при очистке · 7 д", statistics.removed],
  ];
  element("metrics").replaceChildren(...values.map(([label, value]) => {
    const card = node("div", undefined, "metric");
    card.append(node("strong", value), node("span", label));
    return card;
  }));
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
}

function message(text) {
  feedback.textContent = text;
  feedback.hidden = !text;
}

async function load() {
  if (!telegram?.initData) {
    message("Открой панель кнопкой из команды /admin в личном чате с ботом.");
    return;
  }
  refresh.disabled = true;
  message(snapshot ? "Обновляем данные…" : "Загружаем состояние группы…");
  try {
    const response = await fetch("/miniapp/api/snapshot", {
      method: "POST",
      headers: { "X-Telegram-Init-Data": telegram.initData },
      cache: "no-store",
      redirect: "error",
    });
    if (response.status === 403 || response.status === 404) {
      snapshot = undefined;
      dashboard.hidden = true;
      message("Панель доступна владельцу. Если открывал её давно, закрой окно и снова вызови /admin.");
      return;
    }
    if (!response.ok) throw new Error("snapshot unavailable");
    snapshot = await response.json();
    render();
    message("");
  } catch {
    message(snapshot ? "Не удалось обновить данные. Ниже последний загруженный снимок." : "Не удалось загрузить данные. Попробуй ещё раз.");
  } finally {
    refresh.disabled = false;
  }
}

for (const button of tabButtons) {
  button.addEventListener("click", () => {
    for (const tab of tabButtons) {
      const current = tab === button;
      element(tab.dataset.tab).hidden = !current;
      if (current) tab.setAttribute("aria-current", "true");
      else tab.removeAttribute("aria-current");
    }
  });
}
for (const button of filterButtons) {
  button.addEventListener("click", () => {
    filter = button.dataset.filter;
    for (const item of filterButtons) item.setAttribute("aria-pressed", item === button);
    if (snapshot) renderJournal();
  });
}
refresh.addEventListener("click", load);
element("cancel-setting").addEventListener("click", () => dialog.close());
dialog.addEventListener("close", () => { confirmation = undefined; });
confirmButton.addEventListener("click", async () => {
  const token = confirmation;
  if (!token || confirmButton.disabled) return;
  confirmButton.disabled = true;
  try {
    const result = await writeSettings("confirm", { token });
    dialog.close();
    await load();
    showSettingsFeedback(result.message);
  } catch (error) {
    dialog.close();
    showSettingsFeedback(error.message || "Не удалось подтвердить изменение.");
  } finally {
    confirmButton.disabled = false;
  }
});
telegram?.ready();
telegram?.expand();
load();
