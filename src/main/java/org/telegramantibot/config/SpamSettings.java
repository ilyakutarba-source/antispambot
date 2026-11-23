package org.telegramantibot.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("spam")
public record SpamSettings(
        @Min(2) int rateCount, @Min(1) @Max(3600) int rateSeconds,
        @Min(2) int repeatCount, @Min(1) @Max(3600) int repeatSeconds, @Min(2) int crossUsers,
        @Min(1) int newcomerSeconds, @Min(60) @Max(2592000) int violationSeconds,
        @Min(2) int muteAfter, @Min(3) int banAfter, @Min(60) @Max(86400) int muteSeconds,
        @Min(1) @Max(256) int minimumTextLength, Set<String> deniedHosts) {
    public SpamSettings {
        deniedHosts = deniedHosts == null ? Set.of() : deniedHosts.stream()
                .map(host -> host.strip().toLowerCase(Locale.ROOT).replaceFirst("[.]$", ""))
                .filter(host -> !host.isBlank())
                .collect(Collectors.toUnmodifiableSet());
    }

    @AssertTrue(message = "spam.ban-after must be greater than spam.mute-after")
    public boolean isEscalationOrdered() {
        return banAfter > muteAfter;
    }
}
