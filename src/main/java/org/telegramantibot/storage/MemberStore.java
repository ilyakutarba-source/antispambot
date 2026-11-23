package org.telegramantibot.storage;

import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.telegramantibot.telegram.BotApi.Member;

@Repository
public class MemberStore {
    private final JdbcClient db;

    public MemberStore(JdbcClient db) {
        this.db = db;
    }

    public boolean update(long chat, long user, Member after, Instant eventTime, boolean joined) {
        return db.sql("""
                insert into chat_members (chat_id,user_id,status,present,joined_at,event_at)
                values (:chat,:usr,:status,:present,:joined,:event)
                on conflict (chat_id,user_id) do update
                set status=excluded.status,present=excluded.present,event_at=excluded.event_at,
                    joined_at=coalesce(excluded.joined_at,chat_members.joined_at)
                where chat_members.event_at <= excluded.event_at
                """).param("chat", chat).param("usr", user).param("status", after.status())
                .param("present", after.present()).param("event", Timestamp.from(eventTime))
                .param("joined", joined ? Timestamp.from(eventTime) : null).update() == 1;
    }

    public boolean recentJoin(long chat, long user, Instant cutoff, Instant at) {
        return db.sql("""
                select exists(select 1 from chat_members where chat_id = :chat and user_id = :usr
                    and present and status not in ('creator','administrator') and joined_at between :cutoff and :at)
                """).param("chat", chat).param("usr", user).param("cutoff", Timestamp.from(cutoff))
                .param("at", Timestamp.from(at)).query(Boolean.class).single();
    }

    public boolean administrator(long chat, long user) {
        return db.sql("select exists(select 1 from chat_members where chat_id=:chat and user_id=:usr and status in ('creator','administrator'))")
                .param("chat", chat).param("usr", user).query(Boolean.class).single();
    }

    public java.util.Optional<Instant> joined(long chat, long user) {
        return db.sql("select joined_at from chat_members where chat_id=:chat and user_id=:usr and present and joined_at is not null")
                .param("chat", chat).param("usr", user).query((r, n) -> r.getTimestamp(1).toInstant()).optional();
    }

    public boolean whitelisted(long chat, long user) {
        return db.sql("select exists(select 1 from whitelist where chat_id = :chat and user_id = :usr)")
                .param("chat", chat).param("usr", user).query(Boolean.class).single();
    }

    public void whitelist(long chat, long user, long actor, boolean add) {
        if (add) {
            db.sql("""
                    insert into whitelist (chat_id,user_id,added_by) values (:chat,:usr,:actor)
                    on conflict do nothing
                    """).param("chat", chat).param("usr", user).param("actor", actor).update();
        } else {
            db.sql("delete from whitelist where chat_id = :chat and user_id = :usr")
                    .param("chat", chat).param("usr", user).update();
        }
    }
}
