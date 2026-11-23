package org.telegramantibot.config;

import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("telegram")
public record TelegramSettings(boolean enabled, String token, Set<Long> chatIds) {
    public TelegramSettings {
        chatIds = chatIds == null ? Set.of() : Set.copyOf(chatIds);
    }

    public boolean online() {
        return enabled && token != null && !token.isBlank();
    }

    @Override
    public String toString() {
        return "TelegramSettings[online=" + online() + ", chats=" + chatIds.size() + "]";
    }
}
