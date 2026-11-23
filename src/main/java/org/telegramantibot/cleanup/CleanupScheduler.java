package org.telegramantibot.cleanup;

import java.time.Clock;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.telegramantibot.config.CleanupSettings;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.admin.OwnerNotifications;
import org.telegramantibot.admin.AdminPreferences;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.storage.PgLease;

@Component
@ConditionalOnProperty(name = "workers.enabled", matchIfMissing = true)
public class CleanupScheduler {
    private final TelegramSettings telegram;
    private final CleanupSettings settings;
    private final CleanupReportService reports;
    private final DeletedAccountCleanupService service;
    private final PgLease lease;
    private final OwnerNotifications notifications;
    private final Clock clock;
    private final ZoneId zone;
    private final AdminPreferences preferences;

    public CleanupScheduler(TelegramSettings telegram, CleanupSettings settings, CleanupReportService reports,
                            DeletedAccountCleanupService service, PgLease lease, OwnerNotifications notifications,
                            Clock clock, @Value("${cleanup.zone}") String zone, AdminPreferences preferences) {
        this.telegram = telegram;
        this.settings = settings;
        this.reports = reports;
        this.service = service;
        this.lease = lease;
        this.notifications = notifications;
        this.clock = clock;
        this.zone = ZoneId.of(zone);
        this.preferences = preferences;
    }

    @Scheduled(fixedDelay = 15000)
    public void schedule() {
        if (telegram.online()) {
            lease.run(3, 1, () -> {
                ZonedDateTime time = ZonedDateTime.now(clock.withZone(zone));
                for (long chat : settings.liveChatIds()) {
                    if (chat < 0 && telegram.chatIds().contains(chat)
                            && AdminPreferences.due(preferences.cleanupCron(chat), time)) {
                        reports.request(chat, service.dryRun(chat), time.toLocalDate());
                    }
                }
            });
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void work() {
        if (telegram.online() && !telegram.chatIds().isEmpty()) {
            lease.run(3, 0, () -> reports.next().ifPresent(run -> {
                service.run(run);
                String result = reports.status(run.id());
                if ("CANCELLED".equals(result)) return;
                boolean success = "COMPLETED".equals(result);
                if (!success) {
                    boolean repeated = preferences.seenRecently(run.chat(), "CLEANUP_ERROR", result);
                    preferences.event(run.chat(), "CLEANUP_ERROR", result);
                    if ("UNAVAILABLE".equals(result) || "NOT_CONFIGURED".equals(result)) {
                        preferences.event(run.chat(), "MTPROTO_ERROR", result);
                        if (!repeated) notifications.send(Key.MTPROTO_ALERT, "MTProto недоступен для группы " + run.chat() + ".");
                    }
                    if (repeated) return;
                }
                notifications.send(success ? Key.CLEANUP_ALERT : Key.CLEANUP_ERROR,
                        "Очистка группы " + run.chat() + " · #" + run.id() + " · " + result + "\n" + reports.detailsFor(run.id()));
            }));
        }
    }
}
