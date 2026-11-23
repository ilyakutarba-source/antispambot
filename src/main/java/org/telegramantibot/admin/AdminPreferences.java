package org.telegramantibot.admin;

import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

@Component
public class AdminPreferences {
    public enum Key {
        CAPTCHA, SPAM, AUTO_BAN, OBSERVATION, CAPTCHA_SECONDS, CAPTCHA_TIMEOUT_KICK, RATE_COUNT, DENIED_HOSTS,
        CLEANUP_SCHEDULE, CLEANUP_LIMIT, REPORT_CRON, REPORT, SPAM_ALERT, MASS_SPAM,
        CLEANUP_ALERT, CLEANUP_ERROR, API_ALERT, MTPROTO_ALERT, PANIC_ALERT,
        RAID, RAID_WINDOW, RAID_THRESHOLD, RAID_MINUTES, RAID_CAP, PROBATION, PROBATION_HOURS,
        PROBATION_RATE, PROBATION_LINKS, EDITED_MESSAGES, LINKS, BLACKLIST, REPORTS, BACKUP_ALERT, ADVANCED_ENFORCE
    }

    private final JdbcClient db;
    private final String cleanupDefault;
    private final String reportDefault;

    public AdminPreferences(JdbcClient db, @Value("${cleanup.cron}") String cleanupDefault,
                            @Value("${telegram.owner-report-cron}") String reportDefault) {
        this.db = db;
        this.cleanupDefault = cleanupDefault;
        this.reportDefault = reportDefault;
        validateCron(cleanupDefault);
        validateCron(reportDefault);
    }

    public String text(long chat, Key key, String fallback) {
        return db.sql("select value from admin_setting where chat_id=:chat and name=:name")
                .param("chat", chat).param("name", key.name()).query(String.class).optional().orElse(fallback);
    }

    public boolean flag(long chat, Key key, boolean fallback) {
        return Boolean.parseBoolean(text(chat, key, Boolean.toString(fallback)));
    }

    public int number(long chat, Key key, int fallback) {
        return Integer.parseInt(text(chat, key, Integer.toString(fallback)));
    }

    public String cleanupCron(long chat) {
        return text(chat, Key.CLEANUP_SCHEDULE, cleanupDefault);
    }

    public String reportCron() {
        return text(0, Key.REPORT_CRON, reportDefault);
    }

    public static boolean due(String cron, ZonedDateTime time) {
        if ("-".equals(cron)) {
            return false;
        }
        ZonedDateTime minute = time.truncatedTo(ChronoUnit.MINUTES);
        ZonedDateTime next = CronExpression.parse(cron).next(minute.minusSeconds(1));
        return next != null && !next.isAfter(time) && next.isBefore(minute.plusMinutes(1));
    }

    private static void validateCron(String cron) {
        if (!"-".equals(cron)) {
            CronExpression.parse(cron);
        }
    }

    void set(long chat, Key key, String value) {
        db.sql("""
                insert into admin_setting (chat_id,name,value) values (:chat,:name,:value)
                on conflict (chat_id,name) do update set value=excluded.value
                """).param("chat", chat).param("name", key.name()).param("value", value).update();
    }

    public void event(long chat, String kind, String detail) {
        db.sql("insert into admin_event (chat_id,kind,detail) values (:chat,:kind,:detail)")
                .param("chat", chat).param("kind", kind).param("detail", detail).update();
    }

    public boolean seenRecently(long chat, String kind, String detail) {
        return db.sql("""
                select exists(select 1 from admin_event where chat_id=:chat and kind=:kind and detail=:detail
                    and created_at >= now() - interval '30 minutes')
                """).param("chat", chat).param("kind", kind).param("detail", detail).query(Boolean.class).single();
    }
}
