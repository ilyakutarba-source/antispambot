package org.telegramantibot.storage;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "chat_settings")
public class ChatSettings {
    @Id
    private Long chatId;

    @Column(nullable = false)
    private boolean panic;

    protected ChatSettings() {}

    public ChatSettings(long chatId, boolean panic) {
        this.chatId = chatId;
        this.panic = panic;
    }

    public boolean panic() {
        return panic;
    }
}
