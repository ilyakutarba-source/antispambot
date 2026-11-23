package org.telegramantibot.admin;

import java.time.Clock;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.telegramantibot.cleanup.CleanupReportService;
import org.telegramantibot.cleanup.DeletedAccountCleanupService;
import org.telegramantibot.config.ModerationSettings;
import org.telegramantibot.config.SpamSettings;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.moderation.ModerationGuard;
import org.telegramantibot.storage.ActionStore.Action;
import org.telegramantibot.storage.ActionStore.Kind;
import org.telegramantibot.telegram.BotApi;
import org.telegramantibot.telegram.PollingHealth;
import org.telegramantibot.telegram.TelegramException;

@Service
public class AdminCommands {
    private static final Set<String> COMMANDS = Set.of("/start", "/admin", "/help", "/status", "/stats", "/cleanup",
            "/cleanup_report", "/ban", "/unban", "/whitelist", "/settings", "/panic", "/groups");
    private static final Map<String, Object> QUIET = Map.of("disable_notification", true);
    private final BotApi api;
    private final ModerationGuard guard;
    private final CleanupReportService reports;
    private final DeletedAccountCleanupService cleanup;
    private final TelegramSettings telegram;
    private final ModerationSettings moderation;
    private final SpamSettings spam;
    private final JdbcClient db;
    private final Clock clock;
    private final OwnerAccess owner;
    private final PollingHealth health;
    private final AdminPanel panel;
    private final OwnerOperations operations;
    private final AdminPreferences preferences;

    public AdminCommands(BotApi api, ModerationGuard guard, CleanupReportService reports,
                         DeletedAccountCleanupService cleanup, TelegramSettings telegram, ModerationSettings moderation,
                         SpamSettings spam, JdbcClient db, Clock clock,
                         OwnerAccess owner, PollingHealth health, AdminPanel panel, OwnerOperations operations,
                         AdminPreferences preferences) {
        this.api = api;
        this.guard = guard;
        this.reports = reports;
        this.cleanup = cleanup;
        this.telegram = telegram;
        this.moderation = moderation;
        this.spam = spam;
        this.db = db;
        this.clock = clock;
        this.owner = owner;
        this.health = health;
        this.panel = panel;
        this.operations = operations;
        this.preferences = preferences;
    }

    public static boolean supported(String text) {
        if (text.length() > 128) {
            return false;
        }
        String name = text.strip().split("\\s+", 2)[0].split("@", 2)[0].toLowerCase(Locale.ROOT);
        return COMMANDS.contains(name);
    }

    public static boolean isWhoami(String text) {
        return text.length() <= 64 && text.strip().matches("(?i)/whoami(?:@[a-z0-9_]{5,32})?");
    }

    public boolean execute(Action action) {
        if (!telegram.online() || !clock.instant().isBefore(action.createdAt().plusSeconds(120))) {
            return false;
        }
        long actor = action.user();
        boolean ownId = action.kind() == Kind.WHOAMI && actor > 0 && action.chat() == actor && isWhoami(action.payload());
        if (!ownId && (!owner.permits(action) || !supported(action.payload()))) {
            return false;
        }
        String[] tokens = action.payload().strip().split("\\s+");
        String[] addressed = tokens[0].toLowerCase(Locale.ROOT).split("@", -1);
        if (addressed.length > 2 || (addressed.length == 2 && !addressed[1].equalsIgnoreCase(guard.botUsername()))) {
            return false;
        }
        String name = addressed[0];
        if (ownId) {
            reply(actor, "Ваш Telegram User ID: " + actor + ".");
            return true;
        }
        if ("/start".equals(name) || "/admin".equals(name)) {
            return panel.open(action, "/admin".equals(name));
        }
        if ("/help".equals(name)) {
            reply(actor, """
                    Панель владельца Telegram AntiBot Moderator.
                    /groups — группы под управлением.
                    /status, /stats, /settings — состояние, статистика и настройки.
                    /cleanup dry-run и /cleanup_report — проверка и отчёт.
                    /ban ID, /unban ID, /whitelist add|remove ID, /panic on|off.
                    Если групп несколько, укажите её ID первым аргументом. Например: /stats -100…
                    """);
            return true;
        }
        if ("/groups".equals(name)) {
            String groups = telegram.chatIds().stream().filter(id -> id < 0).sorted().map(String::valueOf)
                    .collect(java.util.stream.Collectors.joining("\n"));
            reply(actor, groups.isEmpty() ? "Группы пока не настроены." : "Разрешённые группы:\n" + groups);
            return true;
        }
        long chat;
        if (tokens.length > 1 && tokens[1].startsWith("-")) {
            chat = chatId(tokens[1]);
            System.arraycopy(tokens, 2, tokens, 1, tokens.length - 2);
            tokens = java.util.Arrays.copyOf(tokens, tokens.length - 1);
        } else {
            chat = telegram.chatIds().size() == 1 ? telegram.chatIds().iterator().next() : 0;
        }
        if (chat >= 0 || !telegram.chatIds().contains(chat)) {
            reply(actor, "Укажите разрешённый Chat ID первым аргументом. Список групп доступен через /groups.");
            return true;
        }
        if ("/ban".equals(name) || "/unban".equals(name) || ("/panic".equals(name) && tokens.length == 2 && "off".equals(tokens[1]))) {
            String result = panel.legacyConfirmation(actor, chat, name.substring(1), userId(tokens, 1, 2));
            if (result != null) reply(actor, result);
            return true;
        }
        String response = switch (name) {
            case "/status" -> status(chat);
            case "/settings" -> settings(chat);
            case "/stats" -> stats(chat);
            case "/cleanup_report" -> reports.details(chat);
            case "/cleanup", "/whitelist", "/panic" -> change(name, tokens, chat, actor);
            default -> null;
        };
        if (response == null) {
            return false;
        }
        reply(actor, response);
        return true;
    }

    private String change(String name, String[] args, long chat, long actor) {
        return switch (name) {
            case "/cleanup" -> requestCleanup(args, chat);
            case "/whitelist" -> whitelist(args, chat, actor);
            case "/panic" -> panic(args, chat, actor);
            default -> throw new IllegalArgumentException("Unsupported administrative command");
        };
    }

    private String status(long chat) {
        boolean database = db.sql("select true").query(Boolean.class).single();
        return "Группа " + chat + "\nПриём обновлений: " + (health.available() ? "активен" : "нет свежего ответа")
                + ". PostgreSQL: " + (database ? "доступна" : "недоступна")
                + ". Паника: " + onOff(guard.panic(chat)) + ".\nCAPTCHA: " + onOff(guard.captchaEnabled(chat))
                + ". Ограничения за спам: " + onOff(guard.spamEnabled(chat))
                + ". Постоянные автобаны: " + onOff(guard.spamBanEnabled(chat))
                + ".\nMTProto: " + (cleanup.configured() ? "настроен, см. /cleanup_report" : "не настроен") + ".";
    }

    private static String onOff(boolean enabled) {
        return enabled ? "вкл" : "выкл";
    }

    private String settings(long chat) {
        return status(chat) + "\nCAPTCHA: " + guard.captchaSeconds(chat) + " сек. Заявки: "
                + moderation.joinRequests() + ".\nАнтиспам: " + preferences.number(chat, AdminPreferences.Key.RATE_COUNT, spam.rateCount()) + "/" + spam.rateSeconds()
                + " сек, повторы " + spam.repeatCount() + "/" + spam.repeatSeconds() + " сек, ограничение от "
                + spam.muteAfter() + ", бан при сильном сигнале от " + spam.banAfter()
                + ".\nОчистка dry-run: " + cleanup.dryRun(chat) + ". Лимит действий: " + cleanup.actionLimit(chat) + ".";
    }

    private String stats(long chat) {
        return db.sql("""
                select
                  (select count(*) from chat_members where chat_id=:id and present),
                  (select count(*) from captcha_challenges where chat_id=:id and state='PASSED'),
                  (select count(*) from spam_violations where chat_id=:id and expires_at > now()),
                  (select count(*) from moderation_actions where chat_id=:id and kind='SPAM_BAN' and state='DONE')
                """).param("id", chat).query((rs, row) -> "Участников по наблюдениям: " + rs.getLong(1)
                + ". CAPTCHA пройдено: " + rs.getLong(2) + ". Активных нарушений: " + rs.getLong(3)
                + ". Автобанов за спам: " + rs.getLong(4) + ".").single();
    }

    private String requestCleanup(String[] args, long chat) {
        if (args.length > 2 || (args.length == 2 && !"dry-run".equals(args[1]))) {
            return "Использование: /cleanup [dry-run]";
        }
        return reports.request(chat, true).map(id -> "Проверка #" + id + " поставлена в очередь. Режим dry-run.")
                .orElse("Выполняется проверка или действует пауза Telegram. См. /cleanup_report.");
    }

    private String whitelist(String[] args, long chat, long actor) {
        if (args.length == 1) {
            int count = db.sql("select count(*) from whitelist where chat_id=:chat")
                    .param("chat", chat).query(Integer.class).single();
            return "Доверенных участников: " + count + ". /whitelist add|remove ID";
        }
        long target = userId(args, 2, 3);
        if (target == 0 || !Set.of("add", "remove").contains(args[1])) {
            return "Использование: /whitelist add|remove ID";
        }
        boolean add = "add".equals(args[1]);
        try {
            operations.whitelist(actor, chat, target, add);
        } catch (OwnerOperations.Rejected exception) {
            return exception.getMessage();
        }
        return add ? "Участник добавлен в whitelist." : "Участник удалён из whitelist.";
    }

    private String panic(String[] args, long chat, long actor) {
        if (args.length != 2 || !"on".equals(args[1])) {
            return "Паника: " + guard.panic(chat) + ". /panic on|off";
        }
        operations.panic(actor, chat, true);
        return "Автоматические ограничения и блокировки приостановлены.";
    }

    private static long userId(String[] args, int index, int expected) {
        return args.length == expected ? OwnerAccess.parseUserId(args[index]) : 0;
    }

    private static long chatId(String value) {
        return value.matches("-[1-9][0-9]{0,15}") ? Long.parseLong(value) : 0;
    }

    private void reply(long chat, String text) {
        try {
            api.send(chat, text, QUIET);
        } catch (TelegramException exception) {
            // A reply failure must not undo a local setting or replay an executed command.
            // Preserve only the sanitized error in the action audit.
            throw new ReplyFailure(exception.getMessage());
        }
    }

    public static final class ReplyFailure extends RuntimeException {
        ReplyFailure(String message) {
            super(message);
        }
    }
}
