package org.telegramantibot.admin;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.telegramantibot.cleanup.DeletedAccountCleanupService;
import org.telegramantibot.storage.MemberStore;
import org.telegramantibot.telegram.BotApi;
import org.telegramantibot.telegram.TelegramException;

@Component
public class PanelQueries {
    private record GroupTitle(String title, Instant expires) {}
    record CleanupInfo(String status, String report) {}
    record Journal(List<String> rows, boolean more) {}
    record Statistics(long joins24h, long joins7d, long passed, long failed, long spam, long restrictions,
                      long bans, long removed, long apiErrors, String lastLiveCleanup, String lastMtprotoCheck) {}
    record JournalEntry(String time, String kind, String detail) {}
    record JoinEvidence(String time, String user, Integer seconds, boolean delivered, String challenge,
                        String prompt, String finish, boolean silent, boolean wrong, String sanction, String reason,
                        BigDecimal kickedAfterSeconds) {}

    private final Map<Long, GroupTitle> titles = new ConcurrentHashMap<>();
    private final JdbcClient db;
    private final BotApi api;
    private final MemberStore members;
    private final DeletedAccountCleanupService cleanup;
    private final Clock clock;
    private final DateTimeFormatter time;

    public PanelQueries(JdbcClient db, BotApi api, MemberStore members, DeletedAccountCleanupService cleanup, Clock clock,
                        @Value("${cleanup.zone}") String zone) {
        this.db = db;
        this.api = api;
        this.members = members;
        this.cleanup = cleanup;
        this.clock = clock;
        time = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.of(zone));
    }

    String title(long chat) {
        GroupTitle existing = titles.get(chat);
        if (existing != null && existing.expires().isAfter(clock.instant())) {
            return existing.title();
        }
        String title = "Группа " + chat;
        try {
            var group = api.call("getChat", Map.of("chat_id", chat));
            String name = group.path("title").asText().replaceAll("\\p{Cntrl}", " ").strip();
            if (!name.isEmpty() && group.path("id").asLong() == chat) {
                title = name.length() <= 100 ? name : name.substring(0, 100);
            }
            titles.put(chat, new GroupTitle(title, clock.instant().plusSeconds(120)));
        } catch (TelegramException exception) {
            return existing == null ? title : existing.title();
        }
        return title;
    }

    String version() {
        String version = getClass().getPackage().getImplementationVersion();
        String migrations = db.sql("select string_agg(version,', ' order by installed_rank) from flyway_schema_history where success")
                .query(String.class).optional().orElse("UNKNOWN");
        return "Версия " + (version == null ? "UNKNOWN" : version) + "\nPostgreSQL отвечает. Flyway " + migrations;
    }

    String memberCount(long chat) {
        try {
            var count = api.call("getChatMemberCount", Map.of("chat_id", chat));
            if (count.isIntegralNumber() && count.asLong() >= 0) {
                return count.asLong() + " (Bot API)";
            }
        } catch (TelegramException ignored) {
            // The collected metrics remain available during a Bot API outage.
        }
        return "UNKNOWN";
    }

    String stats(long chat, int days) {
        String groupSize = memberCount(chat);
        var stats = statistics(chat, days);
        return "Участников: " + groupSize + "\nВступлений за 24 часа: " + stats.joins24h() + ", за 7 дней: " + stats.joins7d()
                + "\nCAPTCHA успешно: " + stats.passed() + ", не пройдена: " + stats.failed()
                + "\nНарушений: " + stats.spam() + ", ограничений: " + stats.restrictions() + ", блокировок: " + stats.bans()
                + "\nИсключено удалённых аккаунтов: " + stats.removed() + "\nОшибок Bot API: " + stats.apiErrors()
                + "\nПоследняя реальная очистка: " + stats.lastLiveCleanup()
                + "\nПоследняя успешная проверка MTProto: " + stats.lastMtprotoCheck()
                + "\nДо установки панели в истории вступлений есть только последние известные даты участников. Счётчики антиспама и API ведутся с установки панели.";
    }

    Statistics statistics(long chat, int days) {
        return db.sql("""
                with bounds as (select now() - make_interval(days => :days) as start)
                select
                  (select count(*) from member_join_observation where chat_id=:chat and joined_at>=now()-interval '24 hours'),
                  (select count(*) from member_join_observation where chat_id=:chat and joined_at>=now()-interval '7 days'),
                  (select count(*) from captcha_challenges where chat_id=:chat and state='PASSED' and finished_at>=w.start),
                  (select count(*) from captcha_challenges where chat_id=:chat and state in ('FAILED','EXPIRED')
                     and coalesce(finished_at,expires_at)>=w.start),
                  (select count(*) from admin_event where chat_id=:chat and kind='SPAM_FLAG' and created_at>=w.start),
                  (select count(*) from moderation_actions where chat_id=:chat and kind in ('SPAM_MUTE','CAPTCHA_MUTE')
                     and state='DONE' and finished_at>=w.start),
                  (select count(*) from moderation_actions where chat_id=:chat and kind='SPAM_BAN' and state='DONE' and finished_at>=w.start)
                    + (select count(*) from admin_event where chat_id=:chat and kind in ('BAN','CAPTCHA_BAN') and created_at>=w.start),
                  (select count(*) from cleanup_candidates c join cleanup_runs r on r.id=c.run_id where r.chat_id=:chat and c.status='REMOVED' and r.finished_at>=w.start),
                  (select count(*) from admin_event where chat_id in (:chat,0) and kind='API_ERROR' and created_at>=w.start),
                  (select max(finished_at) from cleanup_runs where chat_id=:chat and status='COMPLETED' and not dry_run),
                  (select max(finished_at) from cleanup_runs where chat_id=:chat and status='COMPLETED')
                from bounds w
                """)
                .param("chat", chat).param("days", days).query((r, row) -> new Statistics(r.getLong(1), r.getLong(2),
                        r.getLong(3), r.getLong(4), r.getLong(5), r.getLong(6), r.getLong(7), r.getLong(8),
                        r.getLong(9), format(r.getTimestamp(10)), format(r.getTimestamp(11)))).single();
    }

    CleanupInfo cleanup(long chat) {
        if (!cleanup.configured()) {
            return new CleanupInfo("OFF", "MTProto не настроен.");
        }
        String info = db.sql("""
                select case when status='COMPLETED' then case when finished_at>now()-interval '26 hours' then 'OK' else 'UNKNOWN' end
                   else 'НЕДОСТУПЕН (' || status || ')' end as health
                from cleanup_runs where chat_id=:chat and finished_at is not null and status<>'CANCELLED'
                order by finished_at desc limit 1
                """).param("chat", chat).query(String.class).optional().orElse("UNKNOWN");
        return new CleanupInfo(info, cleanupRows(chat, 1).stream().findFirst().orElse("Запусков пока нет."));
    }

    List<String> cleanupRows(long chat, int limit) {
        return db.sql("""
                select r.id,r.status,r.dry_run,r.started_at,r.finished_at,r.observed,r.reported_total,
                  count(c.user_id) filter (where c.status not in ('NOT_CONFIRMED','UNVERIFIED')) as found,
                  count(c.user_id) filter (where c.status='REMOVED') as removed,
                  count(c.user_id) filter (where c.status in ('FAILED','RATE_LIMITED','STILL_PRESENT','UNVERIFIED')) as errors
                from cleanup_runs r left join cleanup_candidates c on c.run_id=r.id where r.chat_id=:chat
                group by r.id order by r.id desc limit :limit
                """).param("chat", chat).param("limit", limit).query((r, row) -> "#" + r.getLong(1) + " · "
                        + format(r.getTimestamp(4)) + " · " + cleanupStatus(r.getString(2)) + (r.getBoolean(3) ? " · без удаления" : " · с исключением")
                        + "\n" + coverage(r.getInt(6), r.getObject(7, Integer.class))
                        + ", найдено " + r.getLong(8) + ", исключено " + r.getLong(9) + ", ошибок " + r.getLong(10)).list();
    }

    String lastCleanupPreview(long chat) {
        return db.sql("""
                select finished_at, observed, reported_total,
                    (select count(*) from cleanup_candidates c where c.run_id=r.id and c.status='DRY_RUN')
                from cleanup_runs r where chat_id=:chat and dry_run and status='COMPLETED'
                order by finished_at desc, id desc limit 1
                """).param("chat", chat).query((r, row) -> "Последняя проверка без удаления · " + format(r.getTimestamp(1))
                        + "\n" + coverage(r.getInt(2), r.getObject(3, Integer.class)) + "\nПодтверждённых кандидатов: " + r.getLong(4))
                .optional().orElse("Отчёта о проверке без удаления пока нет.");
    }

    private static String coverage(int observed, Integer total) {
        if (total == null) return "Просмотрено: " + observed + " · общее число неизвестно";
        return "Просмотрено " + observed + " из " + total + (observed < total ? " · недоступно " + (total - observed) : "");
    }

    static String healthLabel(String value) {
        return switch (value) {
            case "OK" -> "доступ подтверждён";
            case "OFF" -> "не настроен";
            case "UNKNOWN" -> "нет свежей проверки";
            default -> "проверка недоступна";
        };
    }

    private static String cleanupStatus(String state) {
        return switch (state) {
            case "COMPLETED" -> "завершено";
            case "QUEUED" -> "в очереди";
            case "RUNNING" -> "выполняется";
            case "CANCELLED" -> "отменено";
            case "RATE_LIMITED" -> "Telegram просит подождать";
            default -> "проверка недоступна";
        };
    }

    String participant(long chat, long target) {
        String known = db.sql("select status from chat_members where chat_id=:chat and user_id=:user")
                .param("chat", chat).param("user", target).query(String.class).optional().orElse("UNKNOWN");
        String status;
        try {
            status = api.member(chat, target).status() + " (Telegram)";
        } catch (TelegramException ignored) {
            status = known + " (последняя запись бота, Telegram недоступен)";
        }
        List<String> violations = db.sql("""
                select reason,created_at from spam_violations where chat_id=:chat and user_id=:user
                order by created_at desc limit 5
                """).param("chat", chat).param("user", target)
                .query((r, row) -> format(r.getTimestamp(2)) + " · " + r.getString(1)).list();
        return "ID " + target + "\nСтатус: " + status + "\nВ списке доверенных: " + (members.whitelisted(chat, target) ? "да" : "нет")
                + "\nПоследние нарушения: " + (violations.isEmpty() ? "записей нет" : "\n" + String.join("\n", violations));
    }

    Journal journal(long chat, String filter, int page) {
        var records = journalEntries(chat, filter, 9, page * 8);
        var rows = records.stream().limit(8).map(e -> e.time() + " · " + e.kind() + " · " + e.detail()).toList();
        return new Journal(rows, records.size() > 8);
    }

    List<JournalEntry> journalEntries(long chat, String filter, int limit, int offset) {
        return db.sql("""
                with entries as (
                    select created_at t, kind k, detail d from admin_event
                      where (chat_id=:chat and kind not in ('CAPTCHA_TRACE','CAPTCHA_JOIN_TRACE')) or (chat_id=0 and kind='API_ERROR')
                    union all
                    select coalesce(finished_at,created_at),kind,state from moderation_actions where chat_id=:chat
                      and kind in ('CAPTCHA_PROMPT','CAPTCHA_MUTE','CAPTCHA_FINISH','SPAM_BAN','SPAM_MUTE')
                    union all
                    select coalesce(finished_at,started_at),'CLEANUP',status || ' #' || id from cleanup_runs where chat_id=:chat
                    union all
                    select finished_at,'CAPTCHA_PASSED','' from captcha_challenges
                    where :filter='mini' and chat_id=:chat and state='PASSED' and finished_at is not null
                )
                select t,k,d from entries where :filter='all'
                    or (:filter='captcha' and k like 'CAPTCHA_%')
                    or (:filter='blocks' and k in ('BAN','UNBAN','CAPTCHA_BAN','CAPTCHA_KICK','SPAM_BAN','SPAM_MUTE','BLOCK_ATTEMPT'))
                    or (:filter='cleanup' and k like 'CLEANUP%')
                    or (:filter='errors' and (k='API_ERROR' or d in ('FAILED','UNAVAILABLE','RATE_LIMITED')))
                    or (:filter='mini' and k in ('SETTING','PANIC','CAPTCHA_PROMPT','CAPTCHA_MUTE','CAPTCHA_FINISH',
                        'CAPTCHA_PASSED','CAPTCHA_KICK','CAPTCHA_BAN','SPAM_FLAG','SPAM_BAN','SPAM_MUTE','BAN','UNBAN','CLEANUP','API_ERROR'))
                order by t desc,k,d limit :limit offset :offset
                """).param("chat", chat).param("filter", filter).param("limit", limit).param("offset", offset)
                .query((r, row) -> new JournalEntry(format(r.getTimestamp(1)), r.getString(2), r.getString(3))).list();
    }

    List<JoinEvidence> recentJoins(long chat) {
        return db.sql("""
                with joins as (
                    select j.*, lead(joined_at) over (partition by user_id order by joined_at) next_join
                    from member_join_observation j where chat_id=:chat and joined_at>=now()-interval '30 days'
                ), recent as (select * from joins order by joined_at desc,user_id limit 30)
                select j.joined_at,j.user_id,
                    extract(epoch from c.expires_at-j.joined_at)::int,c.message_id is not null,c.state,
                    prompt.state,finish.state,
                    coalesce(finish.payload='no_answer',false) or coalesce(notes.silent,false),
                    coalesce(notes.wrong,false) or coalesce(c.state='EXPIRED' and finish.payload='',false),
                    coalesce(notes.confirmed_sanction,sanction.kind),
                    coalesce(notes.reason, case when c.id is null then link.value else null end),
                    case when coalesce(notes.confirmed_sanction,sanction.kind)='KICK' and finish.state='DONE'
                           and finish.finished_at>=c.expires_at
                         then round(extract(epoch from finish.finished_at-j.joined_at),2) end
                from recent j
                left join lateral (
                    select split_part(detail,':',3) as value from admin_event
                    where chat_id=j.chat_id and kind='CAPTCHA_JOIN_TRACE' and created_at>=j.joined_at-interval '5 seconds'
                      and created_at<=j.joined_at+interval '5 minutes'
                      and split_part(detail,':',1)=j.user_id::text
                      and split_part(detail,':',2)=extract(epoch from j.joined_at)::bigint::text
                    order by id desc limit 1
                ) link on true
                left join lateral (
                    select c.* from captcha_challenges c
                    where c.chat_id=j.chat_id and c.user_id=j.user_id and not c.join_request
                      and (c.id::text=link.value or (link.value is null and c.expires_at>j.joined_at
                           and c.expires_at<=j.joined_at+interval '240 seconds' and exists (
                               select 1 from moderation_actions a where a.challenge_id=c.id and a.kind='CAPTCHA_PROMPT'
                               and a.created_at>=j.joined_at and a.created_at<c.expires_at
                               and (j.next_join is null or a.created_at<j.next_join))))
                    order by c.expires_at limit 1
                ) c on true
                left join moderation_actions prompt on prompt.dedupe_key='prompt:' || c.id
                left join moderation_actions finish on finish.dedupe_key='finish:' || c.id
                left join lateral (
                    select bool_or(split_part(detail,':',2)='NO_REPLY') silent,
                           bool_or(split_part(detail,':',2)='WRONG_ANSWER') wrong,
                           case when bool_or(split_part(detail,':',2)='KICKED') then 'KICK'
                                when bool_or(split_part(detail,':',2)='TEMP_BAN') then 'CAPTCHA_TIMEOUT' end confirmed_sanction,
                           (array_agg(split_part(detail,':',2) order by id desc) filter
                              (where split_part(detail,':',2) not in ('NO_REPLY','WRONG_ANSWER','KICKED','TEMP_BAN')))[1] reason
                    from admin_event where chat_id=j.chat_id and kind='CAPTCHA_TRACE'
                      and created_at>=j.joined_at-interval '5 seconds' and split_part(detail,':',1)=c.id::text
                ) notes on true
                left join lateral (
                    select s.kind from sanction_history s
                    where s.chat_id=j.chat_id and s.user_id=j.user_id and s.source='CAPTCHA' and s.status='APPLIED'
                      and finish.state='DONE' and c.message_id is not null
                      and s.kind=case when finish.payload='no_answer' then 'KICK' else 'CAPTCHA_TIMEOUT' end
                      and s.created_at>=finish.created_at and s.created_at<=finish.finished_at
                    order by s.id desc limit 1
                ) sanction on true
                order by j.joined_at desc,j.user_id
                """).param("chat", chat).query((r, row) -> new JoinEvidence(format(r.getTimestamp(1)), r.getString(2),
                        r.getObject(3, Integer.class), r.getBoolean(4), r.getString(5), r.getString(6), r.getString(7),
                        r.getBoolean(8), r.getBoolean(9), r.getString(10), r.getString(11), r.getBigDecimal(12))).list();
    }

    private String format(java.sql.Timestamp date) {
        return date == null ? "UNKNOWN" : time.format(date.toInstant());
    }
}
