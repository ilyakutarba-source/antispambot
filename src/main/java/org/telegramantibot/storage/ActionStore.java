package org.telegramantibot.storage;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class ActionStore {
    public enum Kind {
        CAPTCHA_PROMPT, CAPTCHA_MUTE, CAPTCHA_FINISH, CAPTCHA_DELETE, CALLBACK_ANSWER, TRUSTED_JOIN,
        SPAM_MUTE, SPAM_BAN, COMMAND, OWNER_COMMAND, WHOAMI, PANEL_CALLBACK, PANEL_INPUT,
        POLICY_ACTION, REPORT_REPLY, REPORT_CALLBACK
    }

    public record Action(long id, long chat, long user, Kind kind, UUID challenge, String payload,
                         int attempts, java.time.Instant createdAt) {}

    private final JdbcClient db;

    public ActionStore(JdbcClient db) {
        this.db = db;
    }

    public void enqueue(String key, long chat, long user, Kind kind, UUID challenge, String payload) {
        db.sql("""
                insert into moderation_actions (dedupe_key, chat_id, user_id, kind, challenge_id, payload)
                values (:key, :chat, :usr, :kind, :challenge, :payload) on conflict (dedupe_key) do nothing
                """).param("key", key).param("chat", chat).param("usr", user).param("kind", kind.name())
                .param("challenge", challenge).param("payload", payload).update();
    }

    public Optional<Action> next() {
        return db.sql("""
                select * from moderation_actions where state = 'READY' and available_at <= now()
                order by available_at, id limit 1 for update skip locked
                """).query((rs, row) -> new Action(rs.getLong("id"), rs.getLong("chat_id"), rs.getLong("user_id"),
                Kind.valueOf(rs.getString("kind")), rs.getObject("challenge_id", UUID.class), rs.getString("payload"),
                rs.getInt("attempts"), rs.getTimestamp("created_at").toInstant())).optional();
    }

    public void finish(Action action, String state, String detail) {
        db.sql("""
                update moderation_actions set state = :state, detail = :detail, attempts = attempts + 1,
                finished_at = now() where id = :id
                """).param("id", action.id()).param("state", state).param("detail", detail).update();
    }

    public void claimPanel(Action action) {
        db.sql("update moderation_actions set state='DONE', detail='claimed', payload='', finished_at=now() where id=:id")
                .param("id", action.id()).update();
    }

    public void claimOnce(Action action) {
        db.sql("update moderation_actions set state='DONE', detail='claimed_unconfirmed', finished_at=now() where id=:id")
                .param("id", action.id()).update();
    }

    public void defer(Action action, long seconds, String detail) {
        db.sql("""
                update moderation_actions set attempts = attempts + 1, detail = :detail,
                available_at = now() + :delay * interval '1 second' where id = :id
                """).param("id", action.id()).param("delay", seconds).param("detail", detail).update();
    }
}
