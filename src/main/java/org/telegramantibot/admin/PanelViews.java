package org.telegramantibot.admin;

import static org.telegramantibot.admin.AdminPreferences.Key.*;

import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.admin.PanelStore.Button;
import org.telegramantibot.cleanup.DeletedAccountCleanupService;
import org.telegramantibot.config.SpamSettings;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.moderation.ModerationGuard;

@Component
public class PanelViews {
    record View(String text, String input, List<List<Button>> keys) {}

    private final TelegramSettings telegram;
    private final ModerationGuard guard;
    private final DeletedAccountCleanupService cleanup;
    private final AdminPreferences prefs;
    private final PanelQueries data;
    private final SpamSettings spam;
    private final AdvancedViews advanced;

    public PanelViews(TelegramSettings telegram, ModerationGuard guard, DeletedAccountCleanupService cleanup,
                      AdminPreferences prefs, PanelQueries data, SpamSettings spam, AdvancedViews advanced) {
        this.telegram = telegram;
        this.guard = guard;
        this.cleanup = cleanup;
        this.prefs = prefs;
        this.data = data;
        this.spam = spam;
        this.advanced = advanced;
    }

    View screen(long group, String screen, String arg) {
        if (group == 0) {
            return groups();
        }
        return switch (screen) {
            case "home" -> home(group);
            case "groups" -> groups();
            case "overview" -> overview(group);
            case "stats" -> stats(group, Integer.parseInt(arg));
            case "protect" -> protection(group);
            case "captcha_seconds" -> view("⏱ Время CAPTCHA", row(set("60 секунд", CAPTCHA_SECONDS, "60"),
                    set("90 секунд", CAPTCHA_SECONDS, "90")), row(set("120 секунд", CAPTCHA_SECONDS, "120"),
                    set("180 секунд", CAPTCHA_SECONDS, "180")), nav("protect"));
            case "cleanup" -> cleanup(group);
            case "cleanup_history" -> view("📜 История очистки\n" + history(group, 10), nav("cleanup"));
            case "cleanup_last" -> view("📊 Последний запуск\n" + data.cleanup(group).report(),
                    row(button("🔄 Обновить", "cleanup_last"), button("⬅️ Назад", "cleanup")), row(button("🏠 Главное меню", "home")));
            case "schedules" -> view("⏰ Расписание очистки по Минску",
                    row(set("Выключено", CLEANUP_SCHEDULE, "-")),
                    row(set("Ежедневно 04:00", CLEANUP_SCHEDULE, "0 0 4 * * *")),
                    row(set("Ежедневно 06:00", CLEANUP_SCHEDULE, "0 0 6 * * *")),
                    row(set("Понедельник 04:00", CLEANUP_SCHEDULE, "0 0 4 * * MON")), nav("cleanup"));
            case "members" -> members();
            case "member" -> member(group, Long.parseLong(arg));
            case "journal" -> journal(group, arg);
            case "settings" -> settings(group);
            case "notifications" -> notifications();
            case "diagnostics" -> view("🔎 Диагностика\n" + data.version() + "\nПриём обновлений: "
                    + (guard.telegramAvailable() ? "OK" : "UNKNOWN") + "\nMTProto: " + data.cleanup(group).status(),
                    row(button("Проверить Telegram API", "telegram_probe"), button("Проверить MTProto (dry-run)", "dry")), nav("settings"));
            default -> advanced.screen(group, screen, arg).orElseGet(() -> home(group));
        };
    }

    private View home(long chat) {
        return view("🛡 Telegram AntiBot Moderator\n" + data.title(chat) + "\nУчастников: " + data.memberCount(chat)
                        + "\n\n" + protectionStatus(chat) + "\n" + advanced.enforcementLabel(chat)
                        + "\n\n" + advanced.dashboard(chat) + "\nОчистка: " + schedule(chat),
                row(button("🛡 Защита", "protect"), button("🚩 Жалобы", "reports")),
                row(button("👥 Участники", "members"), button("🧹 Очистка", "cleanup")),
                row(button("📊 Статистика", "stats", "1"), button("📋 Журнал и состояние", "overview")),
                row(button("⚙️ Настройки", "settings"), button("🔄 Обновить", "home")),
                row(button(guard.panic(chat) ? "Возобновить санкции" : "Приостановить санкции",
                        guard.panic(chat) ? "preview_panic" : "panic_on")),
                row(button("Выбрать группу", "groups"), button("Закрыть", "close")));
    }

    private View overview(long chat) {
        return view("📋 Журнал и состояние\n" + data.title(chat) + "\n" + advanced.dashboard(chat),
                row(button("📊 Статистика", "stats", "1"), button("📋 Журнал", "journal", "all,0")),
                row(button("💾 Резервные копии", "backup"), button("🔎 Диагностика", "diagnostics")), nav("home"));
    }

    private View groups() {
        List<List<Button>> rows = new ArrayList<>();
        telegram.chatIds().stream().filter(id -> id < 0).sorted().forEach(id ->
                rows.add(row(button(data.title(id), "select", Long.toString(id)))));
        return new View(rows.isEmpty() ? "Разрешённых групп нет." : "👥 Выберите разрешённую группу", null, rows);
    }

    private View stats(long chat, int days) {
        return view("📊 Статистика за " + (days == 1 ? "24 часа" : days + " дней") + "\n" + data.title(chat)
                        + "\n\n" + data.stats(chat, days),
                row(button((days == 1 ? "• " : "") + "24 часа", "stats", "1"),
                        button((days == 7 ? "• " : "") + "7 дней", "stats", "7")),
                row(button((days == 30 ? "• " : "") + "30 дней", "stats", "30"),
                        button("🔄 Обновить", "stats", Integer.toString(days))), nav("home"));
    }

    private View protection(long chat) {
        boolean enabled = guard.captchaEnabled(chat);
        boolean timeout = guard.captchaTimeoutKickEnabled(chat);
        return view("🛡 Защита\n" + data.title(chat) + "\n" + protectionStatus(chat) + "\n\n⏱ CAPTCHA " + guard.captchaSeconds(chat)
                        + " с · лимит сообщений " + rate(chat) + " за " + spam.rateSeconds() + " с\n"
                        + (enabled ? "Верный ответ — снимает ограничение\nНеверный — временный бан на 90 с\nБез ответа — "
                                + (timeout ? "исключение с возможностью вернуться" : "снимает ограничение по таймеру") + "\n" : "")
                        + advanced.enforcementLabel(chat),
                row(toggle("CAPTCHA", CAPTCHA, enabled), toggle("Антиспам", SPAM, guard.spamEnabled(chat))),
                row(toggle("Исключение за молчание", CAPTCHA_TIMEOUT_KICK, timeout)),
                row(toggle("Автобан", AUTO_BAN, guard.spamBanEnabled(chat)), toggle("Наблюдение", OBSERVATION, guard.observation(chat))),
                row(button("⏱ Время CAPTCHA", "captcha_seconds"), button("📨 Лимит сообщений", "input", "RATE_COUNT")),
                row(toggle("Правки сообщений", EDITED_MESSAGES, prefs.flag(chat, EDITED_MESSAGES, false)),
                        toggle("Действия по новым правилам", ADVANCED_ENFORCE, prefs.flag(chat, ADVANCED_ENFORCE, false))),
                row(button("🚨 Антирейд", "raid"), button("👤 Новички", "probation")),
                row(button("🔗 Ссылки", "links"), button("🚫 Чёрный список", "rules")),
                row(button("Запрещённые домены антиспама", "input", "DENIED_HOSTS")), row(button("🏠 Главное меню", "home")));
    }

    private View cleanup(long chat) {
        var status = data.cleanup(chat);
        return view("🧹 Удалённые аккаунты\n" + data.title(chat) + "\nДоступ к участникам: " + PanelQueries.healthLabel(status.status())
                        + "\nРасписание: " + schedule(chat) + " (Минск)\n"
                        + (cleanup.dryRun(chat) ? "Доступна проверка без удаления" : "До " + cleanup.actionLimit(chat) + " исключений за запуск")
                        + "\n\n" + status.report(),
                row(button("Проверить без удаления", "dry")),
                row(button("Исключить подтверждённые аккаунты", "preview_cleanup")),
                row(button("Последний отчёт", "cleanup_last"), button("История очисток", "cleanup_history")),
                row(button("⏰ Расписание", "schedules"), button("Лимит удаления", "input", "CLEANUP_LIMIT")),
                row(button("🔄 Обновить", "cleanup"), button("🏠 Главное меню", "home")));
    }

    private View members() {
        return view("👥 Участники\nПоиск по числовому Telegram User ID.",
                row(button("🔎 Найти участника", "input", "member")),
                row(button("🚫 Заблокировать", "input", "ban"), button("♻️ Разблокировать", "input", "unban")),
                row(button("🔓 История и отмена санкций", "sanctions")),
                row(button("🏠 Главное меню", "home")));
    }

    private View member(long chat, long id) {
        String argument = Long.toString(id);
        return view("👥 Участник\n" + data.participant(chat, id),
                row(button("Добавить в доверенные", "allow", argument), button("Убрать из доверенных", "unallow", argument)),
                row(button("🚫 Заблокировать", "preview_ban", argument), button("♻️ Разблокировать", "preview_unban", argument)),
                nav("members"));
    }

    private View journal(long chat, String arg) {
        String[] parts = arg.split(",");
        String filter = parts[0];
        int page = Integer.parseInt(parts[1]);
        var result = data.journal(chat, filter, page);
        List<List<Button>> keys = new ArrayList<>(List.of(
                row(button("Все", "journal", "all,0"), button("Блокировки", "journal", "blocks,0")),
                row(button("CAPTCHA", "journal", "captcha,0"), button("Очистка", "journal", "cleanup,0")),
                row(button("Ошибки", "journal", "errors,0"), button("🔄 Обновить", "journal", arg))));
        if (page > 0) {
            keys.add(row(button("◀️ Назад", "journal", filter + "," + (page - 1))));
        }
        if (result.more() && page < 50) {
            keys.add(row(button("Вперёд ▶️", "journal", filter + "," + (page + 1))));
        }
        keys.add(row(button("🏠 Главное меню", "home")));
        return new View("📋 Журнал · страница " + (page + 1) + "\n"
                + (result.rows().isEmpty() ? "Событий нет." : String.join("\n", result.rows())), null, keys);
    }

    private View settings(long chat) {
        return view("⚙️ Настройки\n" + protectionStatus(chat) + "\nЛимит сообщений " + rate(chat)
                        + " за " + spam.rateSeconds() + " с\nОтчёт: " + when(prefs.reportCron()),
                row(button("🔔 Уведомления", "notifications"), button("⏰ Время отчёта", "input", "REPORT_CRON")),
                row(button("👥 Группы", "groups"), button("🔎 Диагностика", "diagnostics")), row(button("🏠 Главное меню", "home")));
    }

    private View notifications() {
        return view("🔔 Уведомления владельцу\nОтчёт: " + when(prefs.reportCron()),
                row(notification("Спамер", SPAM_ALERT), notification("Массовый спам", MASS_SPAM)),
                row(notification("Очистка", CLEANUP_ALERT), notification("Ошибки очистки", CLEANUP_ERROR)),
                row(notification("Telegram API", API_ALERT), notification("Ошибка MTProto", MTPROTO_ALERT)),
                row(notification("Panic", PANIC_ALERT), notification("Ежедневный отчёт", REPORT)), nav("settings"));
    }

    View input(long chat, String kind) {
        var extra = advanced.input(kind);
        if (extra.isPresent()) return extra.get();
        String description = switch (kind) {
            case "RATE_COUNT" -> "Лимит сообщений за " + spam.rateSeconds() + " секунд. Сейчас " + rate(chat) + ". Введите от 2 до 1000.";
            case "DENIED_HOSTS" -> "Запрещённые домены через запятую. «-» очищает список.\nСейчас: "
                    + prefs.text(chat, DENIED_HOSTS, String.join(", ", spam.deniedHosts()));
            case "CLEANUP_LIMIT" -> "Введите лимит удаления. Текущий лимит " + cleanup.actionLimit(chat) + ".";
            case "REPORT_CRON" -> "Введите время отчёта по Минску в формате ЧЧ:ММ.";
            default -> "Введите числовой Telegram User ID.";
        };
        return new View("✏️ " + description, kind, List.of(row(button("Отмена", destination(kind)), button("🏠 Главное меню", "home"))));
    }

    View confirmation(String text, String action, String arg, String fallback) {
        return view(text, row(button("✅ Подтвердить", action, arg), button("❌ Отмена", fallback)));
    }

    View ruleActions(long id, org.telegramantibot.spam.PolicyRules.Kind kind, String value) {
        return advanced.ruleActions(id, kind, value);
    }

    static String destination(String input) {
        return switch (input) {
            case "CLEANUP_LIMIT" -> "cleanup";
            case "REPORT_CRON" -> "settings";
            case "RATE_COUNT", "DENIED_HOSTS" -> "protect";
            case "RAID_WINDOW", "RAID_THRESHOLD", "RAID_MINUTES", "RAID_CAP", "RAID" -> "raid";
            case "PROBATION", "PROBATION_HOURS", "PROBATION_LINKS", "PROBATION_RATE" -> "probation";
            case "LINKS" -> "links";
            case "BLACKLIST" -> "rules";
            case "REPORTS" -> "reports";
            case "BACKUP_ALERT" -> "backup";
            case "EDITED_MESSAGES", "ADVANCED_ENFORCE", "CAPTCHA_TIMEOUT_KICK" -> "protect";
            default -> "members";
        };
    }

    private int rate(long chat) { return prefs.number(chat, RATE_COUNT, spam.rateCount()); }
    private String protectionStatus(long chat) {
        String status = guard.panic(chat) ? "Автоматические санкции приостановлены"
                : guard.observation(chat) ? "Режим наблюдения" : guard.telegramAvailable() ? "Защита может применять действия" : "Ожидает ответа Telegram";
        return status + "\nCAPTCHA: " + state(guard.captchaEnabled(chat))
                + " · Антиспам: " + (guard.spamEnabled(chat) ? "ограничение на " + spam.muteSeconds() + " с" : "выключен")
                + "\nПостоянный автобан: " + state(guard.spamBanEnabled(chat));
    }
    private String schedule(long chat) { return guard.cleanupEnabled(chat) ? when(prefs.cleanupCron(chat)) : "OFF"; }
    private static String when(String cron) {
        if ("-".equals(cron)) return "OFF";
        String[] fields = cron.split(" ");
        if (fields.length == 6 && fields[0].equals("0") && fields[1].matches("[0-9]+") && fields[2].matches("[0-9]+")
                && fields[3].equals("*") && fields[4].equals("*")) {
            return (fields[5].equals("*") ? "ежедневно " : fields[5].equals("MON") ? "понедельник " : fields[5] + " ")
                    + String.format("%02d:%02d", Integer.parseInt(fields[2]), Integer.parseInt(fields[1]));
        }
        return cron;
    }
    private String history(long chat, int count) {
        List<String> list = data.cleanupRows(chat, count);
        return list.isEmpty() ? "Запусков пока нет." : String.join("\n\n", list);
    }
    private Button notification(String text, Key key) { return toggle(text, key, prefs.flag(0, key, true)); }
    static Button toggle(String label, Key key, boolean value) { return set(label + " " + state(value), key, Boolean.toString(!value)); }
    static Button set(String text, Key key, String value) { return button(text, "set", key.name() + "|" + value); }
    static String state(boolean current) { return current ? "вкл." : "выкл."; }
    static Button button(String text, String action) { return new Button(text, action); }
    static Button button(String text, String action, String arg) { return new Button(text, action, arg); }
    static List<Button> row(Button... buttons) { return List.of(buttons); }
    static List<Button> nav(String back) { return row(button("⬅️ Назад", back), button("🏠 Главное меню", "home")); }
    @SafeVarargs
    static View view(String text, List<Button>... rows) { return new View(text, null, List.of(rows)); }
}
