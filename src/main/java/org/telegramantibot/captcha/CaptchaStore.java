package org.telegramantibot.captcha;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class CaptchaStore {
    public enum State { PENDING, FAILED, PASSED, EXPIRED, CANCELLED }

    public record Challenge(UUID id, long chat, long user, long promptChat, Long message, int left, int right,
                            String options, State state, boolean request, Instant expires, Instant muteUntil) {}

    private final JdbcClient db;

    public CaptchaStore(JdbcClient db) {
        this.db = db;
    }

    public boolean insert(Challenge c) {
        return db.sql("""
                insert into captcha_challenges
                    (id,chat_id,user_id,prompt_chat_id,left_number,right_number,options,state,join_request,expires_at,mute_until)
                values (:id,:chat,:usr,:prompt,:lhs,:rhs,:options,'PENDING',:request,:expires,:mute)
                on conflict do nothing
                """).param("id", c.id()).param("chat", c.chat()).param("usr", c.user()).param("prompt", c.promptChat())
                .param("lhs", c.left()).param("rhs", c.right()).param("options", c.options()).param("request", c.request())
                .param("expires", Timestamp.from(c.expires())).param("mute", Timestamp.from(c.muteUntil())).update() == 1;
    }

    public Optional<Challenge> lock(UUID id) {
        return db.sql("select * from captcha_challenges where id = :id for update")
                .param("id", id).query(CaptchaStore::read).optional();
    }

    public void delivered(UUID id, long message) {
        db.sql("update captcha_challenges set message_id = :msg where id = :id")
                .param("id", id).param("msg", message).update();
    }

    public void state(UUID id, State state) {
        db.sql("""
                update captcha_challenges set state = :state,
                finished_at = case when :state in ('PENDING','FAILED') then null else now() end where id = :id
                """).param("id", id).param("state", state.name()).update();
    }

    public List<Challenge> due(Instant now) {
        return db.sql("""
                select * from captcha_challenges where state in ('PENDING','FAILED') and expires_at <= :now
                order by expires_at limit 100 for update skip locked
                """).param("now", Timestamp.from(now)).query(CaptchaStore::read).list();
    }

    public List<Challenge> cancel(long chat, long user, boolean requestsOnly) {
        return db.sql("""
                update captcha_challenges set state = 'CANCELLED', finished_at = now()
                where chat_id = :chat and user_id = :usr and state in ('PENDING','FAILED','PASSED','EXPIRED')
                  and (not :requestsOnly or join_request)
                  and (state in ('PENDING','FAILED') or exists
                         (select 1 from moderation_actions a where a.challenge_id=captcha_challenges.id
                          and a.kind='CAPTCHA_FINISH' and a.state='READY'))
                returning *
                """).param("chat", chat).param("usr", user).param("requestsOnly", requestsOnly)
                .query(CaptchaStore::read).list();
    }

    private static Challenge read(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Challenge(rs.getObject("id", UUID.class), rs.getLong("chat_id"), rs.getLong("user_id"),
                rs.getLong("prompt_chat_id"), rs.getObject("message_id", Long.class), rs.getInt("left_number"),
                rs.getInt("right_number"), rs.getString("options"), State.valueOf(rs.getString("state")),
                rs.getBoolean("join_request"), rs.getTimestamp("expires_at").toInstant(),
                rs.getTimestamp("mute_until").toInstant());
    }
}
