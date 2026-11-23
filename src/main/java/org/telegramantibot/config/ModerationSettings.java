package org.telegramantibot.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("moderation")
public record ModerationSettings(boolean enabled, boolean joinRequests, @Min(15) @Max(240) int captchaSeconds,
                                 Set<Long> chatIds, boolean captchaEnabled, boolean spamRestrictions, boolean spamBans) {
    public ModerationSettings {
        chatIds = chatIds == null ? Set.of() : Set.copyOf(chatIds);
    }
}
