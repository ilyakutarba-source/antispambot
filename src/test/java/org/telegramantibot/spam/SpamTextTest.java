package org.telegramantibot.spam;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.telegramantibot.config.SpamSettings;
import tools.jackson.databind.ObjectMapper;

class SpamTextTest {
    private final SpamSettings settings = new SpamSettings(5, 10, 3, 60, 3, 600, 86400, 2, 3, 600,
            12, Set.of("spam.invalid"));

    @Test
    void normalizedHashIgnoresInvisibleSeparatorsAndCase() {
        var normalized = SpamText.normalize(" ＡТАКА\u200b \u00a0Ссылка ");
        assertThat(normalized).isEqualTo("aтака ссылка");
        assertThat(SpamText.fingerprint(normalized, List.of())).hasSize(64)
                .isEqualTo(SpamText.fingerprint("aтака ссылка", List.of()));
    }

    @Test
    void hiddenLinkIsReadFromTelegramEntity() {
        var entities = new ObjectMapper().readTree("""
                [{"type":"text_link","offset":0,"length":2,"url":"https://sub.spam.invalid/"}]
                """);
        assertThat(SpamText.risk("OK", SpamText.entityUrls(entities, "OK"), settings.deniedHosts()))
                .isEqualTo(SpamText.LinkRisk.DENIED);
    }

    @Test
    void linkAnalysisUsesDomainBoundariesAndDoesNotFlagOrdinaryLinks() {
        assertThat(SpamText.risk("https://goodspam.invalid/", List.of(), settings.deniedHosts()))
                .isEqualTo(SpamText.LinkRisk.NONE);
        assertThat(SpamText.risk("https://spam.invalid.example/", List.of(), settings.deniedHosts()))
                .isEqualTo(SpamText.LinkRisk.NONE);
        assertThat(SpamText.risk("https://example.com@192.0.2.1/", List.of(), settings.deniedHosts()))
                .isEqualTo(SpamText.LinkRisk.SUSPICIOUS);
    }

    @Test
    void rateAloneCannotEstablishViolation() {
        assertThat(SpamService.classify(settings, new SpamService.Counts(12, 1, 1), SpamText.LinkRisk.NONE,
                true, 40)).isNull();
    }

    @Test
    void coordinatedSpamRequiresMoreEvidenceThanSeveralOrdinaryUsersSharingText() {
        var counts = new SpamService.Counts(1, 1, 3);
        assertThat(SpamService.classify(settings, counts, SpamText.LinkRisk.NONE, false, 40)).isNull();
        assertThat(SpamService.classify(settings, counts, SpamText.LinkRisk.SUSPICIOUS, false, 40))
                .isEqualTo(new SpamService.Evidence("COORDINATED_SPAM", true));
    }
}
