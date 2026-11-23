package org.telegramantibot.cleanup;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.telegramantibot.admin.AdminPreferences;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.cleanup.CleanupReportService.Run;
import org.telegramantibot.cleanup.ParticipantProvider.Status;
import org.telegramantibot.config.CleanupSettings;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.moderation.ModerationGuard;
import org.telegramantibot.moderation.Sanctions;
import org.telegramantibot.telegram.BotApi;
import org.telegramantibot.telegram.TelegramException;

@Service
public class DeletedAccountCleanupService {
    private static final Logger LOG = LoggerFactory.getLogger(DeletedAccountCleanupService.class);
    private final ParticipantProvider provider;
    private final DeletedAccountDetector detector;
    private final CleanupReportService reports;
    private final CleanupSettings settings;
    private final TelegramSettings telegram;
    private final ModerationGuard guard;
    private final BotApi api;
    private final Clock clock;
    private final AdminPreferences preferences;
    private final Sanctions sanctions;

    public DeletedAccountCleanupService(ParticipantProvider provider, DeletedAccountDetector detector,
            CleanupReportService reports, CleanupSettings settings, TelegramSettings telegram,
            ModerationGuard guard, BotApi api, Clock clock, AdminPreferences preferences, Sanctions sanctions) {
        this.provider = provider;
        this.detector = detector;
        this.reports = reports;
        this.settings = settings;
        this.telegram = telegram;
        this.guard = guard;
        this.api = api;
        this.clock = clock;
        this.preferences = preferences;
        this.sanctions = sanctions;
    }

    public boolean dryRun(long chat) {
        return settings.dryRun() || !guard.cleanupEnabled(chat) || guard.panic(chat)
                || preferences.flag(chat, Key.OBSERVATION, false);
    }

    public int actionLimit(long chat) {
        return Math.min(settings.actionLimit(), preferences.number(chat, Key.CLEANUP_LIMIT, settings.actionLimit()));
    }

    public boolean configured() {
        return provider.configured();
    }

    public void run(Run run) {
        if (run.scheduled() != null && "-".equals(preferences.cleanupCron(run.chat()))) {
            reports.finish(run.id(), "CANCELLED", 0, null, "schedule_disabled", null);
            return;
        }
        boolean dry = run.dryRun() || dryRun(run.chat()) || !guard.telegramAvailable();
        int limit = Math.min(actionLimit(run.chat()), run.confirmedLimit() == null ? Integer.MAX_VALUE : run.confirmedLimit());
        reports.begin(run.id(), dry);
        int observed = 0;
        Integer total = null;
        try {
            if (!telegram.online() || !telegram.chatIds().contains(run.chat())) {
                reports.finish(run.id(), "UNAVAILABLE", 0, null, "chat_not_enabled", null);
                return;
            }
            var scan = retry(() -> provider.scan(run.chat()));
            Instant evidenceExpires = clock.instant().plusSeconds(120);
            observed = scan.observed();
            total = scan.reportedTotal();
            if (scan.status() == Status.RATE_LIMITED) {
                reports.finish(run.id(), scan.status().name(), observed, total, scan.detail(),
                        clock.instant().plusSeconds(Math.max(60, scan.retryAfterSeconds())));
                return;
            }
            // Bot API provides a separate total when MTProto cannot enumerate any participants.
            try {
                var count = api.call("getChatMemberCount", Map.of("chat_id", run.chat()));
                if (count.isIntegralNumber() && count.asInt() >= 0) {
                    total = total == null ? count.asInt() : Math.max(total, count.asInt());
                }
            } catch (TelegramException exception) {
                if (exception.code() == 429) {
                    throw exception;
                }
            }
            if (scan.status() != Status.OK) {
                reports.finish(run.id(), scan.status().name(), observed, total, scan.detail(), null);
                return;
            }
            int used = reports.usedBudget(run.id());
            var seen = new HashSet<Long>();
            for (var candidate : scan.candidates()) {
                long user = candidate.id();
                if (!seen.add(user) || guard.trusted(run.chat(), user)) {
                    continue;
                }
                String previous = reports.candidateStatus(run.id(), user).orElse("");
                if (!previous.isEmpty() && !"IN_PROGRESS".equals(previous)) {
                    continue;
                }
                if (!detector.confirmed(candidate)) {
                    reports.candidate(run.id(), user, "NOT_CONFIRMED", candidate.deletion().name());
                } else if (dry || !guard.automaticCleanup(run.chat(), user)) {
                    reports.candidate(run.id(), user, dry ? "DRY_RUN" : "PROTECTED_OR_DISABLED", "");
                } else if (!"IN_PROGRESS".equals(previous) && used >= Math.min(limit, actionLimit(run.chat()))) {
                    reports.candidate(run.id(), user, "LIMIT_REACHED", "");
                } else if (clock.instant().isBefore(evidenceExpires)) {
                    boolean reserved = "IN_PROGRESS".equals(previous);
                    if (!reserved) {
                        reports.candidate(run.id(), user, "IN_PROGRESS", "");
                        used++;
                    }
                    process(run, user, reserved, evidenceExpires);
                } else {
                    reports.candidate(run.id(), user, "EVIDENCE_EXPIRED", "");
                }
            }
            reports.finish(run.id(), "COMPLETED", observed, total, scan.detail(), null);
        } catch (TelegramException exception) {
            boolean throttled = exception.code() == 429;
            reports.finish(run.id(), throttled ? "RATE_LIMITED" : "FAILED", observed, total,
                    exception.getMessage(), throttled ? clock.instant().plusSeconds(exception.delaySeconds(1)) : null);
        } catch (IllegalStateException exception) {
            reports.finish(run.id(), "FAILED", observed, total, "worker_interrupted", null);
            LOG.warn("Cleanup #{} was interrupted", run.id());
        } finally {
            reports.closeInterruptedCandidates(run.id());
        }
    }

    private void process(Run run, long user, boolean reserved, Instant evidenceExpires) {
        long chat = run.chat();
        try {
            String result = retry(() -> {
                if (dryRun(chat) || !guard.automaticCleanup(chat, user) || !clock.instant().isBefore(evidenceExpires)) {
                    return "PROTECTED_OR_DISABLED";
                }
                if (!guard.canRestrict(chat)) {
                    return "BOT_RIGHTS_MISSING";
                }
                var member = api.member(chat, user);
                if (guard.protectedTarget(member)) {
                    return "PROTECTED_OR_DISABLED";
                }
                if (!member.present()) {
                    return reserved && "kicked".equals(member.status()) ? "UNVERIFIED" : "ALREADY_ABSENT";
                }
                if (!guard.automaticCleanup(chat, user) || !clock.instant().isBefore(evidenceExpires)) {
                    return "PROTECTED_OR_DISABLED";
                }
                var confirmation = provider.confirm(chat, user);
                if (confirmation.status() == Status.RATE_LIMITED) {
                    throw new TelegramException("mtprotoConfirmation", 429, Math.max(60, confirmation.retryAfterSeconds()));
                }
                if (confirmation.status() != Status.OK || confirmation.candidates().stream()
                        .noneMatch(candidate -> candidate.id() == user && detector.confirmed(candidate))) {
                    return "NOT_CONFIRMED";
                }
                if (dryRun(chat) || !guard.automaticCleanup(chat, user) || !guard.canRestrict(chat)
                        || !clock.instant().isBefore(evidenceExpires)) {
                    return "PROTECTED_OR_DISABLED";
                }
                member = api.member(chat, user);
                if (!member.present() || guard.protectedTarget(member)) {
                    return "PROTECTED_OR_DISABLED";
                }
                try {
                    sanctions.apply(null, chat, user, Sanctions.Kind.KICK, "CLEANUP", "Подтверждённое удаление аккаунта", Instant.EPOCH,
                            () -> api.ban(chat, user, Instant.EPOCH));
                } catch (TelegramException exception) {
                    if (exception.code() == 0 || exception.code() >= 500) {
                        return "BAN_UNCERTAIN";
                    }
                    throw exception;
                }
                return "BAN_ACCEPTED";
            });
            if ("BAN_ACCEPTED".equals(result)) {
                verifyRemoval(run, user);
            } else if ("BAN_UNCERTAIN".equals(result)) {
                reports.candidate(run.id(), user, "UNVERIFIED", "telegram_acknowledgment_missing");
            } else {
                reports.candidate(run.id(), user, result, "");
            }
        } catch (TelegramException exception) {
            String state = reports.candidateStatus(run.id(), user).orElse("");
            if (!"UNVERIFIED".equals(state)) {
                reports.candidate(run.id(), user, exception.code() == 429 ? "RATE_LIMITED" : "FAILED",
                        exception.getMessage());
            }
            if (exception.code() == 429) {
                throw exception;
            }
        }
    }

    private void verifyRemoval(Run run, long user) {
        try {
            var member = retry(() -> api.member(run.chat(), user));
            if (member.present()) {
                waitForTelegram(1);
                member = retry(() -> api.member(run.chat(), user));
            }
            String result = "kicked".equals(member.status()) ? "REMOVED" : member.present() ? "STILL_PRESENT" : "UNVERIFIED";
            reports.candidate(run.id(), user, result, "");
        } catch (TelegramException exception) {
            reports.candidate(run.id(), user, "UNVERIFIED", exception.getMessage());
            if (exception.code() == 429) {
                throw exception;
            }
        }
    }

    private static <T> T retry(java.util.function.Supplier<T> operation) {
        for (int attempt = 0; ; attempt++) {
            try {
                return operation.get();
            } catch (TelegramException exception) {
                long delay = exception.delaySeconds(attempt);
                if (!exception.retryable() || attempt >= 2 || delay > 5) {
                    throw exception;
                }
                waitForTelegram(delay);
            }
        }
    }

    private static void waitForTelegram(long seconds) {
        try {
            Thread.sleep(java.time.Duration.ofSeconds(seconds));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Cleanup interrupted");
        }
    }
}
