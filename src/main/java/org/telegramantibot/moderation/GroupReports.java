package org.telegramantibot.moderation;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.telegramantibot.admin.AdminPreferences;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.admin.OwnerAccess;
import org.telegramantibot.storage.ActionStore;
import org.telegramantibot.storage.ActionStore.Action;
import org.telegramantibot.telegram.BotApi;
import org.telegramantibot.telegram.TelegramException;
import tools.jackson.databind.JsonNode;

@Service
public class GroupReports {
    public record Report(long id, long chat, long message, long reporter, long target, String reason, String status,
                         Instant created, Instant published) {
        public boolean open() { return "NEW".equals(status) || "IN_REVIEW".equals(status); }
    }

    private final JdbcClient db;
    private final AdminPreferences preferences;
    private final ModerationGuard guard;
    private final OwnerAccess owner;
    private final ActionStore actions;
    private final Sanctions sanctions;
    private final BotApi api;
    private final Clock clock;
    private volatile String username = "";
    private Instant retryDelivery = Instant.EPOCH;

    public GroupReports(JdbcClient db, AdminPreferences preferences, ModerationGuard guard, OwnerAccess owner,
                        ActionStore actions, Sanctions sanctions, BotApi api, Clock clock) {
        this.db = db;
        this.preferences = preferences;
        this.guard = guard;
        this.owner = owner;
        this.actions = actions;
        this.sanctions = sanctions;
        this.api = api;
        this.clock = clock;
    }

    public boolean isCommand(String text, int length) {
        if (length < 7 || length > text.length() || (length < text.length() && !Character.isWhitespace(text.charAt(length)))) return false;
        String command = text.substring(0, length).toLowerCase(Locale.ROOT);
        return command.equals("/report") || (!username.isBlank() && command.equals("/report@" + username));
    }

    public void accept(long updateId, long chat, long reporter, JsonNode message, String text, Instant at) {
        if (!preferences.flag(chat, Key.REPORTS, false) || !guard.manages(chat) || owner.ownerId() <= 0
                || !at.plusSeconds(120).isAfter(clock.instant()) || message.hasNonNull("external_reply")) return;
        long commandMessage = message.path("message_id").asLong();
        var target = message.path("reply_to_message");
        long targetMessage = target.path("message_id").asLong();
        long targetDate = target.path("date").asLong();
        long author = target.hasNonNull("sender_chat") ? 0 : OwnerAccess.userId(target.path("from").path("id"));
        if (commandMessage <= 0 || targetMessage <= 0 || targetMessage >= commandMessage || targetDate <= 0
                || targetDate > at.getEpochSecond() || targetDate < at.minusSeconds(7 * 86400L).getEpochSecond()
                || target.path("chat").path("id").asLong() != chat || reporter == author) {
            respond(chat, reporter, commandMessage, "reply", at);
            return;
        }
        db.sql("select pg_advisory_xact_lock(8, hashint8(:chat))").param("chat", chat).query((r, n) -> 0).single();
        boolean accepted = db.sql("""
                insert into user_report(chat_id,message_id,reporter_id,target_id,reason,message_at)
                select :chat,:msg,:usr,:target,:reason,:published
                where (select count(*) from user_report where chat_id=:chat and reporter_id=:usr
                    and created_at > now()-interval '10 minutes') < 3
                and (select count(*) from user_report where chat_id=:chat and message_id=:msg) < 5
                and (select count(*) from user_report where chat_id=:chat and created_at>now()-interval '1 minute') < 10
                on conflict do nothing
                """).param("chat", chat).param("msg", targetMessage).param("usr", reporter).param("target", author == 0 ? null : author)
                .param("reason", reason(text)).param("published", Timestamp.from(Instant.ofEpochSecond(targetDate))).update() == 1;
        if (accepted) actions.enqueue("report-reply:" + updateId, chat, reporter, ActionStore.Kind.REPORT_REPLY, null, commandMessage + ":ok");
        else respond(chat, reporter, commandMessage, "limited", at);
    }

    private static String reason(String text) {
        String[] parts = text.strip().split("\\s+", 2);
        if (parts.length < 2) return "Без причины";
        String reason = parts[1].toLowerCase(Locale.ROOT).replaceAll("[\\p{C}\\p{Z}\\s]+", " ").strip();
        if (reason.length() > 80 || !reason.matches("[\\p{L}\\p{M} ,!?–-]+") || !reason.matches(".*\\p{L}.*")) return "Другая причина";
        return reason;
    }

    private void respond(long chat, long reporter, long message, String code, Instant at) {
        if (message <= 0) return;
        actions.enqueue("report-help:" + chat + ":" + reporter + ":" + at.getEpochSecond() / 60,
                chat, reporter, ActionStore.Kind.REPORT_REPLY, null, message + ":" + code);
    }

    public boolean reply(Action action) {
        if (!guard.manages(action.chat()) || !preferences.flag(action.chat(), Key.REPORTS, false)
                || !action.createdAt().plusSeconds(120).isAfter(clock.instant())) return false;
        String[] args = action.payload().split(":", 2);
        String text = switch (args[1]) {
            case "ok" -> "Жалоба принята. Её рассмотрит владелец бота.";
            case "reply" -> "Чтобы пожаловаться, ответьте на сообщение командой /report спам.";
            default -> "Жалоба уже получена или достигнут лимит. Попробуйте позже.";
        };
        api.send(action.chat(), text, Map.of("disable_notification", true,
                "reply_parameters", Map.of("message_id", Long.parseLong(args[0]))));
        return true;
    }

    public List<Report> inbox(long chat, int page) {
        return db.sql("""
                select * from user_report where chat_id=:chat
                order by case status when 'NEW' then 0 when 'IN_REVIEW' then 1 else 2 end, id desc limit 6 offset :offset
                """)
                .param("chat", chat).param("offset", Math.max(0, page) * 5).query(GroupReports::map).list();
    }

    public int newCount(long chat) {
        return db.sql("select count(*) from user_report where chat_id=:chat and status='NEW'")
                .param("chat", chat).query(Integer.class).single();
    }

    public static String messageReference(Report report) {
        long channel = -1_000_000_000_000L - report.chat();
        return channel > 0 && report.message() > 0 ? "https://t.me/c/" + channel + "/" + report.message()
                : "#" + report.message();
    }

    public Optional<Report> find(long chat, long id) {
        return db.sql("select * from user_report where chat_id=:chat and id=:id")
                .param("chat", chat).param("id", id).query(GroupReports::map).optional();
    }

    public Optional<Report> card(long actor, long message, UUID token) {
        if (!owner.isOwner(actor) || message <= 0) return Optional.empty();
        return db.sql("select * from user_report where card_message_id=:msg and card_token=:token and created_at>now()-interval '7 days'")
                .param("msg", message).param("token", token).query(GroupReports::map).optional().filter(report -> guard.manages(report.chat()));
    }

    public void update(long actor, long chat, long id, String state) {
        if (!owner.isOwner(actor) || !guard.manages(chat) || !List.of("IN_REVIEW", "REJECTED", "RESOLVED").contains(state)) {
            throw new IllegalArgumentException("Решение недоступно.");
        }
        if (db.sql("update user_report set status=:state,resolved_by=:actor where chat_id=:chat and id=:id and status in ('NEW','IN_REVIEW')")
                .param("chat", chat).param("id", id).param("actor", actor).param("state", state).update() == 1) {
            preferences.event(chat, "REPORT_" + state, "#" + id);
        }
    }

    public String delete(long actor, Report report) {
        if (!owner.isOwner(actor) || !guard.enabled(report.chat()) || guard.panic(report.chat()) || !report.open()
                || !guard.telegramAvailable() || !guard.canDelete(report.chat())
                || report.published().plusSeconds(47 * 3600).isBefore(clock.instant())) {
            throw new IllegalArgumentException("Удаление недоступно. Проверьте права бота и возраст сообщения.");
        }
        if (report.target() <= 0 || guard.trusted(report.chat(), report.target())
                || guard.protectedTarget(api.member(report.chat(), report.target()))) {
            throw new IllegalArgumentException("Автор недоступен или защищён.");
        }
        String result = sanctions.delete(null, report.chat(), report.target(), report.message(), "REPORT", "Жалоба #" + report.id());
        if ("ALREADY_PROCESSED".equals(result)) return "По сообщению уже записана попытка удаления. Проверьте текущее состояние.";
        update(actor, report.chat(), report.id(), "RESOLVED");
        return "APPLIED".equals(result) ? "Сообщение удалено." : "Сообщение уже удалено.";
    }

    public synchronized void deliver() {
        if (!guard.telegramAvailable() || owner.ownerId() <= 0 || clock.instant().isBefore(retryDelivery)) return;
        try {
            if (username.isBlank()) username = guard.botUsername().toLowerCase(Locale.ROOT);
            var pending = db.sql("select * from user_report where delivered_at is null and status='NEW' order by id limit 15")
                    .query(GroupReports::map).list();
            for (Report report : pending) {
                if (!guard.manages(report.chat()) || !preferences.flag(report.chat(), Key.REPORTS, false)) continue;
                var group = api.call("getChat", Map.of("chat_id", report.chat()));
                String title = group.path("title").asText(Long.toString(report.chat()));
                UUID token = UUID.randomUUID();
                String code = "report:" + token + ":";
                long message = api.send(owner.ownerId(), "🚩 Новая жалоба #" + report.id() + "\n" + title + "\nПричина: " + report.reason()
                        + "\nОтправитель: " + report.reporter() + "\nСообщение: " + messageReference(report),
                        Map.of("disable_notification", true, "link_preview_options", Map.of("is_disabled", true), "reply_markup", Map.of("inline_keyboard", List.of(
                                List.of(button("Подробнее", code + "v"), button("Отклонить", code + "r")),
                                List.of(button("Удалить", code + "d"), button("Заблокировать", code + "b"))))));
                db.sql("update user_report set delivered_at=now(),card_token=:token,card_message_id=:msg where id=:id")
                        .param("token", token).param("msg", message).param("id", report.id()).update();
            }
        } catch (TelegramException ex) {
            retryDelivery = clock.instant().plusSeconds(Math.max(60, ex.delaySeconds(1)));
        }
    }

    private static Map<String, String> button(String text, String code) { return Map.of("text", text, "callback_data", code); }

    private static Report map(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Report(rs.getLong("id"), rs.getLong("chat_id"), rs.getLong("message_id"), rs.getLong("reporter_id"),
                rs.getLong("target_id"), rs.getString("reason"), rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("message_at").toInstant());
    }
}
