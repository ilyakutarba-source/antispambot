package org.telegramantibot.admin;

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
                .param("chat", chat).param("days", days).query((r, row) ->
                        "Участников: " + groupSize + "\nВступлений за 24 часа: " + r.getLong(1) + ", за 7 дней: " + r.getLong(2)
                        + "\nCAPTCHA успешно: " + r.getLong(3) + ", не пройдена: " + r.getLong(4)
                        + "\nНарушений: " + r.getLong(5) + ", ограничений: " + r.getLong(6) + ", блокировок: " + r.getLong(7)
                        + "\nИсключено удалённых аккаунтов: " + r.getLong(8) + "\nОшибок Bot API: " + r.getLong(9)
                        + "\nПоследняя реальная очистка: " + format(r.getTimestamp(10))
                        + "\nПоследняя успешная проверка MTProto: " + format(r.getTimestamp(11))
                        + "\nДо установки панели в истории вступлений есть только последние известные даты участников. Счётчики антиспама и API ведутся с установки панели.").single();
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
        var records = db.sql("""
                with entries as (
                    select created_at t, kind k, detail d from admin_event where chat_id=:chat or (chat_id=0 and kind='API_ERROR')
                    union all
                    select coalesce(finished_at,created_at),kind,state from moderation_actions where chat_id=:chat
                      and kind in ('CAPTCHA_PROMPT','CAPTCHA_MUTE','CAPTCHA_FINISH','SPAM_BAN','SPAM_MUTE')
                    union all
                    select coalesce(finished_at,started_at),'CLEANUP',status || ' #' || id from cleanup_runs where chat_id=:chat
                )
                select t,k,d from entries where :filter='all'
                    or (:filter='captcha' and k like 'CAPTCHA_%')
                    or (:filter='blocks' and k in ('BAN','UNBAN','CAPTCHA_BAN','CAPTCHA_KICK','SPAM_BAN','SPAM_MUTE','BLOCK_ATTEMPT'))
                    or (:filter='cleanup' and k like 'CLEANUP%')
                    or (:filter='errors' and (k='API_ERROR' or d in ('FAILED','UNAVAILABLE','RATE_LIMITED')))
                order by t desc,k,d limit 9 offset :offset
                """).param("chat", chat).param("filter", filter).param("offset", page * 8)
                .query((r, row) -> format(r.getTimestamp(1)) + " · " + r.getString(2) + " · " + r.getString(3)).list();
        return new Journal(records.stream().limit(8).toList(), records.size() > 8);
    }

    private String format(java.sql.Timestamp date) {
        return date == null ? "UNKNOWN" : time.format(date.toInstant());
    }
}
