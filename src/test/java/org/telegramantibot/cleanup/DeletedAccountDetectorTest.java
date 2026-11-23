package org.telegramantibot.cleanup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.telegramantibot.cleanup.ParticipantProvider.Deletion;
import org.telegramantibot.cleanup.ParticipantProvider.Participant;
import org.telegramantibot.cleanup.ParticipantProvider.Status;
import org.telegramantibot.config.CleanupSettings;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.telegram.BotApi;
import tools.jackson.databind.ObjectMapper;

class DeletedAccountDetectorTest {
    @Test
    void requiresExplicitConfirmedDeletion() {
        var detector = new DeletedAccountDetector();
        assertThat(detector.confirmed(new Participant(1, Deletion.DELETED))).isTrue();
        assertThat(detector.confirmed(new Participant(2, Deletion.ACTIVE))).isFalse();
        assertThat(detector.confirmed(new Participant(3, Deletion.UNKNOWN))).isFalse();
        assertThat(detector.confirmed(new Participant(0, Deletion.DELETED))).isFalse();
    }

    @Test
    void bridgeDoesNotStartInOfflineMode() {
        BotApi api = mock(BotApi.class);
        var provider = new MtProtoParticipantProvider(
                new CleanupSettings(true, 10, 1000, true, "python", "participants.py", 0, "", "", Set.of()),
                new TelegramSettings(false, "", Set.of()), api, new ObjectMapper());
        assertThat(provider.scan(-100L).status()).isEqualTo(Status.NOT_CONFIGURED);
        verifyNoInteractions(api);
    }

    @Test
    void privateSupergroupWithoutUsernameReachesBridge(@TempDir Path temporaryDirectory) {
        long chat = -1000000000007L;
        var mapper = new ObjectMapper();
        BotApi api = mock(BotApi.class);
        when(api.call("getChat", Map.of("chat_id", chat)))
                .thenReturn(mapper.valueToTree(Map.of("type", "supergroup", "id", chat)));
        var provider = new MtProtoParticipantProvider(
                new CleanupSettings(true, 10, 1000, true, temporaryDirectory.resolve("missing-python").toString(),
                        "participants.py", 123, "a".repeat(32), temporaryDirectory.toString(), Set.of()),
                new TelegramSettings(true, "123:test", Set.of(chat)), api, mapper);

        var scan = provider.scan(chat);
        assertThat(scan.status()).isEqualTo(Status.UNAVAILABLE);
        assertThat(scan.detail()).isEqualTo("bridge_start_failed");
    }

    @Test
    void parsesOnlyIdAndConfirmedEvidenceFromBridge() {
        var provider = new MtProtoParticipantProvider(null, null, null, new ObjectMapper());
        var scan = provider.parse("""
                {"status":"OK","observed":4,"total":10,"detail":"api_page_exhausted","candidates":[
                    {"id":1,"status":"DELETED"},{"id":2,"status":"UNKNOWN"}]}
                """);
        assertThat(scan.observed()).isEqualTo(4);
        assertThat(scan.reportedTotal()).isEqualTo(10);
        assertThat(scan.candidates()).containsExactly(new Participant(1, Deletion.DELETED),
                new Participant(2, Deletion.UNKNOWN));
    }
}
