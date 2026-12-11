package org.telegramantibot.admin;

import static org.telegramantibot.admin.AdminPreferences.Key.*;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.server.ResponseStatusException;
import org.telegramantibot.cleanup.DeletedAccountCleanupService;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.moderation.AdvancedProtection;
import org.telegramantibot.moderation.ModerationGuard;

@Controller
@RequestMapping("/miniapp")
public class MiniAppController {
    record Settings(boolean captcha, int captchaSeconds, String captchaTimeout, boolean spam, boolean autoBan,
                    boolean observation, boolean panic, boolean advanced, boolean telegram, boolean raid,
                    boolean probation, boolean edits, boolean links, boolean blacklist, boolean reports, String cleanupMode,
                    int cleanupLimit, String nextCleanup, String timezone, String cleanupSchedule,
                    boolean captchaTimeoutConfigured, boolean advancedConfigured) {}
    record Event(String time, String category, String label, String status) {}
    record Join(String time, String user, Integer seconds, String delivery, String answer, String outcome, String reason,
                BigDecimal kickedAfterSeconds) {}
    record Snapshot(String title, String members, String updated, Settings settings, PanelQueries.Statistics statistics,
                    PanelQueries.CleanupInfo cleanup, List<Event> journal, List<Join> joins) {}
    record Edit(String key, String value) {}
    record Confirm(String token) {}
    record Preview(String token, String title, String note) {}
    record Result(String message) {}
    private record Pending(String token, String session, long actor, long chat, Key key, String value, Instant expires) {}

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd.MM HH:mm");
    private static final Map<Key, String> EDITABLE = Map.ofEntries(
            Map.entry(CAPTCHA, "CAPTCHA"), Map.entry(CAPTCHA_SECONDS, "Время на ответ"),
            Map.entry(CAPTCHA_TIMEOUT_KICK, "Исключение за молчание"), Map.entry(SPAM, "Антиспам"),
            Map.entry(AUTO_BAN, "Постоянные автобаны за спам"), Map.entry(OBSERVATION, "Режим наблюдения"),
            Map.entry(ADVANCED_ENFORCE, "Санкции по расширенным правилам"), Map.entry(RAID, "Антирейд"),
            Map.entry(PROBATION, "Испытательный срок"), Map.entry(EDITED_MESSAGES, "Правки сообщений"),
            Map.entry(LINKS, "Проверка ссылок"), Map.entry(BLACKLIST, "Чёрный список"),
            Map.entry(REPORTS, "Приём жалоб"), Map.entry(CLEANUP_LIMIT, "Лимит исключений"),
            Map.entry(CLEANUP_SCHEDULE, "Расписание очистки"));
    private final AtomicReference<Pending> pending = new AtomicReference<>();
    private final AdminMiniApp app;
    private final PanelQueries data;
    private final ModerationGuard guard;
    private final AdminPreferences preferences;
    private final AdvancedProtection advanced;
    private final DeletedAccountCleanupService cleanup;
    private final Clock clock;
    private final ZoneId zone;
    private final OwnerOperations operations;

    public MiniAppController(AdminMiniApp app, PanelQueries data, ModerationGuard guard, AdminPreferences preferences,
                             AdvancedProtection advanced, DeletedAccountCleanupService cleanup, Clock clock,
                             OwnerOperations operations,
                             @Value("${cleanup.zone}") String zone) {
        this.app = app;
        this.data = data;
        this.guard = guard;
        this.preferences = preferences;
        this.advanced = advanced;
        this.cleanup = cleanup;
        this.clock = clock;
        this.operations = operations;
        this.zone = ZoneId.of(zone);
    }

    @PostMapping("/api/settings/preview")
    public ResponseEntity<?> preview(@RequestHeader(name = "X-Telegram-Init-Data", required = false) String initData,
                                     @RequestBody Edit edit) {
        if (!app.authorizes(initData)) return result(HttpStatus.FORBIDDEN, "Откройте свежую панель через /admin.");
        Key key = edit == null ? null : EDITABLE.keySet().stream()
                .filter(item -> item.name().equals(edit.key())).findFirst().orElse(null);
        if (key == null || !validValue(key, edit.value())) {
            return result(HttpStatus.BAD_REQUEST, "Этот параметр или значение недоступны.");
        }
        String token = UUID.randomUUID().toString();
        pending.set(new Pending(token, app.sessionTag(initData), app.actor(), app.chat(), key, edit.value(),
                clock.instant().plusSeconds(120)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Preview(token, EDITABLE.get(key), editNote(key, edit.value())));
    }

    @PostMapping("/api/settings/confirm")
    public ResponseEntity<Result> confirm(@RequestHeader(name = "X-Telegram-Init-Data", required = false) String initData,
                                          @RequestBody Confirm confirm) {
        if (!app.authorizes(initData)) return result(HttpStatus.FORBIDDEN, "Откройте свежую панель через /admin.");
        Pending edit = pending.get();
        if (confirm == null || edit == null || !edit.token().equals(confirm.token()) || !edit.session().equals(app.sessionTag(initData))
                || edit.actor() != app.actor() || edit.chat() != app.chat() || !clock.instant().isBefore(edit.expires())
                || !pending.compareAndSet(edit, null)) {
            return result(HttpStatus.CONFLICT, "Подтверждение устарело. Откройте настройку заново.");
        }
        try {
            operations.setting(edit.actor(), edit.chat(), edit.key(), edit.value());
            return result(HttpStatus.OK, "Настройка сохранена.");
        } catch (OwnerOperations.Rejected rejected) {
            return result(HttpStatus.CONFLICT, rejected.getMessage());
        } catch (org.telegramantibot.telegram.TelegramException unavailable) {
            return result(HttpStatus.SERVICE_UNAVAILABLE, "Telegram не подтвердил права бота. Обновите панель и повторите.");
        }
    }

    private static ResponseEntity<Result> result(HttpStatus status, String message) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(new Result(message));
    }

    private static boolean validValue(Key key, String value) {
        if (value == null || value.length() > 40) return false;
        return switch (key) {
            case CAPTCHA_SECONDS, CLEANUP_LIMIT -> value.matches("[0-9]{1,5}");
            case CLEANUP_SCHEDULE -> OwnerOperations.SCHEDULES.contains(value);
            default -> "true".equals(value) || "false".equals(value);
        };
    }

    private static String editNote(Key key, String value) {
        return switch (key) {
            case OBSERVATION -> "true".equals(value) ? "Автоматические санкции будут приостановлены, очистка перейдёт в режим проверки."
                    : "Настроенные санкции и реальные плановые исключения смогут возобновиться.";
            case AUTO_BAN -> "true".equals(value) ? "Бот сможет бессрочно блокировать участников за подтверждённый спам."
                    : "Бессрочные автоматические блокировки за спам отключатся.";
            case CAPTCHA_TIMEOUT_KICK -> "true".equals(value) ? "Бот сможет исключать новичков, которые не ответили на доставленную CAPTCHA."
                    : "Молчание после CAPTCHA перестанет приводить к исключению.";
            case ADVANCED_ENFORCE -> "true".equals(value) ? "Разрешённые правила смогут применять настроенные санкции."
                    : "Расширенные правила будут только записывать срабатывания.";
            case CLEANUP_SCHEDULE -> "-".equals(value) ? "Плановая очистка будет отключена."
                    : "По выбранному расписанию бот сможет исключать подтверждённые удалённые аккаунты, если это разрешено.";
            case CLEANUP_LIMIT -> "Новый предел исключений за один запуск — " + value + ".";
            case CAPTCHA_SECONDS -> "Новое время на ответ — " + value + " с.";
            case SPAM -> "true".equals(value) ? "Антиспам сможет применять настроенные ограничения."
                    : "Антиспам и постоянные автобаны за спам отключатся.";
            default -> "true".equals(value) ? "Включить эту настройку?" : "Выключить эту настройку?";
        };
    }

    @GetMapping({"", "/"})
    public String page() {
        if (!app.available()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return "forward:/miniapp/index.html";
    }

    @PostMapping("/api/snapshot")
    public ResponseEntity<Snapshot> snapshot(@RequestHeader(name = "X-Telegram-Init-Data", required = false) String initData) {
        if (!app.available()) return ResponseEntity.notFound().cacheControl(CacheControl.noStore()).build();
        if (!app.authorizes(initData)) return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .cacheControl(CacheControl.noStore()).build();

        long chat = app.chat();
        ZonedDateTime now = ZonedDateTime.now(clock.withZone(zone));
        var snapshot = new Snapshot(data.title(chat), data.memberCount(chat), DATE.format(now), settings(chat, now),
                data.statistics(chat, 7), data.cleanup(chat),
                data.journalEntries(chat, "mini", 35, 0).stream().map(MiniAppController::describe).toList(),
                data.recentJoins(chat).stream().map(MiniAppController::describeJoin).toList());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(snapshot);
    }

    static Join describeJoin(PanelQueries.JoinEvidence evidence) {
        String state = evidence.challenge() == null ? "" : evidence.challenge();
        String trace = evidence.reason() == null ? "" : evidence.reason();
        boolean pending = ("PENDING".equals(state) || "FAILED".equals(state)) && evidence.finish() == null
                && (evidence.delivered() || "READY".equals(evidence.prompt()));
        String delivery = evidence.delivered() ? "Доставлена" : pending && "READY".equals(evidence.prompt()) ? "В очереди"
                : state.isEmpty() ? "Нет записи о доставке" : "Доставка не подтверждена";
        String answer = "PASSED".equals(state) ? "Верный ответ" : evidence.wrong() || "FAILED".equals(state) ? "Неверный ответ"
                : evidence.silent() ? "Ответа не было" : pending && evidence.delivered() ? "Ожидает ответа" : "Нет данных";
        String outcome = "EXPIRED".equals(state) ? "Исключение не подтверждено" : "Без исключения";
        String reason;
        if ("KICK".equals(evidence.sanction())) {
            outcome = "Исключён за молчание";
            answer = "Ответа не было";
            reason = "Telegram подтвердил исключение.";
        } else if ("CAPTCHA_TIMEOUT".equals(evidence.sanction())) {
            outcome = "Временно заблокирован";
            answer = "Неверный ответ";
            reason = "Telegram подтвердил блокировку на 90 секунд.";
        } else if ("PASSED".equals(state)) {
            reason = "Новичок прошёл проверку.";
        } else if (pending || "READY".equals(evidence.finish())) {
            outcome = "Проверка продолжается";
            reason = pending ? "Бот ещё ждёт окончания проверки." : "Обработка результата в очереди.";
        } else if ("FAILED".equals(evidence.finish())) {
            outcome = "Исключение не подтверждено";
            reason = "Операция завершилась ошибкой.";
        } else {
            reason = switch (trace) {
                case "OBSERVATION" -> "В момент проверки действовал режим наблюдения.";
                case "PANIC" -> "Автоматические санкции были приостановлены через Panic.";
                case "TRUSTED" -> "Участник был в списке доверенных или являлся владельцем.";
                case "DISABLED" -> "CAPTCHA была выключена.";
                case "STALE_JOIN" -> "Событие вступления обработано слишком поздно для выдачи CAPTCHA.";
                case "PROMPT_WINDOW_ENDED" -> "К моменту отправки осталось слишком мало времени для ответа.";
                case "AUTOMATIC_OFF" -> "Автоматическое действие было недоступно.";
                case "CHECK_ALREADY_OPEN" -> "Для участника уже была открыта проверка.";
                case "REQUEST_FLOW" -> "Вступление через заявку. Отдельная CAPTCHA в группе не запускалась.";
                case "INELIGIBLE" -> "Этому вступлению групповая CAPTCHA не назначалась.";
                case "TELEGRAM_UNAVAILABLE" -> "Связь с Telegram была недоступна к моменту обработки.";
                case "TIMEOUT_OFF" -> "Исключение за молчание было выключено.";
                case "MEMBERSHIP_CHANGED" -> "Статус участника изменился до завершения проверки.";
                case "RIGHTS_MISSING" -> "Боту не хватило прав ограничивать участников.";
                case "ALREADY_LEFT" -> "Участник уже покинул группу.";
                case "PROTECTED" -> "Telegram вернул статус, защищённый от действий бота.";
                case "MUTE_CHANGED" -> "Записанное ботом ограничение участника изменилось или истекло.";
                case "ACTION_WINDOW_ENDED" -> "Срок безопасного выполнения действия истёк.";
                default -> "FAILED".equals(evidence.prompt()) ? "Не удалось отправить CAPTCHA."
                        : "SKIPPED".equals(evidence.prompt()) ? "Бот пропустил отправку. Точная причина не записана."
                        : "Точная причина не записана.";
            };
        }
        return new Join(evidence.time(), evidence.user(), evidence.seconds(), delivery, answer, outcome, reason,
                evidence.kickedAfterSeconds());
    }

    private Settings settings(long chat, ZonedDateTime now) {
        boolean observation = guard.observation(chat);
        boolean panic = guard.panic(chat);
        boolean telegram = guard.telegramAvailable();
        boolean actions = !observation && !panic && telegram;
        boolean captcha = guard.captchaEnabled(chat);
        boolean scheduled = cleanup.configured() && guard.cleanupEnabled(chat);
        String cron = preferences.cleanupCron(chat);
        var next = !scheduled || "-".equals(cron) ? null : CronExpression.parse(cron).next(now);
        String timeout = !captcha || !guard.captchaTimeoutKickEnabled(chat) ? "Выключено"
                : actions ? "Автоматическое исключение" : "Приостановлено";
        String cleanupMode = next == null ? "Расписание выключено"
                : cleanup.dryRun(chat) || !telegram ? "Проверка без исключений" : "Исключение подтверждённых аккаунтов";
        return new Settings(captcha, guard.captchaSeconds(chat), timeout, guard.spamEnabled(chat), guard.spamBanEnabled(chat),
                observation, panic, actions && advanced.enforces(chat), telegram,
                preferences.flag(chat, RAID, false), preferences.flag(chat, PROBATION, false),
                preferences.flag(chat, EDITED_MESSAGES, false), preferences.flag(chat, LINKS, false),
                preferences.flag(chat, BLACKLIST, false), preferences.flag(chat, REPORTS, false),
                cleanupMode, cleanup.actionLimit(chat),
                next == null ? "—" : DATE.format(next), zone.getId(), cron,
                preferences.flag(chat, CAPTCHA_TIMEOUT_KICK, false), preferences.flag(chat, ADVANCED_ENFORCE, false));
    }

    private static Event describe(PanelQueries.JournalEntry entry) {
        String status = switch (entry.detail()) {
            case "DONE" -> "Выполнено";
            case "SKIPPED" -> "Пропущено";
            case "FAILED" -> "Ошибка";
            case "READY" -> "В очереди";
            default -> "";
        };
        return switch (entry.kind()) {
            case "CAPTCHA_PROMPT" -> new Event(entry.time(), "captcha", "Отправка CAPTCHA", status);
            case "CAPTCHA_MUTE" -> new Event(entry.time(), "captcha", "Ограничение до ответа", status);
            case "CAPTCHA_FINISH" -> new Event(entry.time(), "captcha", "Завершение проверки", status);
            case "CAPTCHA_PASSED" -> new Event(entry.time(), "captcha", "CAPTCHA успешно пройдена", "");
            case "CAPTCHA_KICK" -> new Event(entry.time(), "captcha", "Исключение за молчание", "");
            case "CAPTCHA_BAN" -> new Event(entry.time(), "captcha", "Блокировка за неверный ответ", "");
            case "SPAM_FLAG" -> new Event(entry.time(), "spam", "Обнаружен спам", "");
            case "SPAM_MUTE" -> new Event(entry.time(), "spam", "Ограничение за спам", status);
            case "SPAM_BAN" -> new Event(entry.time(), "spam", "Блокировка за спам", status);
            case "BAN" -> new Event(entry.time(), "settings", "Ручная блокировка", "");
            case "UNBAN" -> new Event(entry.time(), "settings", "Снятие блокировки", "");
            case "CLEANUP" -> new Event(entry.time(), "cleanup", "Проверка удалённых аккаунтов",
                    entry.detail().startsWith("COMPLETED ") ? "Завершено" : "См. отчёт");
            case "PANIC" -> new Event(entry.time(), "settings", "Режим Panic", "ON".equals(entry.detail()) ? "Включён" : "Выключен");
            case "API_ERROR" -> new Event(entry.time(), "settings", "Ошибка связи с Telegram", "");
            default -> new Event(entry.time(), "settings", "Обновлены настройки защиты", "");
        };
    }
}
