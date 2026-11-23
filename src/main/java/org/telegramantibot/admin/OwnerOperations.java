package org.telegramantibot.admin;

import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.cleanup.CleanupReportService;
import org.telegramantibot.cleanup.DeletedAccountCleanupService;
import org.telegramantibot.config.CleanupSettings;
import org.telegramantibot.moderation.ModerationGuard;
import org.telegramantibot.moderation.AdvancedProtection;
import org.telegramantibot.moderation.Sanctions;
import org.telegramantibot.storage.MemberStore;
import org.telegramantibot.telegram.BotApi;

@Service
public class OwnerOperations {
    static final Set<Key> NOTIFICATIONS = Set.of(Key.SPAM_ALERT, Key.MASS_SPAM, Key.CLEANUP_ALERT,
            Key.CLEANUP_ERROR, Key.API_ALERT, Key.MTPROTO_ALERT, Key.PANIC_ALERT, Key.REPORT, Key.BACKUP_ALERT);
    static final Set<String> SCHEDULES = Set.of("-", "0 0 4 * * *", "0 0 6 * * *", "0 0 4 * * MON");

    private final OwnerAccess owner;
    private final ModerationGuard guard;
    private final MemberStore members;
    private final BotApi api;
    private final JdbcClient db;
    private final AdminPreferences preferences;
    private final CleanupSettings cleanupSettings;
    private final DeletedAccountCleanupService cleanup;
    private final CleanupReportService reports;
    private final AdvancedProtection advanced;
    private final Sanctions sanctions;

    public OwnerOperations(OwnerAccess owner, ModerationGuard guard, MemberStore members, BotApi api, JdbcClient db,
                           AdminPreferences preferences, CleanupSettings cleanupSettings,
                           DeletedAccountCleanupService cleanup, CleanupReportService reports,
                           AdvancedProtection advanced, Sanctions sanctions) {
        this.owner = owner;
        this.guard = guard;
        this.members = members;
        this.api = api;
        this.db = db;
        this.preferences = preferences;
        this.cleanupSettings = cleanupSettings;
        this.cleanup = cleanup;
        this.reports = reports;
        this.advanced = advanced;
        this.sanctions = sanctions;
    }

    void require(long actor, long chat) {
        if (!owner.isOwner(actor) || !guard.manages(chat)) {
            throw new Rejected("Доступ запрещён или группа больше не разрешена.");
        }
    }

    void screenVisited(long actor, long chat, String screen) {
        require(actor, chat);
        if (Set.of("home", "stats", "protect", "cleanup", "cleanup_last", "cleanup_history", "members", "journal",
                "settings", "notifications", "diagnostics", "raid", "probation", "links", "rules", "reports", "sanctions", "backup").contains(screen)) {
            preferences.event(chat, "PANEL_SCREEN", screen);
        }
    }

    void manualRaid(long actor, long chat, boolean on) {
        require(actor, chat);
        if (on && !preferences.flag(chat, Key.RAID, false)) throw new Rejected("Сначала включите антирейд в панели.");
        advanced.manual(chat, on);
    }

    @Transactional
    public void setting(long actor, long chat, Key key, String input) {
        require(actor, chat);
        if (NOTIFICATIONS.contains(key) || key == Key.REPORT_CRON) {
            preferences.set(0, key, key == Key.REPORT_CRON ? timeCron(input) : bool(input));
            preferences.event(chat, "SETTING", key.name());
            return;
        }
        String value = switch (key) {
            case CAPTCHA, SPAM, AUTO_BAN, OBSERVATION -> protection(chat, key, input);
            case CAPTCHA_SECONDS -> number(input, 15, 240);
            case CAPTCHA_TIMEOUT_KICK -> {
                if ("true".equals(bool(input)) && (!guard.captchaEnabled(chat) || guard.observation(chat)
                        || guard.panic(chat) || !guard.telegramAvailable() || !guard.canRestrict(chat)
                        || !db.sql("select exists(select 1 from captcha_challenges where chat_id=:chat and state='PASSED' and not join_request and message_id is not null)")
                                .param("chat", chat).query(Boolean.class).single())) {
                    throw new Rejected("Для исключения за молчание нужна успешная CAPTCHA в этой группе и право бота ограничивать участников.");
                }
                yield input;
            }
            case RATE_COUNT -> number(input, 2, 1000);
            case DENIED_HOSTS -> domains(input);
            case RAID, PROBATION, PROBATION_LINKS, EDITED_MESSAGES, LINKS, BLACKLIST, REPORTS -> bool(input);
            case RAID_WINDOW -> number(input, 15, 900);
            case RAID_THRESHOLD -> number(input, 3, 100);
            case RAID_MINUTES -> number(input, 1, 180);
            case RAID_CAP -> number(input, 1, 360);
            case PROBATION_HOURS -> {
                if (!Set.of("6", "12", "24", "48").contains(input)) throw new Rejected("Выберите 6, 12, 24 или 48 часов.");
                yield input;
            }
            case PROBATION_RATE -> number(input, 2, 50);
            case ADVANCED_ENFORCE -> {
                if ("true".equals(bool(input)) && (!advanced.mayEnableEnforcement(chat)
                        || !guard.canRestrict(chat) || !guard.canDelete(chat))) {
                    throw new Rejected("Санкции требуют разрешения выпуска и прав бота ограничивать участников и удалять сообщения.");
                }
                yield input;
            }
            case CLEANUP_LIMIT -> number(input, 1, cleanupSettings.actionLimit());
            case CLEANUP_SCHEDULE -> {
                if (!SCHEDULES.contains(input) || (!input.equals("-") && !guard.cleanupEnabled(chat))) {
                    throw new Rejected("Плановая очистка недоступна для этой группы.");
                }
                yield input;
            }
            default -> throw new Rejected("Настройка недоступна.");
        };
        preferences.set(chat, key, value);
        if (key == Key.RAID && "false".equals(value)) advanced.manual(chat, false);
        if (key == Key.SPAM && "false".equals(value)) {
            preferences.set(chat, Key.AUTO_BAN, "false");
        }
        preferences.event(chat, "SETTING", key.name());
    }

    private String protection(long chat, Key key, String input) {
        String value = bool(input);
        boolean enable = "true".equals(value);
        if ((enable || key == Key.OBSERVATION) && !guard.enabled(chat)) {
            throw new Rejected("Активная модерация не разрешена для этой группы.");
        }
        if (enable && key == Key.AUTO_BAN && (!guard.spamEnabled(chat) || guard.observation(chat)
                || guard.panic(chat) || !guard.telegramAvailable() || !guard.canRestrict(chat))) {
            throw new Rejected("Для автобана нужны активный антиспам, доступный Telegram и право бота ограничивать участников.");
        }
        if (enable && (key == Key.CAPTCHA || key == Key.SPAM) && (!guard.telegramAvailable() || !guard.canRestrict(chat))) {
            throw new Rejected("Проверьте доступность Telegram и право бота ограничивать участников.");
        }
        return value;
    }

    @Transactional
    public void panic(long actor, long chat, boolean on) {
        require(actor, chat);
        db.sql("""
                insert into chat_settings (chat_id,panic) values (:chat,:panic)
                on conflict (chat_id) do update set panic=excluded.panic
                """).param("chat", chat).param("panic", on).update();
        if (on) db.sql("delete from admin_button where owner_id=:actor").param("actor", actor).update();
        preferences.event(chat, "PANIC", on ? "ON" : "OFF");
    }

    @Transactional
    public void whitelist(long actor, long chat, long target, boolean add) {
        require(actor, chat);
        requireTarget(target);
        members.whitelist(chat, target, actor, add);
        preferences.event(chat, "WHITELIST", (add ? "+ " : "− ") + target);
    }

    String cleanupPreview(long actor, long chat) {
        require(actor, chat);
        if (!guard.telegramAvailable() || !cleanup.configured() || cleanup.dryRun(chat) || !guard.canRestrict(chat)) {
            throw new Rejected("Реальная очистка недоступна. Проверьте режим, доступность MTProto и права бота.");
        }
        return Integer.toString(cleanup.actionLimit(chat));
    }

    String startCleanup(long actor, long chat, boolean confirmed, int previewLimit) {
        require(actor, chat);
        if (!cleanup.configured()) {
            throw new Rejected("MTProto не настроен.");
        }
        var id = confirmed ? reports.requestConfirmed(chat, Math.min(previewLimit,
                Integer.parseInt(cleanupPreview(actor, chat)))) : reports.request(chat, true);
        if (id.isEmpty()) {
            throw new Rejected("Уже идёт проверка или Telegram попросил подождать.");
        }
        preferences.event(chat, "CLEANUP_REQUEST", "#" + id.get() + (confirmed ? " / удаление" : " / dry-run"));
        return "Запуск #" + id.get() + " в очереди. Нажмите «Обновить», чтобы увидеть состояние.";
    }

    void checkBan(long actor, long chat, long target, boolean ban) {
        require(actor, chat);
        requireTarget(target);
        if (!guard.enabled(chat) || !guard.telegramAvailable() || (ban && guard.panic(chat)) || !guard.canRestrict(chat)) {
            throw new Rejected("Операция недоступна. Проверьте права бота и режим защиты.");
        }
        var member = api.member(chat, target);
        if (guard.protectedTarget(member) || (ban && members.whitelisted(chat, target))) {
            throw new Rejected("Участник защищён от блокировки.");
        }
        if (ban ? !member.present() : !"kicked".equals(member.status())) {
            throw new Rejected(ban ? "Участник отсутствует в группе." : "Участник сейчас не заблокирован.");
        }
    }

    void ban(long actor, long chat, long target, boolean ban) {
        ban(actor, chat, target, ban, 0);
    }

    void reportBan(long actor, long chat, long target, long id) {
        ban(actor, chat, target, true, id);
    }

    private void ban(long actor, long chat, long target, boolean ban, long reportId) {
        checkBan(actor, chat, target, ban);
        preferences.event(chat, "BLOCK_ATTEMPT", (ban ? "Бан " : "Разбан ") + target);
        if (ban) {
            sanctions.apply(null, chat, target, Sanctions.Kind.BAN, reportId > 0 ? "REPORT" : "OWNER",
                    reportId > 0 ? "Жалоба #" + reportId : "Ручное решение владельца", Instant.EPOCH,
                    () -> api.ban(chat, target, Instant.EPOCH));
        } else {
            api.unban(chat, target);
            sanctions.confirmManualUnban(chat, target, actor);
        }
        preferences.event(chat, ban ? "BAN" : "UNBAN", "ID " + target);
    }

    private void requireTarget(long target) {
        if (target <= 0 || target >= (1L << 52) || owner.isOwner(target)) {
            throw new Rejected("Нужен числовой User ID другого участника.");
        }
    }

    private static String bool(String input) {
        if (!("true".equals(input) || "false".equals(input))) {
            throw new Rejected("Недопустимое значение.");
        }
        return input;
    }

    private static String number(String input, int min, int max) {
        if (!input.matches("[0-9]{1,4}") || Integer.parseInt(input) < min || Integer.parseInt(input) > max) {
            throw new Rejected("Введите целое число от " + min + " до " + max + ".");
        }
        return Integer.toString(Integer.parseInt(input));
    }

    private static String timeCron(String input) {
        if (!input.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) {
            throw new Rejected("Введите время в формате ЧЧ:ММ по Минску, например 04:20.");
        }
        return "0 " + Integer.parseInt(input.substring(3)) + " " + Integer.parseInt(input.substring(0, 2)) + " * * *";
    }

    private static String domains(String input) {
        if ("-".equals(input)) {
            return "";
        }
        var domains = new TreeSet<>(Arrays.asList(input.toLowerCase(Locale.ROOT).split("[,\\s]+")));
        if (domains.isEmpty() || domains.size() > 25 || domains.stream().anyMatch(domain ->
                domain.length() > 253 || !domain.matches("(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z0-9][a-z0-9-]{0,62}"))) {
            throw new Rejected("Введите до 25 доменов через запятую, без https:// и путей. Знак «-» очищает список.");
        }
        return String.join(",", domains);
    }

    static final class Rejected extends RuntimeException {
        Rejected(String message) {
            super(message);
        }
    }
}
