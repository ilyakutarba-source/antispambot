package org.telegramantibot.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.telegramantibot.cleanup.DeletedAccountCleanupService;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.moderation.AdvancedProtection;
import org.telegramantibot.moderation.ModerationGuard;
import org.telegramantibot.storage.ActionStore.Action;
import org.telegramantibot.storage.ActionStore.Kind;
import org.telegramantibot.telegram.BotApi;
import tools.jackson.databind.ObjectMapper;

class AdminMiniAppTest {
    private static final long CHAT = -100123;
    private static final long OWNER = 42;
    private static final String TOKEN = "123:test-token";
    private static final String URL = "https://panel.example/miniapp/";
    private static final Instant NOW = Instant.parse("2026-01-01T10:00:00Z");
    private final OwnerAccess owner = new OwnerAccess("42");
    private final TelegramSettings telegram = new TelegramSettings(true, TOKEN, Set.of(CHAT));
    private final ModerationGuard guard = mock(ModerationGuard.class);
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void acceptsFreshTelegramSignatureOnlyForOwnerFromPrivateLaunch() throws Exception {
        when(guard.manages(CHAT)).thenReturn(true);
        var app = app();
        long date = NOW.getEpochSecond();
        String valid = signed(OWNER, date, "");
        assertThat(app.authorizes(valid)).isTrue();
        assertThat(app.authorizes(valid.replace("query_id=q", "query_id=other"))).isFalse();
        assertThat(app.authorizes(valid + "&auth_date=" + date)).isFalse();
        assertThat(app.authorizes(signed(43, date, ""))).isFalse();
        assertThat(app.authorizes(signed(OWNER, date - 601, ""))).isFalse();
        assertThat(app.authorizes(signed(OWNER, date, "chat_type=supergroup\n"))).isFalse();
        when(guard.manages(CHAT)).thenReturn(false);
        assertThat(app.authorizes(valid)).isFalse();
    }

    @Test
    void deniedSnapshotDoesNotReadGroupData() {
        when(guard.manages(CHAT)).thenReturn(true);
        var data = mock(PanelQueries.class);
        var controller = new MiniAppController(app(), data, guard, null, null, null, clock, mock(OwnerOperations.class), "Europe/Minsk");
        assertThat(controller.page()).isEqualTo("forward:/miniapp/index.html");
        var response = controller.snapshot(null);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        verifyNoInteractions(data);
    }

    @Test
    void adminOpensWebAppOnlyInOwnersPrivateChat() {
        when(guard.manages(CHAT)).thenReturn(true);
        var bot = mock(BotApi.class);
        var panels = mock(PanelStore.class);
        when(bot.send(eq(OWNER), anyString(), any())).thenReturn(123L);
        var panel = new AdminPanel(owner, telegram, guard, panels, null, null, mock(OwnerOperations.class),
                null, bot, clock, null, null, null, app());

        assertThat(panel.open(new Action(1, CHAT, OWNER, Kind.OWNER_COMMAND, null, "/admin", 0, NOW), true)).isFalse();
        assertThat(panel.open(new Action(2, 43, 43, Kind.OWNER_COMMAND, null, "/admin", 0, NOW), true)).isFalse();
        verifyNoInteractions(bot);
        assertThat(panel.open(new Action(3, OWNER, OWNER, Kind.OWNER_COMMAND, null, "/admin", 0, NOW), true)).isTrue();
        verify(bot).send(eq(OWNER), anyString(), eq(Map.of(
                "reply_markup", Map.of("inline_keyboard", List.of(List.of(
                        Map.of("text", "Открыть управление", "web_app", Map.of("url", URL))))),
                "disable_notification", true)));
        verify(panels).activate(eq(OWNER), eq(123L), eq(CHAT), isNull(), any());
    }

    @Test
    void authorizedSnapshotReportsEffectiveModeAndFiltersJournalDetails() throws Exception {
        when(guard.manages(CHAT)).thenReturn(true);
        when(guard.captchaEnabled(CHAT)).thenReturn(true);
        when(guard.captchaTimeoutKickEnabled(CHAT)).thenReturn(true);
        when(guard.observation(CHAT)).thenReturn(true);
        when(guard.telegramAvailable()).thenReturn(true);
        var data = mock(PanelQueries.class);
        when(data.title(CHAT)).thenReturn("Test Group");
        when(data.memberCount(CHAT)).thenReturn("277 (Bot API)");
        when(data.journalEntries(CHAT, "mini", 35, 0)).thenReturn(List.of(
                new PanelQueries.JournalEntry("01.01 13:00", "SETTING", "synthetic-private-value")));
        var preferences = mock(AdminPreferences.class);
        when(preferences.cleanupCron(CHAT)).thenReturn("-");
        var controller = new MiniAppController(app(), data, guard, preferences, mock(AdvancedProtection.class),
                mock(DeletedAccountCleanupService.class), clock, mock(OwnerOperations.class), "Europe/Minsk");
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(get("/miniapp/")).andExpect(forwardedUrl("/miniapp/index.html"));
        var response = mvc.perform(post("/miniapp/api/snapshot")
                        .header("X-Telegram-Init-Data", signed(OWNER, NOW.getEpochSecond(), "")))
                .andExpect(status().isOk()).andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.title").value("Test Group"))
                .andExpect(jsonPath("$.settings.captchaTimeout").value("Приостановлено"))
                .andExpect(jsonPath("$.journal[0].label").value("Обновлены настройки защиты"))
                .andReturn().getResponse();
        assertThat(response.getContentAsString()).doesNotContain("synthetic-private-value");
    }

    @Test
    void settingsConfirmIsSingleUseAndBoundToTheVerifiedTelegramLaunch() throws Exception {
        when(guard.manages(CHAT)).thenReturn(true);
        var operations = mock(OwnerOperations.class);
        var controller = new MiniAppController(app(), null, guard, null, null, null, clock, operations, "Europe/Minsk");
        var edit = new MiniAppController.Edit("CAPTCHA_TIMEOUT_KICK", "true");
        String ownerData = signed(OWNER, NOW.getEpochSecond(), "");
        String otherLaunch = signed(OWNER, NOW.getEpochSecond() - 1, "");
        assertThat(controller.preview(null, edit).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(controller.preview(ownerData, new MiniAppController.Edit("DENIED_HOSTS", "test")).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST);
        var preview = (MiniAppController.Preview) controller.preview(ownerData, edit).getBody();
        var confirm = new MiniAppController.Confirm(preview.token());
        assertThat(controller.confirm(otherLaunch, confirm).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        verifyNoInteractions(operations);
        assertThat(controller.confirm(ownerData, confirm).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(controller.confirm(ownerData, confirm).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        verify(operations).setting(OWNER, CHAT, AdminPreferences.Key.CAPTCHA_TIMEOUT_KICK, "true");
        verifyNoMoreInteractions(operations);
    }

    @Test
    void joinsDistinguishConfirmedExclusionFromMissingEvidence() {
        var silent = new PanelQueries.JoinEvidence("10.12 13:00", "42", 40, true, "CANCELLED",
                "DONE", "DONE", true, false, "KICK", "MEMBERSHIP_CHANGED", new java.math.BigDecimal("40.76"));
        assertThat(MiniAppController.describeJoin(silent))
                .extracting(MiniAppController.Join::answer, MiniAppController.Join::outcome, MiniAppController.Join::seconds,
                        MiniAppController.Join::kickedAfterSeconds)
                .containsExactly("Ответа не было", "Исключён за молчание", 40, new java.math.BigDecimal("40.76"));
        var old = new PanelQueries.JoinEvidence("10.12 13:00", "42", null, false, null,
                null, null, false, false, null, null, null);
        assertThat(MiniAppController.describeJoin(old).reason()).isEqualTo("Точная причина не записана.");
        var observed = new PanelQueries.JoinEvidence("10.12 13:00", "42", null, false, null,
                null, null, false, false, null, "OBSERVATION", null);
        assertThat(MiniAppController.describeJoin(observed).reason()).contains("режим наблюдения");
        var failure = new PanelQueries.JoinEvidence("10.12 13:00", "42", 40, true, "EXPIRED",
                "DONE", "FAILED", true, false, null, null, null);
        assertThat(MiniAppController.describeJoin(failure).outcome()).isEqualTo("Исключение не подтверждено");
        assertThat(MiniAppController.describeJoin(failure).kickedAfterSeconds()).isNull();
    }

    private AdminMiniApp app() {
        return new AdminMiniApp(URL, CHAT, owner, guard, telegram, clock, new ObjectMapper());
    }

    private static String signed(long user, long date, String channel) throws Exception {
        String payload = "{\"id\":" + user + "}";
        String data = "auth_date=" + date + "\n" + channel + "query_id=q\nsignature=synthetic\nuser=" + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("WebAppData".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] key = mac.doFinal(TOKEN.getBytes(StandardCharsets.UTF_8));
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        String hash = HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        return "user=" + URLEncoder.encode(payload, StandardCharsets.UTF_8) + "&" + channel.replace("\n", "&")
                + "query_id=q&auth_date=" + date + "&signature=synthetic&hash=" + hash;
    }
}
