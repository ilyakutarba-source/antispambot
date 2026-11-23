package org.telegramantibot.moderation;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.telegramantibot.admin.AdminPreferences;
import org.telegramantibot.admin.OwnerAccess;
import org.telegramantibot.telegram.BotApi;
import org.telegramantibot.telegram.TelegramException;

@Service
public class Sanctions {
    public enum Kind { BAN, TEMPORARY_RESTRICTION, MESSAGE_DELETION, KICK, CAPTCHA_TIMEOUT }
    public record Entry(long id, long chat, long user, Kind kind, String source, String reason, String status,
                        Instant created, Instant until) {}

    private final JdbcClient db;
    private final BotApi api;
    private final OwnerAccess owner;
    private final ModerationGuard guard;
    private final AdminPreferences audit;

    public Sanctions(JdbcClient db, BotApi api, OwnerAccess owner, ModerationGuard guard, AdminPreferences audit) {
        this.db = db;
        this.api = api;
        this.owner = owner;
        this.guard = guard;
        this.audit = audit;
    }

    public void apply(Long action, long chat, long user, Kind kind, String source, String reason,
                      Instant until, Runnable effect) {
        long id = db.sql("""
                insert into sanction_history(action_id,chat_id,user_id,kind,source,reason,status,expected_until)
                values (:action,:chat,:usr,:kind,:source,:reason,'UNKNOWN',:until) returning id
                """).param("action", action).param("chat", chat).param("usr", user).param("kind", kind.name())
                .param("source", source).param("reason", reason)
                .param("until", until == null ? null : Timestamp.from(until)).query(Long.class).single();
        perform(id, effect);
    }

    public String delete(Long action, long chat, long user, long message, String source, String reason) {
        var id = db.sql("""
                insert into sanction_history(action_id,chat_id,user_id,kind,source,reason,status,message_id)
                values (:action,:chat,:usr,'MESSAGE_DELETION',:source,:reason,'UNKNOWN',:msg)
                on conflict do nothing returning id
                """).param("action", action).param("chat", chat).param("usr", user).param("source", source)
                .param("reason", reason).param("msg", message).query(Long.class).optional();
        if (id.isEmpty()) return "ALREADY_PROCESSED";
        try {
            perform(id.get(), () -> api.requireTrue("deleteMessage", Map.of("chat_id", chat, "message_id", message)));
            return "APPLIED";
        } catch (TelegramException ex) {
            if (!"MESSAGE_TO_DELETE_NOT_FOUND".equals(ex.reason())) throw ex;
            state(id.get(), "SUPERSEDED");
            return "ALREADY_ABSENT";
        }
    }

    private void perform(long id, Runnable effect) {
        try {
            effect.run();
            state(id, "APPLIED");
        } catch (TelegramException ex) {
            if (ex.code() >= 400 && ex.code() < 500) state(id, "REJECTED");
            throw ex;
        }
    }

    private void state(long id, String status) {
        db.sql("update sanction_history set status=:state where id=:id").param("id", id).param("state", status).update();
    }

    public List<Entry> list(long chat, int page) {
        return db.sql("select * from sanction_history where chat_id=:chat order by id desc limit 6 offset :offset")
                .param("chat", chat).param("offset", Math.max(0, page) * 5).query(Sanctions::map).list();
    }

    public Optional<Entry> find(long chat, long id) {
        return db.sql("select * from sanction_history where chat_id=:chat and id=:id")
                .param("chat", chat).param("id", id).query(Sanctions::map).optional();
    }

    public boolean reversible(Entry entry) {
        return (entry.kind() == Kind.BAN || entry.kind() == Kind.TEMPORARY_RESTRICTION || entry.kind() == Kind.CAPTCHA_TIMEOUT
                || entry.kind() == Kind.KICK) && entry.until() != null && "APPLIED".equals(entry.status());
    }

    public String reverse(long actor, long chat, long id) {
        var entry = find(chat, id).orElseThrow(() -> new IllegalArgumentException("Санкция не найдена."));
        if (!owner.isOwner(actor) || !guard.manages(chat) || owner.isOwner(entry.user()) || !reversible(entry)
                || !guard.telegramAvailable() || !guard.canRestrict(chat)) {
            throw new IllegalArgumentException("Отмена недоступна.");
        }
        boolean newer = db.sql("""
                select exists(select 1 from sanction_history where chat_id=:chat and user_id=:usr and id>:id
                    and status in ('APPLIED','UNKNOWN') and kind<>'MESSAGE_DELETION')
                """).param("chat", chat).param("usr", entry.user()).param("id", id).query(Boolean.class).single();
        var current = api.member(chat, entry.user());
        boolean mute = entry.kind() == Kind.TEMPORARY_RESTRICTION;
        boolean same = mute ? current.ownsMute(entry.until()) : "kicked".equals(current.status())
                && current.until() == entry.until().getEpochSecond();
        if (newer || !same || guard.protectedTarget(current)) {
            state(id, "SUPERSEDED");
            return "Действующее ограничение уже изменилось. Telegram не изменён.";
        }
        if (db.sql("""
                update sanction_history set status='UNKNOWN',reversed_at=now(),reversed_by=:actor
                where id=:id and status='APPLIED'
                """).param("actor", actor).param("id", id).update() != 1) return "Решение уже обработано.";
        if (mute) api.restrict(chat, entry.user(), true, Instant.EPOCH);
        else api.unban(chat, entry.user());
        state(id, "REVERSED");
        db.sql("""
                update moderation_actions set state='SKIPPED',detail='owner_reversed_previous_evidence',finished_at=now()
                where chat_id=:chat and user_id=:usr and state='READY' and kind in ('SPAM_BAN','SPAM_MUTE','POLICY_ACTION')
                """).param("chat", chat).param("usr", entry.user()).update();
        audit.event(chat, "SANCTION_REVERSED", "#" + id);
        return "Санкция #" + id + " снята.";
    }

    public void confirmManualUnban(long chat, long user, long actor) {
        db.sql("""
                update sanction_history set status='REVERSED',reversed_at=now(),reversed_by=:actor
                where id=(select id from sanction_history where chat_id=:chat and user_id=:usr and status='APPLIED'
                    and kind in ('BAN','KICK','CAPTCHA_TIMEOUT') order by id desc limit 1)
                """).param("actor", actor).param("chat", chat).param("usr", user).update();
    }

    private static Entry map(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        Timestamp until = rs.getTimestamp("expected_until");
        return new Entry(rs.getLong("id"), rs.getLong("chat_id"), rs.getLong("user_id"), Kind.valueOf(rs.getString("kind")),
                rs.getString("source"), rs.getString("reason"), rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(), until == null ? null : until.toInstant());
    }
}
