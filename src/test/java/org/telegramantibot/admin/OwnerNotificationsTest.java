package org.telegramantibot.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.telegramantibot.cleanup.ParticipantProvider;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.storage.PgLease;
import org.telegramantibot.telegram.BotApi;
import org.telegramantibot.telegram.PollingHealth;
import org.telegramantibot.telegram.TelegramException;

class OwnerNotificationsTest {
    @Test
    void aBlockedPrivateDeliveryNeverFallsBackToAGroup() {
        var api = mock(BotApi.class);
        var quiet = Map.of("disable_notification", true);
        when(api.send(42L, "Тест", quiet)).thenThrow(new TelegramException("sendMessage", 403, 0));
        var notifications = notifications("42", api);
        assertThat(notifications.send("Тест")).isFalse();
        assertThat(notifications.send("Следующее сообщение")).isFalse();
        verify(api).send(42L, "Тест", quiet);
        verifyNoMoreInteractions(api);
    }

    @Test
    void absentOwnerMeansNoNotification() {
        var api = mock(BotApi.class);
        assertThat(notifications("", api).send("Тест")).isFalse();
        verifyNoInteractions(api);
    }

    private static OwnerNotifications notifications(String owner, BotApi api) {
        Clock clock = Clock.systemUTC();
        return new OwnerNotifications(new OwnerAccess(owner), new TelegramSettings(true, "123:synthetic", Set.of(-100123L)),
                api, new PollingHealth(clock), mock(ParticipantProvider.class), mock(JdbcClient.class), mock(PgLease.class),
                clock, true, mock(AdminPreferences.class), "Europe/Minsk");
    }
}
