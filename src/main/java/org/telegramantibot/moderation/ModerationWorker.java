package org.telegramantibot.moderation;

import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.telegramantibot.admin.AdminCommands;
import org.telegramantibot.admin.AdminPanel;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.admin.OwnerNotifications;
import org.telegramantibot.captcha.CaptchaService;
import org.telegramantibot.backup.BackupHealth;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.spam.SpamService;
import org.telegramantibot.spam.AdvancedSpam;
import org.telegramantibot.storage.ActionStore;
import org.telegramantibot.storage.ActionStore.Action;
import org.telegramantibot.storage.PgLease;
import org.telegramantibot.telegram.TelegramException;

@Component
@ConditionalOnProperty(name = "workers.enabled", matchIfMissing = true)
public class ModerationWorker {
    private final TelegramSettings settings;
    private final PgLease lease;
    private final TransactionTemplate transaction;
    private final ActionStore actions;
    private final CaptchaService captcha;
    private final SpamService spam;
    private final AdminCommands commands;
    private final Clock clock;
    private final OwnerNotifications notifications;
    private final AdminPanel panel;
    private final AdvancedSpam policy;
    private final GroupReports reports;
    private final AdvancedProtection advanced;
    private final BackupHealth backup;

    public ModerationWorker(TelegramSettings settings, PgLease lease, TransactionTemplate transaction,
                            ActionStore actions, CaptchaService captcha, SpamService spam,
                            AdminCommands commands, Clock clock, OwnerNotifications notifications, AdminPanel panel,
                            AdvancedSpam policy, GroupReports reports, AdvancedProtection advanced, BackupHealth backup) {
        this.settings = settings;
        this.lease = lease;
        this.transaction = transaction;
        this.actions = actions;
        this.captcha = captcha;
        this.spam = spam;
        this.commands = commands;
        this.clock = clock;
        this.notifications = notifications;
        this.panel = panel;
        this.policy = policy;
        this.reports = reports;
        this.advanced = advanced;
        this.backup = backup;
    }

    @Scheduled(fixedDelay = 150)
    public void work() {
        if (settings.online() && !settings.chatIds().isEmpty()) {
            lease.run(2, 0, () -> {
                Action completed = transaction.execute(status -> actions.next().filter(action -> {
                    if (isPanel(action)) {
                        actions.claimPanel(action);
                        return true;
                    }
                    if (action.kind() == ActionStore.Kind.POLICY_ACTION) {
                        actions.claimOnce(action);
                        return true;
                    }
                    return execute(action);
                }).orElse(null));
                if (completed != null && isPanel(completed)) {
                    try {
                        actions.finish(completed, panel.process(completed) ? "DONE" : "SKIPPED", "panel_processed");
                    } catch (RuntimeException exception) {
                        actions.finish(completed, "FAILED", "panel_" + exception.getClass().getSimpleName());
                    }
                }
                if (completed != null && completed.kind() == ActionStore.Kind.POLICY_ACTION) {
                    try {
                        boolean applied = policy.execute(completed);
                        actions.finish(completed, applied ? "DONE" : "SKIPPED", applied ? "" : "preconditions_not_met");
                        if (applied && completed.payload().endsWith(":true")) {
                            notifications.send(Key.SPAM_ALERT, "Применено правило к отредактированному сообщению в группе " + completed.chat() + ".");
                        }
                    } catch (TelegramException ex) {
                        actions.finish(completed, "FAILED", "telegram_" + ex.code());
                    } catch (RuntimeException ex) {
                        actions.finish(completed, "FAILED", "policy_" + ex.getClass().getSimpleName());
                    }
                }
                if (completed != null && completed.kind() == ActionStore.Kind.SPAM_BAN) {
                    notifications.send(Key.SPAM_ALERT, "Применена постоянная блокировка за спам в группе " + completed.chat()
                            + ". Причина: " + completed.payload() + ".");
                } else if (completed != null && completed.kind() == ActionStore.Kind.SPAM_MUTE) {
                    notifications.send(Key.SPAM_ALERT, "Применено временное ограничение за спам в группе " + completed.chat() + ".");
                }
            });
        }
    }

    private static boolean isPanel(Action action) {
        return action.kind() == ActionStore.Kind.PANEL_CALLBACK || action.kind() == ActionStore.Kind.PANEL_INPUT
                || action.kind() == ActionStore.Kind.REPORT_CALLBACK;
    }

    @Scheduled(fixedDelay = 1000)
    public void expire() {
        if (settings.online() && !settings.chatIds().isEmpty()) {
            captcha.expire();
        }
    }

    @Scheduled(fixedDelay = 15000)
    public void advancedMaintenance() {
        if (settings.online() && !settings.chatIds().isEmpty()) {
            lease.run(2, 1, () -> {
                advanced.expire();
                advanced.notifyOwner();
                reports.deliver();
            });
        }
    }

    @Scheduled(fixedDelay = 60000)
    public void monitorBackup() {
        if (settings.online()) lease.run(2, 2, backup::check);
    }

    private boolean execute(Action action) {
        try {
            boolean completed = switch (action.kind()) {
                case CAPTCHA_PROMPT, CAPTCHA_MUTE, CAPTCHA_FINISH, CAPTCHA_DELETE, CALLBACK_ANSWER, TRUSTED_JOIN ->
                        captcha.execute(action);
                case SPAM_MUTE, SPAM_BAN -> spam.execute(action);
                case COMMAND -> false;
                case OWNER_COMMAND, WHOAMI -> commands.execute(action);
                case REPORT_REPLY -> reports.reply(action);
                case PANEL_CALLBACK, PANEL_INPUT, REPORT_CALLBACK, POLICY_ACTION ->
                        throw new IllegalStateException("Claimed operations must run outside the claim transaction");
            };
            actions.finish(action, completed ? "DONE" : "SKIPPED", completed ? "" : "preconditions_not_met");
            return completed;
        } catch (AdminCommands.ReplyFailure exception) {
            actions.finish(action, "FAILED", "reply_only: " + exception.getMessage());
        } catch (TelegramException exception) {
            boolean safeToReplay = exception.code() == 429
                    || (action.kind() == ActionStore.Kind.CAPTCHA_DELETE && exception.retryable());
            if (safeToReplay && action.attempts() < 3 && !action.createdAt().plusSeconds(300).isBefore(clock.instant())) {
                actions.defer(action, exception.delaySeconds(action.attempts()), exception.getMessage());
            } else {
                actions.finish(action, "FAILED", exception.getMessage());
            }
        }
        return false;
    }
}
