package org.telegramantibot.moderation;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.telegramantibot.admin.AdminPreferences;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.admin.OwnerNotifications;
import org.telegramantibot.storage.MemberStore;

@Service
public class AdvancedProtection {
    public enum Signal { JOIN, REQUEST, NEWCOMER_SPAM }
    public enum Tenure { OFF, PROTECTED, UNKNOWN, PROBATION, TRUSTED_BY_TENURE }
    public record Raid(Instant started, Instant until, Instant lastWave, boolean ended) {
        boolean active(Instant now) { return !ended && until.isAfter(now); }
    }

    private final JdbcClient db;
    private final AdminPreferences preferences;
    private final ModerationGuard guard;
    private final MemberStore members;
    private final Clock clock;
    private final boolean allowEnforcement;
    private final OwnerNotifications notifications;

    public AdvancedProtection(JdbcClient db, AdminPreferences preferences, ModerationGuard guard,
                              MemberStore members, Clock clock, OwnerNotifications notifications,
                              @Value("${advanced.allow-enforcement:false}") boolean allowEnforcement) {
        this.db = db;
        this.preferences = preferences;
        this.guard = guard;
        this.members = members;
        this.clock = clock;
        this.allowEnforcement = allowEnforcement;
        this.notifications = notifications;
    }

    public boolean mayEnableEnforcement(long chat) {
        return allowEnforcement && guard.enabled(chat) && guard.telegramAvailable() && !guard.panic(chat);
    }

    public boolean enforces(long chat) {
        return allowEnforcement && guard.enabled(chat) && preferences.flag(chat, Key.ADVANCED_ENFORCE, false);
    }

    public boolean applies(long chat, long user) {
        return enforces(chat) && guard.automatic(chat, user);
    }

    public Optional<Raid> raid(long chat) {
        return db.sql("select started_at,active_until,last_wave_at,ended from raid_state where chat_id=:chat")
                .param("chat", chat).query((rs, row) -> new Raid(rs.getTimestamp(1).toInstant(),
                        rs.getTimestamp(2).toInstant(), rs.getTimestamp(3).toInstant(), rs.getBoolean(4))).optional();
    }

    public boolean raidActive(long chat) {
        return preferences.flag(chat, Key.RAID, false) && raid(chat).filter(r -> r.active(clock.instant())).isPresent();
    }

    public boolean probation(long chat, long user, Instant at) {
        return tenure(chat, user, at) == Tenure.PROBATION;
    }

    public Tenure tenure(long chat, long user, Instant at) {
        if (!preferences.flag(chat, Key.PROBATION, false)) return Tenure.OFF;
        if (guard.trusted(chat, user) || members.administrator(chat, user)) return Tenure.PROTECTED;
        return members.joined(chat, user).filter(joined -> !joined.isAfter(at))
                .map(joined -> joined.plusSeconds(hours(chat) * 3600L).isAfter(at) ? Tenure.PROBATION : Tenure.TRUSTED_BY_TENURE)
                .orElse(Tenure.UNKNOWN);
    }

    public int hours(long chat) { return preferences.number(chat, Key.PROBATION_HOURS, 24); }

    public boolean recent(long chat, long user, Instant at) {
        return !guard.trusted(chat, user) && members.recentJoin(chat, user, at.minusSeconds(3600), at);
    }

    @Transactional
    public void observe(long chat, long user, Signal signal, Instant at) {
        Instant now = clock.instant();
        if (!guard.manages(chat) || !preferences.flag(chat, Key.RAID, false) || guard.trusted(chat, user)
                || members.administrator(chat, user)) return;
        int window = preferences.number(chat, Key.RAID_WINDOW, 120);
        if (at.isBefore(now.minusSeconds(window)) || at.isAfter(now.plusSeconds(5))) return;
        lock(chat);
        var current = raid(chat).orElse(null);
        int added = db.sql("""
                insert into raid_signal (chat_id,user_id,kind,observed_at) values (:chat,:usr,:kind,:at)
                on conflict do nothing
                """).param("chat", chat).param("usr", user).param("kind", signal.name()).param("at", Timestamp.from(at)).update();
        if (added == 0) return;
        Instant since = now.minusSeconds(window);
        if (current != null && current.lastWave().isAfter(since)) since = current.lastWave();
        var wave = db.sql("""
                select count(distinct user_id) filter (where kind='JOIN'),
                       count(distinct user_id) filter (where kind='REQUEST'),
                       count(distinct user_id) filter (where kind='NEWCOMER_SPAM'), max(observed_at)
                from raid_signal where chat_id=:chat and observed_at>:since and observed_at<=:end
                """).param("chat", chat).param("since", Timestamp.from(since)).param("end", Timestamp.from(now.plusSeconds(5)))
                .query((rs, row) -> new Wave(rs.getInt(1), rs.getInt(2), rs.getInt(3), rs.getTimestamp(4))).single();
        int threshold = preferences.number(chat, Key.RAID_THRESHOLD, 8);
        if (wave.joins >= threshold || wave.requests >= threshold
                || (wave.spam >= Math.max(2, (threshold + 1) / 2) && wave.joins >= Math.max(2, threshold / 2))) {
            activate(chat, now, wave.latest.toInstant(), current,
                    "Вступления " + wave.joins + ", заявки " + wave.requests + ", повторы спама " + wave.spam);
        }
    }

    @Transactional
    public void manual(long chat, boolean on) {
        lock(chat);
        Instant now = clock.instant();
        if (on && preferences.flag(chat, Key.RAID, false)) {
            activate(chat, now, now, raid(chat).orElse(null), "Вручную");
        } else {
            if (db.sql("update raid_state set ended=true,last_wave_at=:now where chat_id=:chat and not ended")
                    .param("now", Timestamp.from(now)).param("chat", chat).update() == 1) {
                preferences.event(chat, "RAID_END", "Вручную");
            }
        }
    }

    @Transactional
    public void expire() {
        var ended = db.sql("update raid_state set ended=true where not ended and active_until<=:now returning chat_id")
                .param("now", Timestamp.from(clock.instant())).query(Long.class).list();
        ended.forEach(chat -> preferences.event(chat, "RAID_END", "Срок усиления истёк"));
    }

    public void notifyOwner() {
        if (!guard.telegramAvailable()) return;
        var notices = db.sql("""
                select s.chat_id,s.started_at from raid_state s where not s.ended
                  and not exists(select 1 from admin_event e where e.chat_id=s.chat_id and e.kind='RAID_ALERT'
                    and e.detail=extract(epoch from s.started_at)::bigint::text)
                order by s.started_at limit 10
                """).query((r, n) -> new RaidNotice(r.getLong(1), r.getTimestamp(2).toInstant().getEpochSecond())).list();
        for (RaidNotice notice : notices) {
            if (guard.manages(notice.chat()) && notifications.send("🚨 Антирейд в группе " + notice.chat()
                    + (enforces(notice.chat()) ? ". Усиление активно." : ". Срабатывание записано в режиме наблюдения."))) {
                preferences.event(notice.chat(), "RAID_ALERT", Long.toString(notice.start()));
            }
        }
    }

    private void activate(long chat, Instant now, Instant latest, Raid current, String reason) {
        boolean extending = current != null && current.active(now);
        Instant started = extending ? current.started() : now.truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        int duration = preferences.number(chat, Key.RAID_MINUTES, 15);
        int cap = Math.max(duration, preferences.number(chat, Key.RAID_CAP, 60));
        Instant until = now.plusSeconds(duration * 60L);
        Instant lastAllowed = started.plusSeconds(cap * 60L);
        if (until.isAfter(lastAllowed)) until = lastAllowed;
        if (extending && until.isBefore(current.until())) until = current.until();
        db.sql("""
                insert into raid_state (chat_id,started_at,active_until,last_wave_at,ended) values (:chat,:at,:until,:wave,false)
                on conflict (chat_id) do update set started_at=excluded.started_at,active_until=excluded.active_until,
                    last_wave_at=excluded.last_wave_at,ended=false
                """).param("chat", chat).param("at", Timestamp.from(started)).param("until", Timestamp.from(until))
                .param("wave", Timestamp.from(latest)).update();
        preferences.event(chat, extending ? "RAID_EXTEND" : "RAID_START", reason);
    }

    private void lock(long chat) {
        db.sql("select pg_advisory_xact_lock(6, hashint8(:chat))").param("chat", chat).query((rs, row) -> 0).single();
    }

    private record Wave(int joins, int requests, int spam, Timestamp latest) {}
    private record RaidNotice(long chat, long start) {}
}
