package org.telegramantibot.config;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("cleanup")
public record CleanupSettings(boolean dryRun, @Min(1) @Max(100) int actionLimit,
        @Min(1) @Max(5000) int scanLimit, boolean mtprotoEnabled, String python, String script,
        int apiId, String apiHash, String sessionDir, Set<Long> liveChatIds) {
    public CleanupSettings {
        liveChatIds = liveChatIds == null ? Set.of() : Set.copyOf(liveChatIds);
    }

    @Override
    public String toString() {
        return "CleanupSettings[dryRun=" + dryRun + ", mtprotoEnabled=" + mtprotoEnabled + "]";
    }
}
