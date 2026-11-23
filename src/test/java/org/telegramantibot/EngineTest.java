package org.telegramantibot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.telegramantibot.admin.AdminCommands;
import org.telegramantibot.captcha.CaptchaService;
import org.telegramantibot.captcha.CaptchaStore;
import org.telegramantibot.cleanup.CleanupReportService;
import org.telegramantibot.cleanup.CleanupScheduler;
import org.telegramantibot.cleanup.DeletedAccountCleanupService;
import org.telegramantibot.cleanup.DeletedAccountDetector;
import org.telegramantibot.cleanup.ParticipantProvider;
import org.telegramantibot.cleanup.ParticipantProvider.Deletion;
import org.telegramantibot.cleanup.ParticipantProvider.Participant;
import org.telegramantibot.cleanup.ParticipantProvider.Scan;
import org.telegramantibot.cleanup.ParticipantProvider.Status;
import org.telegramantibot.config.CleanupSettings;
import org.telegramantibot.config.ModerationSettings;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.moderation.ModerationGuard;
import org.telegramantibot.moderation.ModerationWorker;
import org.telegramantibot.spam.SpamService;
import org.telegramantibot.storage.ActionStore;
import org.telegramantibot.storage.ChatSettings;
import org.telegramantibot.storage.MemberStore;
import org.telegramantibot.storage.PgLease;
import org.telegramantibot.storage.SettingsRepository;
import org.telegramantibot.telegram.BotApi;
import org.telegramantibot.telegram.TelegramException;
import org.telegramantibot.telegram.UpdateHandler;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "workers.enabled=false", "telegram.enabled=true", "telegram.token=999:test-token",
        "telegram.chat-ids=-100123", "telegram.owner-user-id=53600000000", "moderation.enabled=true", "moderation.join-requests=true",
        "moderation.chat-ids=-100123", "moderation.captcha-enabled=true", "moderation.spam-restrictions=true", "moderation.spam-bans=true",
        "spam.denied-hosts=spam.invalid", "cleanup.dry-run=false", "cleanup.action-limit=2", "cleanup.live-chat-ids=-100123",
        "cleanup.cron=0 0 4 * * *", "advanced.allow-enforcement=true"
})
@Import(EngineTest.Fixtures.class)
class EngineTest {
    private static final long CHAT = -100123;
    private static final long USER = 42;
    private static final long ADMIN = 43;
    private static final long BOT = 999;
    private static final long DM = 53600000000L;
    private static final long OWNER = DM;

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.10-bookworm");

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired JdbcClient db;
    @Autowired ObjectMapper mapper;
    @Autowired org.springframework.context.ApplicationContext context;
    @Autowired UpdateHandler updates;
    @Autowired CaptchaService captcha;
    @Autowired TelegramSettings telegram;
    @Autowired ModerationSettings moderation;
    @Autowired ModerationGuard guard;
    @Autowired PgLease lease;
    @Autowired TransactionTemplate transaction;
    @Autowired ActionStore actions;
    @Autowired SpamService spam;
    @Autowired AdminCommands commands;
    @Autowired MemberStore members;
    @Autowired SettingsRepository chatSettings;
    @Autowired CaptchaStore challenges;
    @Autowired TestClock clock;
    @Autowired org.telegramantibot.telegram.PollingHealth health;
    @Autowired org.telegramantibot.admin.OwnerNotifications notifications;
    @Autowired org.telegramantibot.admin.AdminPreferences preferences;
    @Autowired org.telegramantibot.admin.AdminPanel panel;
    @Autowired org.telegramantibot.spam.AdvancedSpam policy;
    @Autowired org.telegramantibot.moderation.GroupReports groupReports;
    @Autowired org.telegramantibot.moderation.AdvancedProtection advanced;
    @Autowired org.telegramantibot.moderation.Sanctions sanctions;
    @Autowired org.telegramantibot.backup.BackupHealth backup;
    @Autowired StubBot bot;
    @Autowired CleanupReportService reports;
    @Autowired DeletedAccountCleanupService cleanup;

    @MockitoBean ParticipantProvider provider;

    private long sequence;
    private ModerationWorker worker;

    @BeforeEach
    void reset() {
        db.sql("""
                truncate moderation_actions, captcha_challenges, chat_members, processed_updates, message_signals,
                    spam_violations, whitelist, chat_settings, cleanup_runs, cleanup_candidates,
                    admin_button, admin_panel, admin_setting, admin_event, member_join_observation, owner_report_delivery,
                    raid_state, raid_signal, content_inspection, content_revision, protection_rule, user_report, sanction_history,
                    backup_health_alert restart identity
                """).update();
        sequence = 0;
        clock.now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        health.succeeded();
        bot.reset();
        worker = worker(captcha);
    }

    @Test
    void distinctRaidWavesPersistAndExpireWithoutMassSanctions() {
        setting("RAID", "true");
        for (long user = 110; user < 117; user++) join(user);
        var eighth = membershipUpdate(117, "left", "member", false);
        assertThat(count("raid_state")).isZero();
        assertThat(updates.accept(eighth)).isTrue();
        assertThat(updates.accept(eighth)).isFalse();
        assertThat(count("raid_signal")).isEqualTo(8);
        var first = advanced.raid(CHAT).orElseThrow();
        assertThat(advanced.raidActive(CHAT)).isTrue();
        clock.advance(10);
        for (long user = 120; user < 128; user++) join(user);
        assertThat(advanced.raid(CHAT).orElseThrow().until()).isAfter(first.until());
        clock.advance(16 * 60);
        advanced.expire();
        assertThat(advanced.raidActive(CHAT)).isFalse();
        assertThat(advanced.raid(CHAT).orElseThrow().ended()).isTrue();
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void probationUsesRenewedGroupTenureAndPreservesCaptchaAndExemptions() {
        setting("PROBATION", "true");
        join(USER);
        assertThat(advanced.tenure(CHAT, USER, clock.instant()).name()).isEqualTo("PROBATION");
        assertThat(state()).isEqualTo("PENDING");
        clock.advance(24 * 3600);
        assertThat(advanced.tenure(CHAT, USER, clock.instant()).name()).isEqualTo("TRUSTED_BY_TENURE");
        assertThat(members.whitelisted(CHAT, USER)).isFalse();
        membership(USER, "member", "left", false);
        clock.advance(1);
        join(USER);
        assertThat(advanced.probation(CHAT, USER, clock.instant())).isTrue();
        membership(ADMIN, "left", "administrator", false);
        assertThat(advanced.probation(CHAT, ADMIN, clock.instant())).isFalse();
        assertThat(advanced.tenure(CHAT, OWNER, clock.instant()).name()).isEqualTo("PROTECTED");
    }

    @Test
    void editedCaptionDedupeAndPanicAreEnforcedByTheWorker() {
        setting("EDITED_MESSAGES", "true");
        setting("ADVANCED_ENFORCE", "true");
        edited(USER, 20, "Исправил опечатку", false);
        edited(USER, 21, "https://spam.invalid/advert", true);
        edited(USER, 21, "https://spam.invalid/advert", true);
        assertThat(count("spam_violations")).isZero();
        assertThat(count("content_inspection")).isEqualTo(2);
        drain();
        assertThat(bot.calls("deleteMessage")).hasSize(1);
        assertThat(count("sanction_history")).isEqualTo(1);
        edited(USER, 22, "https://spam.invalid/another", false);
        db.sql("insert into chat_settings(chat_id,panic) values (:chat,true)").param("chat", CHAT).update();
        drain();
        assertThat(bot.calls("deleteMessage")).hasSize(1);
    }

    @Test
    void observationAndLaterBenignEditDoNotDeleteMessages() {
        setting("EDITED_MESSAGES", "true");
        edited(USER, 20, "https://spam.invalid", false);
        drain();
        assertThat(bot.calls("deleteMessage")).isEmpty();
        setting("ADVANCED_ENFORCE", "true");
        edited(USER, 21, "https://spam.invalid", false);
        clock.advance(1);
        edited(USER, 21, "Исправлено", false);
        drain();
        assertThat(bot.calls("deleteMessage")).isEmpty();
    }

    @Test
    void reportReplyDeliversOwnerCardAndOnlyConfirmedOwnerBanCanAct() {
        setting("REPORTS", "true");
        report(110, 0, CHAT);
        report(110, 20, -100999L);
        report(110, 20, CHAT);
        report(110, 20, CHAT);
        assertThat(count("user_report")).isOne();
        drain();
        groupReports.deliver();
        Map<String, ?> card = bot.calls("sendMessage").stream().filter(call -> Long.valueOf(OWNER).equals(call.get("chat_id"))).findFirst().orElseThrow();
        assertThat(card.get("text").toString()).contains("жалоба", "спам");
        assertThat(bot.calls("banChatMember")).isEmpty();
        openPanel();
        panelClick("🚩 Жалобы");
        panelClick("#1 · новая · спам");
        assertThat(lastPanelText()).contains("Test Group", "Причина: спам", "Сообщение: #20");
        panelClick("Заблокировать");
        assertThat(bot.calls("banChatMember")).isEmpty();
        panelCallback(USER, USER, panelMessage(), "private", panelButton("✅ Подтвердить"));
        drain();
        assertThat(bot.calls("banChatMember")).isEmpty();
        panelClick("✅ Подтвердить");
        assertThat(bot.calls("banChatMember")).hasSize(1);
        assertThat(groupReports.find(CHAT, 1).orElseThrow().status()).isEqualTo("RESOLVED");
    }

    @Test
    void reportRateLimitsAndRejectingReportDoNotMutateTelegramMembers() {
        setting("REPORTS", "true");
        for (long message = 20; message < 25; message++) report(110, message, CHAT);
        assertThat(count("user_report")).isEqualTo(3);
        drain();
        openPanel();
        panelClick("🚩 Жалобы");
        panelClick("#1 · новая · спам");
        panelClick("Отклонить");
        assertThat(groupReports.find(CHAT, 1).orElseThrow().status()).isEqualTo("REJECTED");
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void ownerOnlyReversalPreservesChangedRestrictionsAndDoesNotRepeatUnban() {
        sanctions.apply(null, CHAT, USER, org.telegramantibot.moderation.Sanctions.Kind.BAN, "TEST", "test", Instant.EPOCH,
                () -> bot.ban(CHAT, USER, Instant.EPOCH));
        openPanel();
        panelClick("👥 Участники");
        panelClick("🔓 История и отмена санкций");
        panelClick("#1 · BAN · APPLIED");
        panelClick("Снять санкцию");
        String confirmation = panelButton("✅ Подтвердить");
        panelClick("✅ Подтвердить");
        assertThat(bot.calls("unbanChatMember")).hasSize(1);
        assertThat(bot.calls("unbanChatMember").getFirst().get("only_if_banned")).isEqualTo(true);
        panelCallback(OWNER, OWNER, panelMessage(), "private", confirmation);
        drain();
        assertThat(bot.calls("unbanChatMember")).hasSize(1);
        assertThat(sanctions.find(CHAT, 1).orElseThrow().status()).isEqualTo("REVERSED");

        Instant firstLimit = clock.instant().plusSeconds(120);
        sanctions.apply(null, CHAT, USER, org.telegramantibot.moderation.Sanctions.Kind.TEMPORARY_RESTRICTION, "TEST", "test",
                firstLimit, () -> bot.restrict(CHAT, USER, false, firstLimit));
        bot.restrict(CHAT, USER, false, firstLimit.plusSeconds(60));
        sanctions.reverse(OWNER, CHAT, 2);
        assertThat(sanctions.find(CHAT, 2).orElseThrow().status()).isEqualTo("SUPERSEDED");
        assertThat(bot.calls("restrictChatMember")).hasSize(2);
    }

    @Test
    void rulePreviewStoresOnlyItsResultAndDisablingRuleStopsMatches() {
        setting("BLACKLIST", "true");
        openPanel();
        panelClick("🛡 Защита");
        panelClick("🚫 Чёрный список");
        panelClick("Добавить правило");
        assertThat(lastPanelText()).contains("Шаг 1 из 3");
        panelClick("Фраза");
        assertThat(lastPanelText()).contains("Шаг 2 из 3");
        privateValue(OWNER, "гарантированный доход");
        assertThat(lastPanelText()).contains("Шаг 3 из 3");
        panelClick("Удалить сообщение");
        drain();
        assertThat(count("protection_rule")).isZero();
        panelClick("✅ Подтвердить");
        assertThat(count("protection_rule")).isOne();
        panelClick("⬅️ Назад");
        panelClick("Проверить текст");
        privateValue(OWNER, "Гарантированный доход! приватный пример");
        drain();
        assertThat(lastPanelText()).contains("Удалить сообщение").doesNotContain("приватный пример");
        assertThat(bot.calls("deleteMessage")).isEmpty();
        panelClick("Фразы");
        panelClick("#1 · гарантированный доход");
        panelClick("Удалить");
        panelClick("✅ Подтвердить");
        assertThat(db.sql("select enabled from protection_rule").query(Boolean.class).single()).isFalse();
    }

    @Test
    void backupAlertsRetryRecoverAndDeduplicate(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        var channel = org.mockito.Mockito.mock(org.telegramantibot.admin.OwnerNotifications.class);
        var alert = org.telegramantibot.admin.AdminPreferences.Key.BACKUP_ALERT;
        when(channel.send(org.mockito.ArgumentMatchers.eq(alert), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(false, false, false, true);
        db.sql("insert into admin_setting(chat_id,name,value) values (0,'BACKUP_ALERT','true')").update();
        var file = temp.resolve("health.tsv");
        var monitor = new org.telegramantibot.backup.BackupHealth(file.toString(), 48, clock, db, preferences, channel);
        monitor.check();
        assertThat(db.sql("select count(*) from backup_health_alert where delivered_state is not null").query(Integer.class).single()).isZero();
        long now = clock.instant().getEpochSecond();
        java.nio.file.Files.writeString(file, "1\t" + now + "\t" + (now - 60) + "\t99\t99\t999999999\tVERIFIED\tUNVERIFIED\n");
        monitor.check();
        monitor.check();
        assertThat(db.sql("select delivered_state from backup_health_alert where component='Восстановление'").query(String.class).single())
                .isEqualTo("UNVERIFIED");
        java.nio.file.Files.writeString(file, "1\t" + now + "\t" + (now - 60) + "\t99\t99\t999999999\tVERIFIED\tVERIFIED\n");
        monitor.check();
        monitor.check();
        org.mockito.Mockito.verify(channel, org.mockito.Mockito.times(1)).send(org.mockito.ArgumentMatchers.eq(alert),
                org.mockito.ArgumentMatchers.contains("восстановлено"));
    }

    @Test
    void dailyBackupFailureAlertsEvenWhenThePreviousArchiveIsValid(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        var channel = org.mockito.Mockito.mock(org.telegramantibot.admin.OwnerNotifications.class);
        var alert = org.telegramantibot.admin.AdminPreferences.Key.BACKUP_ALERT;
        when(channel.send(org.mockito.ArgumentMatchers.eq(alert), org.mockito.ArgumentMatchers.anyString())).thenReturn(false, true, true);
        db.sql("insert into admin_setting(chat_id,name,value) values (0,'BACKUP_ALERT','true')").update();
        var file = temp.resolve("health.tsv");
        var monitor = new org.telegramantibot.backup.BackupHealth(file.toString(), 48, clock, db, preferences, channel);
        long now = clock.instant().getEpochSecond();
        String metadata = "2\t%d\t%d\t15\t27\t1000000000\tVERIFIED\tVERIFIED\t%%s\t%d\t%d\n".formatted(now, now - 80, now - 10, now - 60);
        java.nio.file.Files.writeString(file, metadata.formatted("POSTGRES_FAILED"));
        monitor.check();
        monitor.check();
        monitor.check();
        java.nio.file.Files.writeString(file, metadata.formatted("VERIFIED"));
        monitor.check();
        monitor.check();
        org.mockito.Mockito.verify(channel, org.mockito.Mockito.times(2)).send(org.mockito.ArgumentMatchers.eq(alert),
                org.mockito.ArgumentMatchers.contains("POSTGRES_FAILED"));
        org.mockito.Mockito.verify(channel, org.mockito.Mockito.times(1)).send(org.mockito.ArgumentMatchers.eq(alert),
                org.mockito.ArgumentMatchers.contains("восстановлено"));
    }

    private void setting(String key, String value) {
        db.sql("insert into admin_setting(chat_id,name,value) values (:chat,:key,:value) on conflict(chat_id,name) do update set value=excluded.value")
                .param("chat", CHAT).param("key", key).param("value", value).update();
    }

    private void edited(long user, long message, String content, boolean caption) {
        long date = clock.instant().getEpochSecond();
        updates.accept(json(Map.of("update_id", ++sequence, "edited_message", Map.of("chat", chat(), "from", from(user),
                "message_id", message, "date", date - 10, "edit_date", date, caption ? "caption" : "text", content))));
    }

    private void report(long reporter, long targetMessage, long targetChat) {
        long date = clock.instant().getEpochSecond();
        var input = new java.util.HashMap<String, Object>(Map.of("chat", chat(), "from", from(reporter), "message_id", 100 + sequence,
                "date", date, "text", "/report спам", "entities", List.of(Map.of("type", "bot_command", "offset", 0, "length", 7))));
        if (targetMessage > 0) input.put("reply_to_message", Map.of("chat", Map.of("id", targetChat), "from", from(USER),
                "message_id", targetMessage, "date", date - 15));
        updates.accept(json(Map.of("update_id", ++sequence, "message", input)));
    }

    @Test
    void flywayAndMemberTransitionsArePersisted() {
        assertThat(db.sql("select count(*) from flyway_schema_history where success").query(Integer.class).single())
                .isGreaterThanOrEqualTo(3);
        join(USER);
        assertThat(db.sql("select status from chat_members").query(String.class).single()).isEqualTo("member");
        membership(USER, "member", "kicked", false);
        assertThat(db.sql("select present from chat_members").query(Boolean.class).single()).isFalse();
        membership(USER, "kicked", "left", false);
        assertThat(db.sql("select status from chat_members").query(String.class).single()).isEqualTo("left");
        assertThat(state()).isEqualTo("CANCELLED");
    }

    @Test
    void duplicateUpdateCreatesOneChallengeAndOnePrompt() {
        JsonNode update = membershipUpdate(USER, "left", "member", false);
        assertThat(updates.accept(update)).isTrue();
        assertThat(updates.accept(update)).isFalse();
        drain();
        assertThat(count("captcha_challenges")).isEqualTo(1);
        assertThat(bot.calls("sendMessage")).hasSize(1);
        var keyboard = mapper.valueToTree(bot.calls("sendMessage").getFirst().get("reply_markup"))
                .path("inline_keyboard");
        assertThat(keyboard.size()).isEqualTo(2);
        assertThat(state()).isEqualTo("PENDING");
        assertThat(bot.members.get(USER).path("status").asString()).isEqualTo("restricted");
    }

    @Test
    void concurrentCopiesOfAnUpdateHaveOneWinner() throws Exception {
        JsonNode update = membershipUpdate(USER, "left", "member", false);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> updates.accept(update));
            var second = executor.submit(() -> updates.accept(update));
            assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(true, false);
        }
        assertThat(count("captcha_challenges")).isEqualTo(1);
    }

    @Test
    void correctAnswerRestoresPersonalRightsAndClearsPrompt() {
        join(USER);
        drain();
        assertThat(bot.calls("restrictChatMember").getFirst().get("use_independent_chat_permissions")).isEqualTo(true);
        assertThat((Map<?, ?>) bot.calls("restrictChatMember").getFirst().get("permissions"))
                .isEqualTo(BotApi.PERMISSIONS.stream().collect(java.util.stream.Collectors.toMap(p -> p, p -> false)));
        assertThat(bot.effectivePermission(USER, "can_send_messages")).isFalse();
        callback(USER, solution(), CHAT, messageId());
        drain();
        assertThat(state()).isEqualTo("PASSED");
        assertThat(bot.calls("restrictChatMember")).hasSize(2);
        assertThat(bot.calls("restrictChatMember").getLast().get("permissions"))
                .isEqualTo(BotApi.PERMISSIONS.stream().collect(java.util.stream.Collectors.toMap(p -> p, p -> true)));
        assertThat(bot.effectivePermission(USER, "can_send_messages")).isTrue();
        assertThat(bot.effectivePermission(USER, "can_send_photos")).isFalse();
        assertThat(bot.calls("setChatPermissions")).isEmpty();
        assertThat(bot.calls("deleteMessage")).hasSize(1);
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void existingPersonalRestrictionIsPreserved() {
        join(USER);
        bot.restrict(CHAT, USER, false, clock.instant().plusSeconds(800));
        drain();
        assertThat(bot.calls("sendMessage")).isEmpty();
        clock.advance(100);
        captcha.expire();
        drain();
        assertThat(bot.calls("restrictChatMember")).hasSize(1);
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void changedPersonalRestrictionIsPreservedAfterPassing() {
        join(USER);
        drain();
        bot.restrict(CHAT, USER, false, clock.instant().plusSeconds(800));
        callback(USER, solution(), CHAT, messageId());
        drain();
        assertThat(bot.calls("restrictChatMember")).hasSize(2);
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void wrongAnswerCannotBeReusedAndExpiryRemovesMemberTemporarily() {
        join(USER);
        drain();
        callback(USER, solution() == 4 ? 5 : 4, CHAT, messageId());
        callback(USER, solution(), CHAT, messageId());
        assertThat(state()).isEqualTo("FAILED");
        clock.advance(95);
        health.succeeded();
        captcha.expire();
        drain();
        assertThat(state()).isEqualTo("EXPIRED");
        assertThat(bot.calls("banChatMember")).hasSize(1);
        assertThat(bot.calls("banChatMember").getFirst().get("until_date"))
                .isEqualTo(clock.instant().plusSeconds(90).getEpochSecond());
        assertThat(bot.calls("deleteMessage")).hasSize(1);
    }

    @Test
    void unansweredMemberIsKickedOnceAtTheDeadlineAndCanRejoin() {
        setting("CAPTCHA_TIMEOUT_KICK", "true");
        join(USER);
        drain();
        clock.advance(89);
        health.succeeded();
        captcha.expire();
        drain();
        assertThat(state()).isEqualTo("PENDING");
        assertThat(bot.calls("unbanChatMember")).isEmpty();

        clock.advance(1);
        captcha.expire();
        captcha.expire();
        drain();
        assertThat(state()).isEqualTo("EXPIRED");
        assertThat(bot.calls("unbanChatMember")).containsExactly(Map.of("chat_id", CHAT, "user_id", USER, "only_if_banned", false));
        assertThat(bot.calls("banChatMember")).isEmpty();
        assertThat(bot.calls("deleteMessage")).hasSize(1);
        assertThat(db.sql("select count(*) from sanction_history where kind='KICK' and status='APPLIED' and expected_until is null")
                .query(Integer.class).single()).isOne();
        assertThat(bot.member(CHAT, USER).status()).isEqualTo("left");
    }

    @Test
    void unansweredMemberWithUndeliveredCaptchaIsNotKicked() {
        setting("CAPTCHA_TIMEOUT_KICK", "true");
        bot.unavailableMethod = "sendMessage";
        join(USER);
        drain();
        assertThat(db.sql("select message_id is null from captcha_challenges").query(Boolean.class).single()).isTrue();
        clock.advance(90);
        health.succeeded();
        captcha.expire();
        drain();
        assertThat(state()).isEqualTo("CANCELLED");
        assertThat(bot.calls("unbanChatMember")).isEmpty();
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void unansweredMemberRemainsWhenTimeoutKickIsDisabled() {
        join(USER);
        drain();
        clock.advance(90);
        health.succeeded();
        captcha.expire();
        drain();
        assertThat(state()).isEqualTo("CANCELLED");
        assertThat(bot.calls("unbanChatMember")).isEmpty();
        assertThat(bot.member(CHAT, USER).status()).isEqualTo("member");
    }

    @Test
    void ownerCanEnableTimeoutKickOnlyAfterSuccessfulCaptchaAndConfirmation() {
        openPanel();
        panelClick("🛡 Защита");
        panelClick("Исключение за молчание выкл.");
        assertThat(guard.captchaTimeoutKickEnabled(CHAT)).isFalse();
        panelClick("✅ Подтвердить");
        assertThat(lastPanelText()).contains("нужна успешная CAPTCHA");
        assertThat(guard.captchaTimeoutKickEnabled(CHAT)).isFalse();

        join(USER);
        drain();
        callback(USER, solution(), CHAT, messageId());
        drain();
        panelClick("🛡 Защита");
        panelClick("Исключение за молчание выкл.");
        assertThat(guard.captchaTimeoutKickEnabled(CHAT)).isFalse();
        panelClick("✅ Подтвердить");
        assertThat(guard.captchaTimeoutKickEnabled(CHAT)).isTrue();
        assertThat(lastPanelText()).contains("исключение с возможностью вернуться");
    }

    @Test
    void backupAndAdvancedSettingsAreReachableFromTheirSections() {
        openPanel();
        assertThat(lastPanelText()).contains("Новых жалоб", "Резервная копия", "только записывают в журнал");
        panelClick("📋 Журнал и состояние");
        panelClick("💾 Резервные копии");
        assertThat(lastPanelText()).contains("Последняя исправная копия", "Пробное восстановление");
        panelClick("Технические детали");
        assertThat(lastPanelText()).contains("UNKNOWN");
        panelClick("🏠 Главное меню");
        panelClick("🛡 Защита");
        panelClick("🚨 Антирейд");
        assertThat(lastPanelText()).contains("Режим: выключено");
    }

    @Test
    void unansweredMemberWithAChangedRestrictionIsNotKicked() {
        setting("CAPTCHA_TIMEOUT_KICK", "true");
        join(USER);
        drain();
        Instant changedExpiry = clock.instant().plusSeconds(800);
        bot.restrict(CHAT, USER, false, changedExpiry);
        clock.advance(90);
        health.succeeded();
        captcha.expire();
        drain();
        assertThat(bot.calls("unbanChatMember")).isEmpty();
        assertThat(bot.calls("banChatMember")).isEmpty();
        assertThat(bot.member(CHAT, USER).ownsMute(changedExpiry)).isTrue();
    }

    @Test
    void whitelistIsCheckedAgainBeforeKickingAnUnansweredMember() {
        setting("CAPTCHA_TIMEOUT_KICK", "true");
        join(USER);
        drain();
        clock.advance(90);
        health.succeeded();
        captcha.expire();
        members.whitelist(CHAT, USER, OWNER, true);
        drain();
        assertThat(state()).isEqualTo("EXPIRED");
        assertThat(bot.calls("unbanChatMember")).isEmpty();
        assertThat(bot.calls("banChatMember")).isEmpty();
        assertThat(bot.member(CHAT, USER).status()).isEqualTo("member");
    }

    @Test
    void callbackIsBoundToOwnerAndMessageAndDeliveredAtMostOnce() {
        join(USER);
        drain();
        callback(77, solution(), CHAT, messageId());
        callback(USER, solution(), CHAT, messageId() + 1);
        assertThat(state()).isEqualTo("PENDING");
        callback(USER, solution(), CHAT, messageId());
        callback(USER, solution(), CHAT, messageId());
        drain();
        assertThat(state()).isEqualTo("PASSED");
        assertThat(bot.calls("restrictChatMember")).hasSize(2);
        assertThat(bot.calls("answerCallbackQuery")).hasSize(3);
    }

    @Test
    void pendingCaptchaRecoversAfterWorkerRecreation() {
        join(USER);
        drain();
        var restored = new CaptchaService(challenges, actions, guard, preferences, bot, clock, advanced, sanctions);
        worker = worker(restored);
        clock.advance(93);
        transaction.executeWithoutResult(status -> restored.expire());
        drain();
        assertThat(state()).isEqualTo("CANCELLED");
        assertThat(bot.calls("banChatMember")).isEmpty();
        assertThat(bot.member(CHAT, USER).status()).isEqualTo("member");
    }

    @Test
    void requestUsesTelegramPrivateChatIdAndApprovesOnlyCorrectAnswer() {
        bot.members.put(USER, bot.member("left", USER, false));
        updates.accept(json(Map.of("update_id", ++sequence, "chat_join_request", Map.of(
                "date", clock.instant().getEpochSecond(), "chat", chat(), "from", from(USER), "user_chat_id", DM))));
        drain();
        assertThat(bot.calls("sendMessage").getFirst().get("chat_id")).isEqualTo(DM);
        assertThat(bot.calls("restrictChatMember")).isEmpty();
        callback(USER, solution(), DM, messageId());
        drain();
        assertThat(bot.calls("approveChatJoinRequest")).hasSize(1);
    }

    @Test
    void unansweredJoinRequestIsStillLeftForManualReview() {
        bot.members.put(USER, bot.member("left", USER, false));
        updates.accept(json(Map.of("update_id", ++sequence, "chat_join_request", Map.of(
                "date", clock.instant().getEpochSecond(), "chat", chat(), "from", from(USER), "user_chat_id", DM))));
        drain();
        clock.advance(90);
        health.succeeded();
        captcha.expire();
        drain();
        assertThat(state()).isEqualTo("CANCELLED");
        assertThat(bot.calls("declineChatJoinRequest")).isEmpty();
        assertThat(bot.calls("unbanChatMember")).isEmpty();
    }

    @Test
    void whitelistedRequesterBypassesCaptchaAndIsApproved() {
        members.whitelist(CHAT, USER, ADMIN, true);
        bot.members.put(USER, bot.member("left", USER, false));
        updates.accept(json(Map.of("update_id", ++sequence, "chat_join_request", Map.of(
                "date", clock.instant().getEpochSecond(), "chat", chat(), "from", from(USER), "user_chat_id", DM))));
        drain();
        assertThat(count("captcha_challenges")).isZero();
        assertThat(bot.calls("sendMessage")).isEmpty();
        assertThat(bot.calls("approveChatJoinRequest")).hasSize(1);
    }

    @Test
    void protectedUsersBypassChallengeAndAdminActions() {
        members.whitelist(CHAT, USER, ADMIN, true);
        join(USER);
        membership(ADMIN, "left", "administrator", false);
        command(USER, "/ban " + ADMIN);
        command(ADMIN, "/ban " + USER);
        privateCommand(OWNER, "/ban " + USER);
        privateCommand(OWNER, "/ban " + ADMIN);
        drain();
        assertThat(count("captcha_challenges")).isZero();
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void panicIsPersistentAndReleasesOwnMuteOnExpiry() {
        setting("CAPTCHA_TIMEOUT_KICK", "true");
        join(USER);
        drain();
        command(USER, "/panic on");
        drain();
        assertThat(guard.panic(CHAT)).isFalse();
        privateCommand(OWNER, "/panic on");
        drain();
        assertThat(guard.panic(CHAT)).isTrue();
        clock.advance(93);
        health.succeeded();
        captcha.expire();
        drain();
        assertThat(bot.calls("banChatMember")).isEmpty();
        assertThat(bot.calls("unbanChatMember")).isEmpty();
        assertThat(bot.calls("restrictChatMember")).hasSize(2);
        assertThat(bot.member(CHAT, USER).status()).isEqualTo("member");
    }

    @Test
    void ownerCommandsFromPrivateChatAreTheOnlyAdministrativeEntryPoint() {
        membership(ADMIN, "left", "administrator", false);
        command(OWNER, "/panic on");
        command(ADMIN, "/cleanup dry-run");
        privateCommand(ADMIN, "/cleanup dry-run", Map.of("from", Map.of("id", ADMIN, "is_bot", false,
                "username", "owner")));
        privateCommand(USER, "/ban " + OWNER);
        privateCommand(OWNER, "/panic on", Map.of("forward_origin", Map.of("type", "user")));
        privateCommand(OWNER, "/panic on", Map.of("sender_chat", chat()));
        privateCommand(OWNER, "/panic on", Map.of("from", Map.of("id", Long.toString(OWNER), "is_bot", false)));
        privateCommand(OWNER, "/panic -100999 on");
        privateCommand(OWNER, "/set_owner " + ADMIN);
        drain();
        assertThat(guard.panic(CHAT)).isFalse();
        assertThat(count("cleanup_runs")).isZero();
        assertThat(bot.calls("banChatMember")).isEmpty();
        assertThat(bot.calls("sendMessage")).hasSize(1);

        privateCommand(OWNER, "/panic on");
        privateCommand(OWNER, "/cleanup dry-run");
        privateCommand(USER, "/whoami");
        drain();
        assertThat(guard.panic(CHAT)).isTrue();
        assertThat(count("cleanup_runs")).isOne();
        assertThat(bot.calls("sendMessage").getLast().get("chat_id")).isEqualTo(USER);
        assertThat(bot.calls("sendMessage").getLast().get("text")).isEqualTo("Ваш Telegram User ID: " + USER + ".");
    }

    @Test
    void legacyQueuedCommandAndCallbackCannotChangeOwnerSettings() {
        actions.enqueue("command:old", OWNER, OWNER, ActionStore.Kind.COMMAND, null, "/panic on");
        actions.enqueue("owner-command:other", ADMIN, ADMIN, ActionStore.Kind.OWNER_COMMAND, null, "/panic on");
        updates.accept(json(Map.of("update_id", ++sequence, "callback_query", Map.of(
                "id", "callback", "from", from(OWNER), "data", "/panic on",
                "message", Map.of("chat", Map.of("id", OWNER), "message_id", 1)))));
        drain();
        assertThat(guard.panic(CHAT)).isFalse();
        assertThat(bot.calls("sendMessage")).isEmpty();
    }

    @Test
    void ownerIsImmuneEvenAsOrdinaryGroupMember() {
        join(OWNER);
        for (int i = 0; i < 10; i++) {
            message(OWNER, "Повтор с запрещённой ссылкой https://spam.invalid");
        }
        drain();
        assertThat(count("captcha_challenges")).isZero();
        assertThat(count("spam_violations")).isZero();
        assertThat(bot.calls("restrictChatMember")).isEmpty();
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void ownerPanelOpensPrivatelyAndEditsTheSameMessage() {
        privateCommand(ADMIN, "/admin");
        command(OWNER, "/start");
        drain();
        assertThat(bot.calls("sendMessage")).isEmpty();
        openPanel();
        assertThat(bot.calls("sendMessage")).singleElement().satisfies(message -> {
            assertThat(message.get("chat_id")).isEqualTo(OWNER);
            assertThat(message.get("text").toString()).contains("Test Group", "CAPTCHA: вкл.");
        });
        long message = panelMessage();
        String stats = panelButton("📊 Статистика");
        panelCallback(ADMIN, OWNER, message, "private", stats);
        panelCallback(OWNER, CHAT, message, "supergroup", stats);
        drain();
        assertThat(bot.calls("editMessageText")).isEmpty();
        panelClick("📊 Статистика");
        assertThat(lastPanelText()).contains("Статистика за 24 часа", "Участников: 7", "MTProto");
        panelClick("7 дней");
        assertThat(lastPanelText()).contains("Статистика за 7 дней");
        assertThat(panelMessage()).isEqualTo(message);
        assertThat(bot.calls("sendMessage")).hasSize(1);
        assertThat(bot.calls("answerCallbackQuery")).hasSize(4);
    }

    @Test
    void everyAdminCommandSendsANewPanelAndOnlyTheNewSessionWorks() {
        openPanel();
        long first = panelMessage();
        var firstSession = panelSession();
        String oldStats = panelButton("📊 Статистика");
        bot.memberCount = 8;
        setting("CAPTCHA", "false");
        openPanel();
        long second = panelMessage();
        var secondSession = panelSession();
        assertThat(second).isGreaterThan(first);
        assertThat(secondSession).isNotEqualTo(firstSession);
        assertThat(db.sql("select created_at is not null from admin_panel").query(Boolean.class).single()).isTrue();
        assertThat(bot.calls("sendMessage")).hasSize(2);
        assertThat(bot.calls("editMessageText")).isEmpty();
        assertThat(bot.calls("editMessageReplyMarkup")).singleElement().satisfies(call -> {
            assertThat(call.get("message_id")).isEqualTo(first);
            assertThat(call.get("reply_markup")).isEqualTo(Map.of("inline_keyboard", List.of()));
        });
        assertThat(lastPanelText()).contains("Участников: 8", "CAPTCHA: выкл.");

        String currentStats = panelButton("📊 Статистика");
        panelCallback(OWNER, OWNER, first, "private", oldStats);
        panelCallback(OWNER, OWNER, first, "private", currentStats);
        drain();
        assertThat(bot.calls("answerCallbackQuery")).hasSize(2).allSatisfy(call ->
                assertThat(call.get("text")).isEqualTo("Эта панель устарела. Используй /admin"));
        assertThat(bot.calls("editMessageText")).isEmpty();
        panelClick("📊 Статистика");
        assertThat(lastPanelText()).contains("Статистика за 24 часа");
        assertThat(bot.calls("editMessageText")).singleElement().satisfies(call ->
                assertThat(call.get("message_id")).isEqualTo(second));
        assertThat(panelSession()).isEqualTo(secondSession);
    }

    @Test
    void navigationBackHomeAndRefreshEditTheActivePanelWithFreshData() {
        openPanel();
        long message = panelMessage();
        panelClick("⚙️ Настройки");
        panelClick("🔎 Диагностика");
        panelClick("⬅️ Назад");
        assertThat(lastPanelText()).contains("⚙️ Настройки");
        panelClick("🏠 Главное меню");
        panelClick("📊 Статистика");
        panelClick("7 дней");
        bot.memberCount = 11;
        panelClick("🔄 Обновить");
        assertThat(lastPanelText()).contains("Статистика за 7 дней", "Участников: 11");
        panelClick("⬅️ Назад");
        assertThat(lastPanelText()).contains("Telegram AntiBot Moderator", "Участников: 11");
        panelClick("🛡 Защита");
        panelClick("🔗 Ссылки");
        panelClick("Срабатывания");
        panelClick("⬅️ Назад");
        assertThat(lastPanelText()).contains("Проверка ссылок");
        assertThat(bot.calls("sendMessage")).hasSize(1);
        assertThat(bot.calls("editMessageText")).allSatisfy(call -> assertThat(call.get("message_id")).isEqualTo(message));
    }

    @Test
    void callbackWithCurrentMessageAndRevisionStillRequiresTheActiveSession() {
        openPanel();
        String stats = panelButton("📊 Статистика");
        db.sql("update admin_button set session_id=gen_random_uuid() where token=:token")
                .param("token", java.util.UUID.fromString(stats.substring(6))).update();
        panelCallback(OWNER, OWNER, panelMessage(), "private", stats);
        drain();
        assertThat(bot.calls("answerCallbackQuery")).singleElement().satisfies(call ->
                assertThat(call.get("text")).isEqualTo("Эта панель устарела. Используй /admin"));
        assertThat(bot.calls("editMessageText")).isEmpty();
    }

    @Test
    void twoQueuedAdminCommandsLeaveOneActivePanelAcrossCompetingWorkers() throws Exception {
        privateCommand(OWNER, "/admin");
        privateCommand(OWNER, "/admin");
        try (var threads = Executors.newFixedThreadPool(2)) {
            var one = threads.submit(worker::work);
            var two = threads.submit(worker(captcha)::work);
            one.get();
            two.get();
        }
        drain();
        assertThat(bot.calls("sendMessage")).hasSize(2);
        assertThat(panelMessage()).isEqualTo(bot.nextMessage);
        assertThat(count("admin_panel")).isOne();
        assertThat(db.sql("select distinct session_id from admin_button").query(java.util.UUID.class).list())
                .containsExactly(panelSession());
    }

    @Test
    void panelRemainsUsableAfterTheWorkerAndPanelAreRecreated() {
        openPanel();
        long first = panelMessage();
        var session = panelSession();
        var restartedPanel = context.getAutowireCapableBeanFactory().createBean(org.telegramantibot.admin.AdminPanel.class);
        worker = new ModerationWorker(telegram, lease, transaction, actions, captcha, spam, commands, clock, notifications,
                restartedPanel, policy, groupReports, advanced, backup);
        panelClick("📊 Статистика");
        assertThat(panelMessage()).isEqualTo(first);
        assertThat(panelSession()).isEqualTo(session);
        openPanel();
        assertThat(panelMessage()).isGreaterThan(first);
        assertThat(panelSession()).isNotEqualTo(session);
    }

    @Test
    void failureClearingThePreviousKeyboardCannotAuthorizeOldConfirmations() {
        when(provider.configured()).thenReturn(true);
        openPanel();
        privateCommand(OWNER, "/ban " + USER);
        drain();
        long banPanel = panelMessage();
        String ban = panelButton("✅ Подтвердить");
        bot.unavailableMethod = "editMessageReplyMarkup";
        openPanel();
        panelClick("🧹 Очистка");
        panelClick("Исключить подтверждённые аккаунты");
        long cleanupPanel = panelMessage();
        String cleanup = panelButton("✅ Подтвердить");
        openPanel();
        panelCallback(OWNER, OWNER, banPanel, "private", ban);
        panelCallback(OWNER, OWNER, cleanupPanel, "private", cleanup);
        drain();
        assertThat(bot.calls("answerCallbackQuery").subList(bot.calls("answerCallbackQuery").size() - 2,
                bot.calls("answerCallbackQuery").size())).allSatisfy(call ->
                assertThat(call.get("text")).isEqualTo("Эта панель устарела. Используй /admin"));
        assertThat(count("cleanup_runs")).isZero();
        assertThat(bot.calls("banChatMember")).isEmpty();
        assertThat(bot.calls("sendMessage")).hasSize(3);
        panelClick("📊 Статистика");
        assertThat(lastPanelText()).contains("Статистика за 24 часа");
    }

    @Test
    void rejectedSendKeepsThePreviousActivePanelAndItsButtons() {
        openPanel();
        long first = panelMessage();
        var session = panelSession();
        bot.unavailableMethod = "sendMessage";
        openPanel();
        assertThat(panelMessage()).isEqualTo(first);
        assertThat(panelSession()).isEqualTo(session);
        assertThat(bot.calls("editMessageReplyMarkup")).isEmpty();
        panelClick("📊 Статистика");
        assertThat(lastPanelText()).contains("Статистика за 24 часа");
    }

    @Test
    void expiredOrOldPanelCannotChangePersistentSettings() {
        openPanel();
        panelClick("🛡 Защита");
        String old = panelButton("CAPTCHA вкл.");
        panelClick("🏠 Главное меню");
        panelCallback(OWNER, OWNER, panelMessage(), "private", old);
        drain();
        assertThat(guard.captchaEnabled(CHAT)).isTrue();

        panelClick("🛡 Защита");
        String expired = panelButton("CAPTCHA вкл.");
        db.sql("update admin_button set expires_at=now()-interval '1 second' where token=:token")
                .param("token", java.util.UUID.fromString(expired.substring(6))).update();
        panelCallback(OWNER, OWNER, panelMessage(), "private", expired);
        drain();
        assertThat(guard.captchaEnabled(CHAT)).isTrue();

        openPanel();
        panelClick("🛡 Защита");
        panelClick("CAPTCHA вкл.");
        panelClick("Антиспам вкл.");
        panelClick("⏱ Время CAPTCHA");
        panelClick("120 секунд");
        worker = worker(captcha);
        assertThat(guard.captchaEnabled(CHAT)).isFalse();
        assertThat(guard.spamEnabled(CHAT)).isFalse();
        assertThat(guard.spamBanEnabled(CHAT)).isFalse();
        assertThat(guard.captchaSeconds(CHAT)).isEqualTo(120);
    }

    @Test
    void panelInputWhitelistAndPanicAreAppliedWithOwnerChecks() {
        openPanel();
        panelClick("👥 Участники");
        panelClick("🔎 Найти участника");
        privateValue(OWNER, "@invalid");
        assertThat(lastPanelText()).contains("числовой User ID");
        privateValue(OWNER, Long.toString(USER));
        panelClick("Добавить в доверенные");
        assertThat(members.whitelisted(CHAT, USER)).isTrue();
        panelClick("Убрать из доверенных");
        assertThat(members.whitelisted(CHAT, USER)).isFalse();
        panelClick("🏠 Главное меню");
        panelClick("Приостановить санкции");
        assertThat(guard.panic(CHAT)).isTrue();
        assertThat(guard.automatic(CHAT, USER)).isFalse();
        panelClick("Возобновить санкции");
        assertThat(guard.panic(CHAT)).isTrue();
        panelClick("✅ Подтвердить");
        assertThat(guard.panic(CHAT)).isFalse();
    }

    @Test
    void dryRunDoesNotBanAndOnlySingleFreshConfirmationCanQueueRealCleanup() {
        when(provider.configured()).thenReturn(true);
        prepareScan(new Participant(USER, Deletion.DELETED));
        openPanel();
        panelClick("🧹 Очистка");
        panelClick("Проверить без удаления");
        assertThat(reports.next().orElseThrow().dryRun()).isTrue();
        cleanup.run(reports.next().orElseThrow());
        assertThat(bot.calls("banChatMember")).isEmpty();
        panelClick("Исключить подтверждённые аккаунты");
        assertThat(lastPanelText()).contains("Последняя проверка без удаления", "Просмотрено", "Максимум 2");
        assertThat(count("cleanup_runs")).isOne();
        String confirmation = panelButton("✅ Подтвердить");
        long message = panelMessage();
        panelCallback(OWNER, OWNER, message, "private", confirmation);
        panelCallback(OWNER, OWNER, message, "private", confirmation);
        drain();
        assertThat(count("cleanup_runs")).isEqualTo(2);
        var run = reports.next().orElseThrow();
        assertThat(run.dryRun()).isFalse();
        assertThat(run.confirmedLimit()).isEqualTo(2);
    }

    @Test
    void legacyBanRequiresPanelConfirmationAndProtectsOwner() throws Exception {
        privateCommand(OWNER, "/ban " + OWNER);
        drain();
        assertThat(bot.calls("banChatMember")).isEmpty();
        assertThat(count("admin_button")).isZero();
        privateCommand(OWNER, "/ban " + USER);
        drain();
        assertThat(bot.calls("banChatMember")).isEmpty();
        assertThat(lastPanelText()).contains("Test Group", "ручное решение");
        String token = panelButton("✅ Подтвердить");
        long message = panelMessage();
        JsonNode first = panelUpdate(OWNER, OWNER, message, "private", token);
        JsonNode second = panelUpdate(OWNER, OWNER, message, "private", token);
        try (var threads = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var one = threads.submit(() -> updates.accept(first));
            var two = threads.submit(() -> updates.accept(second));
            assertThat(one.get()).isTrue();
            assertThat(two.get()).isTrue();
        }
        drain();
        assertThat(bot.calls("banChatMember")).hasSize(1);
    }

    @Test
    void panelShowsSanitizedFailureAndCanRecoverToHome() {
        openPanel();
        panelClick("⚙️ Настройки");
        panelClick("🔎 Диагностика");
        bot.unavailableMethod = "getMe";
        panelClick("Проверить Telegram API");
        assertThat(lastPanelText()).contains("Telegram не подтвердил операцию").doesNotContain("getMe failed");
    }

    @Test
    void panelChangesCleanupScheduleBudgetAndNotificationPreferences() {
        openPanel();
        panelClick("🧹 Очистка");
        panelClick("⏰ Расписание");
        panelClick("Ежедневно 06:00");
        assertThat(preferences.cleanupCron(CHAT)).isEqualTo("0 0 6 * * *");
        panelClick("Лимит удаления");
        privateValue(OWNER, "3");
        assertThat(lastPanelText()).contains("от 1 до 2");
        privateValue(OWNER, "1");
        assertThat(cleanup.actionLimit(CHAT)).isEqualTo(1);
        panelClick("🏠 Главное меню");
        panelClick("⚙️ Настройки");
        panelClick("⏰ Время отчёта");
        privateValue(OWNER, "07:35");
        assertThat(preferences.reportCron()).isEqualTo("0 35 7 * * *");
        panelClick("🔔 Уведомления");
        panelClick("Ежедневный отчёт вкл.");
        assertThat(preferences.flag(0, org.telegramantibot.admin.AdminPreferences.Key.REPORT, true)).isFalse();
    }

    private void openPanel() {
        privateCommand(OWNER, "/admin");
        drain();
    }

    private long panelMessage() {
        return db.sql("select message_id from admin_panel where owner_id=:owner").param("owner", OWNER).query(Long.class).single();
    }

    private java.util.UUID panelSession() {
        return db.sql("select session_id from admin_panel where owner_id=:owner").param("owner", OWNER)
                .query(java.util.UUID.class).single();
    }

    private Map<String, ?> lastPanelCall() {
        return bot.rendered.get(panelMessage());
    }

    private String lastPanelText() {
        return lastPanelCall().get("text").toString();
    }

    private String panelButton(String label) {
        JsonNode rows = mapper.valueToTree(lastPanelCall().get("reply_markup")).path("inline_keyboard");
        for (JsonNode row : rows) {
            assertThat(row.size()).isLessThanOrEqualTo(2);
            for (JsonNode button : row) {
                String data = button.path("callback_data").asText();
                assertThat(data.getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isLessThanOrEqualTo(64);
                if (button.path("text").asText().equals(label)) return data;
            }
        }
        throw new AssertionError("Missing button " + label);
    }

    private void panelClick(String label) {
        panelCallback(OWNER, OWNER, panelMessage(), "private", panelButton(label));
        drain();
    }

    private void panelCallback(long actor, long chat, long message, String type, String control) {
        updates.accept(panelUpdate(actor, chat, message, type, control));
    }

    private JsonNode panelUpdate(long actor, long chat, long message, String type, String control) {
        return json(Map.of("update_id", ++sequence, "callback_query", Map.of("id", "panel-" + sequence,
                "from", from(actor), "data", control, "message", Map.of("message_id", message,
                        "chat", Map.of("id", chat, "type", type)))));
    }

    private void privateValue(long actor, String value) {
        updates.accept(json(Map.of("update_id", ++sequence, "message", Map.of("message_id", sequence, "from", from(actor),
                "chat", Map.of("id", actor, "type", "private"), "date", clock.instant().getEpochSecond(), "text", value))));
        drain();
    }

    @Test
    void missingBotRightsPreventCaptchaAndLiveCleanup() {
        bot.members.put(BOT, bot.member("member", BOT, true));
        join(USER);
        drain();
        assertThat(bot.calls("sendMessage")).isEmpty();
        assertThat(bot.calls("restrictChatMember")).isEmpty();
        prepareScan(new Participant(USER, Deletion.DELETED));
        runCleanup(false);
        assertThat(candidate(USER)).isEqualTo("BOT_RIGHTS_MISSING");
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void actualAdministratorAndWhitelistAreExemptFromSpamSanctions() {
        members.whitelist(CHAT, USER, OWNER, true);
        for (long user : new long[]{ADMIN, USER}) {
            for (int i = 0; i < 10; i++) {
                message(user, "Повтор с запрещённой ссылкой https://spam.invalid");
            }
        }
        drain();
        assertThat(bot.calls("restrictChatMember")).isEmpty();
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void fastConversationAndShortRepliesDoNotTriggerSanctions() {
        for (int i = 0; i < 8; i++) {
            message(USER, i < 4 ? "да" : "Обычное сообщение " + i);
        }
        drain();
        assertThat(count("spam_violations")).isZero();
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void repeatedSevereSpamEscalatesToMuteAndBan() {
        for (int campaign = 0; campaign < 3; campaign++) {
            for (int repeat = 0; repeat < 4; repeat++) {
                message(USER, "Приглашение https://spam.invalid/post/" + campaign);
            }
            drain();
        }
        assertThat(count("spam_violations")).isEqualTo(3);
        assertThat(bot.calls("restrictChatMember")).hasSize(1);
        assertThat(bot.calls("banChatMember")).hasSize(1);
    }

    @Test
    void cleanupDryRunRecordsCandidatesWithoutCallingBan() {
        prepareScan(new Participant(USER, Deletion.DELETED), new Participant(55L, Deletion.UNKNOWN));
        runCleanup(true);
        assertThat(candidate(USER)).isEqualTo("DRY_RUN");
        assertThat(candidate(55L)).isEqualTo("NOT_CONFIRMED");
        assertThat(reports.details(CHAT)).contains("Оценка недоступных: 4 из 7");
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void cleanupVerifiesRemovalAndContinuesAfterPermanentError() {
        prepareScan(new Participant(USER, Deletion.DELETED), new Participant(51L, Deletion.DELETED),
                new Participant(55L, Deletion.DELETED));
        bot.failedBan = USER;
        runCleanup(false);
        assertThat(candidate(USER)).isEqualTo("FAILED");
        assertThat(candidate(51L)).isEqualTo("REMOVED");
        assertThat(candidate(55L)).isEqualTo("LIMIT_REACHED");
        assertThat(bot.member(CHAT, 51).present()).isFalse();
    }

    @Test
    void scheduledCleanupCanActOnlyInSelectedAllowedChatsWithModerationOff() {
        long otherChat = -100124L;
        long unlistedChat = -100125L;
        long whitelistedUser = 51L;
        var selectedTelegram = new TelegramSettings(true, telegram.token(), Set.of(CHAT, otherChat));
        var settings = new CleanupSettings(false, 2, 1000, true, "python", "participants.py",
                123, "", "", Set.of(CHAT, unlistedChat));
        var disabledModeration = new ModerationSettings(false, false, 90, Set.of(), false, false, false);
        var selectedGuard = new ModerationGuard(disabledModeration, settings, selectedTelegram, chatSettings, members, bot,
                new org.telegramantibot.admin.OwnerAccess(Long.toString(OWNER)), health, preferences);
        var selectedCleanup = new DeletedAccountCleanupService(provider, new DeletedAccountDetector(), reports,
                settings, selectedTelegram, selectedGuard, bot, clock, preferences, sanctions);
        var scheduler = new CleanupScheduler(selectedTelegram, settings, reports, selectedCleanup, lease, notifications,
                clock, "Europe/Minsk", preferences);
        prepareScan(new Participant(USER, Deletion.DELETED), new Participant(whitelistedUser, Deletion.DELETED));
        members.whitelist(CHAT, whitelistedUser, ADMIN, true);

        assertThat(selectedGuard.enabled(CHAT)).isFalse();
        assertThat(selectedCleanup.dryRun(otherChat)).isTrue();
        assertThat(selectedCleanup.dryRun(unlistedChat)).isTrue();
        clock.now = clock.now.truncatedTo(ChronoUnit.DAYS).plusSeconds(3600);
        health.succeeded();
        scheduler.schedule();
        assertThat(reports.next().orElseThrow().dryRun()).isFalse();
        scheduler.work();
        assertThat(count("cleanup_runs")).isEqualTo(1);
        assertThat(candidate(USER)).isEqualTo("REMOVED");
        assertThat(count("cleanup_candidates")).isOne();
        assertThat(bot.calls("banChatMember")).singleElement().satisfies(call -> {
            assertThat(call.get("chat_id")).isEqualTo(CHAT);
            assertThat(call.get("user_id")).isEqualTo(USER);
        });

        chatSettings.save(new ChatSettings(CHAT, true));
        assertThat(selectedCleanup.dryRun(CHAT)).isTrue();
        scheduler.schedule();
        assertThat(count("cleanup_runs")).isOne();
    }

    @Test
    void cleanupStoresRateLimitAndPreventsPrematureRuns() {
        prepareScan(new Participant(USER, Deletion.DELETED));
        bot.rateLimitedBan = USER;
        runCleanup(false);
        assertThat(candidate(USER)).isEqualTo("RATE_LIMITED");
        assertThat(reports.summary(CHAT)).contains("RATE_LIMITED");
        assertThat(reports.request(CHAT, false)).isEmpty();
        assertThat(bot.calls("banChatMember")).hasSize(1);
    }

    @Test
    void cleanupReportsUnconfiguredProviderAndKnownTotal() {
        when(provider.scan(CHAT)).thenReturn(new Scan(Status.NOT_CONFIGURED, 0, null, List.of(),
                "mtproto_configuration_missing", 0));
        runCleanup(true);
        assertThat(reports.summary(CHAT)).contains("NOT_CONFIGURED", "7 из 7");
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void activeOrUnverifiedUserIsSkippedWhenCleanupRechecksEvidence() {
        prepareScan(new Participant(USER, Deletion.DELETED));
        when(provider.confirm(CHAT, USER)).thenReturn(new Scan(Status.OK, 1, null,
                List.of(new Participant(USER, Deletion.ACTIVE)), "target_seen", 0));
        runCleanup(false);
        assertThat(candidate(USER)).isEqualTo("NOT_CONFIRMED");
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void captchaDoesNotBanWhenPollingFailsAfterWrongAnswer() {
        join(USER);
        drain();
        callback(USER, solution() == 4 ? 5 : 4, CHAT, messageId());
        health.failed(false);
        clock.advance(95);
        captcha.expire();
        drain();
        assertThat(state()).isEqualTo("CANCELLED");
        assertThat(bot.calls("banChatMember")).isEmpty();
    }

    @Test
    void pollingLeaseAllowsOnlyOneWorker() throws Exception {
        try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var entered = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            var holding = executor.submit(() -> lease.run(1, 0, () -> {
                entered.countDown();
                try {
                    release.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }));
            try {
                assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(lease.run(1, 0, () -> { throw new AssertionError("second polling worker"); })).isFalse();
            } finally {
                release.countDown();
            }
            assertThat(holding.get()).isTrue();
        }
    }

    private void prepareScan(Participant... candidates) {
        when(provider.scan(anyLong())).thenReturn(new Scan(Status.OK, 3, 6, List.of(candidates),
                "api_page_exhausted", 0));
        when(provider.confirm(anyLong(), anyLong())).thenAnswer(call -> new Scan(Status.OK, 1, null,
                java.util.Arrays.stream(candidates).filter(candidate -> candidate.id() == call.<Long>getArgument(1)).toList(),
                "target_seen", 0));
    }

    private void runCleanup(boolean dry) {
        reports.request(CHAT, dry).orElseThrow();
        cleanup.run(reports.next().orElseThrow());
    }

    private String candidate(long user) {
        return db.sql("select status from cleanup_candidates where user_id=:id").param("id", user)
                .query(String.class).single();
    }

    private ModerationWorker worker(CaptchaService service) {
        return new ModerationWorker(telegram, lease, transaction, actions, service, spam, commands, clock, notifications, panel,
                policy, groupReports, advanced, backup);
    }

    private void drain() {
        for (int i = 0; i < 20; i++) {
            worker.work();
        }
    }

    private int count(String table) {
        return db.sql("select count(*) from " + table).query(Integer.class).single();
    }

    private String state() {
        return db.sql("select state from captcha_challenges").query(String.class).single();
    }

    private int solution() {
        return db.sql("select left_number + right_number from captcha_challenges").query(Integer.class).single();
    }

    private long messageId() {
        return db.sql("select message_id from captcha_challenges").query(Long.class).single();
    }

    private void join(long user) {
        membership(user, "left", "member", false);
    }

    private void membership(long user, String from, String to, boolean isBot) {
        updates.accept(membershipUpdate(user, from, to, isBot));
    }

    private JsonNode membershipUpdate(long user, String from, String to, boolean isBot) {
        JsonNode current = bot.member(to, user, isBot);
        bot.members.put(user, current);
        return json(Map.of("update_id", ++sequence, "chat_member", Map.of(
                "date", clock.instant().getEpochSecond(), "chat", chat(),
                "old_chat_member", bot.member(from, user, isBot), "new_chat_member", current)));
    }

    private void callback(long user, int choice, long promptChat, long message) {
        String id = db.sql("select id::text from captcha_challenges").query(String.class).single();
        updates.accept(json(Map.of("update_id", ++sequence, "callback_query", Map.of(
                "id", "callback-" + sequence, "from", from(user), "data", "c:" + id + ":" + choice,
                "message", Map.of("chat", Map.of("id", promptChat), "message_id", message)))));
    }

    private void command(long user, String text) {
        message(user, text, List.of(Map.of("type", "bot_command", "offset", 0, "length", text.split(" ")[0].length())));
    }

    private void privateCommand(long user, String text) {
        privateCommand(user, text, Map.of());
    }

    private void privateCommand(long user, String text, Map<String, Object> extra) {
        Map<String, Object> value = new java.util.HashMap<>(Map.of("message_id", ++sequence,
                "date", clock.instant().getEpochSecond(), "chat", Map.of("id", user, "type", "private"),
                "from", from(user), "text", text, "entities",
                List.of(Map.of("type", "bot_command", "offset", 0, "length", text.split(" ")[0].length()))));
        value.putAll(extra);
        updates.accept(json(Map.of("update_id", sequence, "message", value)));
    }

    private void message(long user, String text) {
        message(user, text, List.of());
    }

    private void message(long user, String text, List<Map<String, Object>> entities) {
        updates.accept(json(Map.of("update_id", ++sequence, "message", Map.of("message_id", sequence,
                "date", clock.instant().getEpochSecond(), "chat", chat(), "from", from(user),
                "text", text, "entities", entities))));
    }

    private Map<String, Object> chat() {
        return Map.of("id", CHAT, "type", "supergroup");
    }

    private Map<String, Object> from(long user) {
        return Map.of("id", user, "is_bot", false);
    }

    private JsonNode json(Object value) {
        return mapper.valueToTree(value);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Fixtures {
        @Bean @Primary StubBot stubBot(ObjectMapper mapper) { return new StubBot(mapper); }
        @Bean @Primary TestClock testClock() { return new TestClock(); }
    }

    static class TestClock extends Clock {
        Instant now = Instant.now();

        void advance(long seconds) { now = now.plusSeconds(seconds); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }

    static class StubBot implements BotApi {
        private final ObjectMapper mapper;
        private final Map<Long, JsonNode> members = new HashMap<>();
        private final Map<String, List<Map<String, ?>>> calls = new HashMap<>();
        private final Map<Long, Map<String, ?>> rendered = new HashMap<>();
        private final JsonNode defaultPermissions;
        private long failedBan;
        private long rateLimitedBan;
        private long nextMessage;
        private String unavailableMethod;
        private int memberCount;

        StubBot(ObjectMapper mapper) {
            this.mapper = mapper;
            this.defaultPermissions = json(Map.of("can_send_messages", true, "can_send_photos", false));
        }

        void reset() {
            members.clear();
            calls.clear();
            rendered.clear();
            failedBan = 0;
            rateLimitedBan = 0;
            nextMessage = 100;
            memberCount = 7;
            unavailableMethod = "";
            members.put(ADMIN, member("administrator", ADMIN, false));
            members.put(BOT, member("administrator", BOT, true));
        }

        List<Map<String, ?>> calls(String method) {
            return calls.getOrDefault(method, List.of());
        }

        @Override
        public JsonNode call(String method, Map<String, ?> body) {
            calls.computeIfAbsent(method, ignored -> new ArrayList<>()).add(body);
            if (method.equals(unavailableMethod)) throw new TelegramException(method, 504, 0);
            long user = body.get("user_id") instanceof Number number ? number.longValue() : 0;
            return switch (method) {
                case "getMe" -> json(Map.of("id", BOT, "username", "test_antibot"));
                case "getChatMember" -> members.getOrDefault(user, member("member", user, false));
                case "getChatMemberCount" -> json(memberCount);
                case "getChat" -> json(Map.of("id", body.get("chat_id"), "title", "Test Group", "type", "supergroup", "username", "test_chat",
                        "permissions", defaultPermissions));
                case "sendMessage" -> {
                    long sent = ++nextMessage;
                    rendered.put(sent, body);
                    yield json(Map.of("message_id", sent));
                }
                case "editMessageText" -> {
                    rendered.put(((Number) body.get("message_id")).longValue(), body);
                    yield json(true);
                }
                case "restrictChatMember" -> {
                    var permissions = (Map<?, ?>) body.get("permissions");
                    members.put(user, Boolean.TRUE.equals(permissions.get("can_send_messages"))
                            ? member("member", user, false)
                            : json(Map.of("status", "restricted", "is_member", true,
                                    "until_date", body.get("until_date"), "user", Map.of("id", user, "is_bot", false))));
                    yield json(true);
                }
                case "banChatMember" -> {
                    if (user == failedBan || user == rateLimitedBan) {
                        throw new TelegramException(method, user == failedBan ? 400 : 429, 60);
                    }
                    members.put(user, member("kicked", user, false));
                    yield json(true);
                }
                case "unbanChatMember" -> {
                    if (Boolean.FALSE.equals(body.get("only_if_banned")) || "kicked".equals(members.getOrDefault(user,
                            member("member", user, false)).path("status").asText())) {
                        members.put(user, member("left", user, false));
                    }
                    yield json(true);
                }
                case "approveChatJoinRequest", "declineChatJoinRequest",
                     "answerCallbackQuery", "deleteMessage", "setMyCommands", "editMessageReplyMarkup" -> json(true);
                default -> throw new AssertionError("Unexpected Bot API method " + method);
            };
        }

        boolean effectivePermission(long id, String permission) {
            JsonNode member = members.get(id);
            return defaultPermissions.path(permission).asBoolean()
                    && (!"restricted".equals(member.path("status").asString()) || member.path(permission).asBoolean());
        }

        JsonNode member(String status, long id, boolean bot) {
            return json(Map.of("status", status, "can_invite_users", true, "can_restrict_members", true, "can_delete_messages", true,
                    "user", Map.of("id", id, "is_bot", bot)));
        }

        private JsonNode json(Object value) {
            return mapper.valueToTree(value);
        }
    }
}
