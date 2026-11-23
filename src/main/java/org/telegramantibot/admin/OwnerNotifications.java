package org.telegramantibot.admin;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.telegramantibot.cleanup.ParticipantProvider;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.storage.PgLease;
import org.telegramantibot.telegram.BotApi;
import org.telegramantibot.telegram.PollingHealth;
import org.telegramantibot.telegram.TelegramException;

@Component
public class OwnerNotifications {
    private static final Logger LOG = LoggerFactory.getLogger(OwnerNotifications.class);

    private final OwnerAccess owner;
    private final TelegramSettings settings;
    private final BotApi api;
    private final PollingHealth health;
    private final ParticipantProvider participants;
    private final JdbcClient db;
    private final PgLease lease;
    private final Clock clock;
    private final boolean enabled;
    private final AdminPreferences preferences;
    private final ZoneId zone;
    private Instant retryAt = Instant.EPOCH;
    private Instant notifiedRecovery;
    private Instant notifiedFailure;
    private boolean started;

    public OwnerNotifications(OwnerAccess owner, TelegramSettings settings, BotApi api, PollingHealth health,
                              ParticipantProvider participants, JdbcClient db, PgLease lease, Clock clock,
                              @Value("${workers.enabled:true}") boolean enabled, AdminPreferences preferences,
                              @Value("${cleanup.zone}") String zone) {
        this.owner = owner;
        this.settings = settings;
        this.api = api;
        this.health = health;
        this.participants = participants;
        this.db = db;
        this.lease = lease;
        this.clock = clock;
        this.enabled = enabled;
        this.preferences = preferences;
        this.zone = ZoneId.of(zone);
    }

    public boolean send(Key category, String text) {
        return active() && preferences.flag(0, category, true) && send(text);
    }

    public synchronized boolean send(String text) {
        if (!active() || clock.instant().isBefore(retryAt)) {
            return false;
        }
        try {
            api.send(owner.ownerId(), text, Map.of("disable_notification", true));
            retryAt = Instant.EPOCH;
            return true;
        } catch (TelegramException exception) {
            retryAt = clock.instant().plusSeconds(Math.max(60, exception.delaySeconds(1)));
            LOG.warn("Owner notification was undelivered (code {})", exception.code());
            return false;
        }
    }

    @Scheduled(fixedDelay = 10000)
    public void lifecycle() {
        if (!active()) {
            return;
        }
        var state = health.snapshot();
        if (health.available() && !started) {
            started = send(Key.API_ALERT, "Telegram AntiBot Moderator запущен. Приём обновлений подтверждён.");
        }
        if (health.available() && state.recoveredOutage() != null && !state.recoveredOutage().equals(notifiedRecovery)
                && send(Key.API_ALERT, "Приём обновлений восстановлен после длительного перерыва. Начало: " + state.recoveredOutage())) {
            notifiedRecovery = state.recoveredOutage();
        }
        if (state.internalFailure() && state.outage() != null && !state.outage().equals(notifiedFailure)
                && send(Key.API_ALERT, "Сбой обработки обновлений. Автоматические санкции приостановлены до восстановления.")) {
            notifiedFailure = state.outage();
        }
    }

    @EventListener(ContextClosedEvent.class)
    public void stopped() {
        if (started && health.available()) {
            send(Key.API_ALERT, "Telegram AntiBot Moderator завершает работу.");
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void daily() {
        if (!active() || !health.available() || !preferences.flag(0, Key.REPORT, true)) {
            return;
        }
        ZonedDateTime time = ZonedDateTime.now(clock.withZone(zone));
        if (!AdminPreferences.due(preferences.reportCron(), time)) return;
        lease.run(4, 0, () -> {
            for (long chat : settings.chatIds()) {
                if (chat < 0 && db.sql("""
                        insert into owner_report_delivery (owner_id,chat_id,delivery_date) values (:owner,:chat,:date)
                        on conflict do nothing
                        """).param("owner", owner.ownerId()).param("chat", chat).param("date", time.toLocalDate()).update() == 1) {
                    send(Key.REPORT, dailySummary(chat));
                }
            }
        });
    }

    @Scheduled(fixedDelay = 60000)
    public void massSpam() {
        if (!active() || !health.available() || !preferences.flag(0, Key.MASS_SPAM, true)) return;
        lease.run(4, 1, () -> {
            for (long chat : settings.chatIds()) {
                long count = db.sql("""
                        select count(*) from admin_event where chat_id=:chat and kind='SPAM_FLAG'
                          and detail='COORDINATED_SPAM' and created_at>=now()-interval '10 minutes'
                          and not exists(select 1 from admin_event where chat_id=:chat and kind='MASS_SPAM_ALERT'
                              and created_at>=now()-interval '30 minutes')
                        """).param("chat", chat).query(Long.class).single();
                if (count >= 2 && send(Key.MASS_SPAM, "Скоординированные нарушения в группе " + chat + " · " + count + ".")) {
                    preferences.event(chat, "MASS_SPAM_ALERT", Long.toString(count));
                }
            }
        });
    }

    private String dailySummary(long chat) {
        return db.sql("""
                with latest as (select id,observed,status from cleanup_runs
                    where chat_id=:chat and finished_at >= now() - interval '24 hours' order by id desc limit 1)
                select (select observed from latest), (select status from latest),
                  (select count(*) from cleanup_candidates where run_id=(select id from latest) and status='REMOVED'),
                  (select count(*) from captcha_challenges where chat_id=:chat and state='PASSED'
                    and finished_at >= now() - interval '24 hours'),
                  (select count(*) from captcha_challenges where chat_id=:chat and state='EXPIRED'
                    and finished_at >= now() - interval '24 hours'),
                  (select count(*) from moderation_actions where chat_id=:chat and kind='SPAM_BAN' and state='DONE'
                    and finished_at >= now() - interval '24 hours'),
                  (select count(*) from moderation_actions where chat_id=:chat and state='FAILED'
                    and finished_at >= now() - interval '24 hours'),
                  (select count(*) from cleanup_candidates where run_id=(select id from latest)
                    and status in ('FAILED','UNVERIFIED','STILL_PRESENT','RATE_LIMITED'))
                """).param("chat", chat).query((rs, row) -> {
            Integer observed = rs.getObject(1, Integer.class);
            String cleanup = observed == null ? "за сутки не выполнялась" : rs.getString(2) + ", просмотрено " + observed;
            return "Telegram AntiBot Moderator · отчёт за сутки\nГруппа " + chat + "\nОчистка: " + cleanup
                    + "\nПодтверждённо удалено: " + rs.getLong(3)
                    + "\nCAPTCHA пройдено: " + rs.getLong(4) + ". Неверный ответ и истечение срока: " + rs.getLong(5)
                    + "\nПостоянных блокировок за спам: " + rs.getLong(6) + ". Ошибок действий: " + rs.getLong(7)
                    + ". Ошибок кандидатов очистки: " + rs.getLong(8)
                    + "\nTelegram API: " + (health.available() ? "доступен" : "нет свежего ответа")
                    + ". MTProto: " + (participants.configured() ? "настроен, состояние см. в отчёте очистки" : "выключен");
        }).single();
    }

    private boolean active() {
        return enabled && settings.online() && owner.ownerId() > 0;
    }
}
