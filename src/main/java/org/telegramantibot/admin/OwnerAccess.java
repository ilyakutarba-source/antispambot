package org.telegramantibot.admin;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.telegramantibot.storage.ActionStore.Action;
import org.telegramantibot.storage.ActionStore.Kind;
import tools.jackson.databind.JsonNode;

@Component
public class OwnerAccess {
    private static final long USER_ID_LIMIT = 1L << 52;
    private final long owner;

    public OwnerAccess(@Value("${telegram.owner-user-id:}") String configuredId) {
        owner = parseUserId(configuredId.strip());
    }

    public static long parseUserId(String value) {
        if (!value.matches("[1-9][0-9]{0,15}")) {
            return 0;
        }
        long id = Long.parseLong(value);
        return id < USER_ID_LIMIT ? id : 0;
    }

    public long ownerId() {
        return owner;
    }

    public boolean isOwner(long id) {
        return owner != 0 && owner == id;
    }

    public static long privateSender(JsonNode message) {
        JsonNode from = message.path("from");
        JsonNode chat = message.path("chat");
        long sender = userId(from.path("id"));
        if (sender == 0 || !from.path("is_bot").isBoolean() || from.path("is_bot").asBoolean()
                || !"private".equals(chat.path("type").asText()) || sender != userId(chat.path("id"))
                || message.hasNonNull("sender_chat") || message.hasNonNull("forward_origin")
                || message.hasNonNull("forward_from") || message.hasNonNull("forward_from_chat")
                || message.hasNonNull("forward_sender_name") || message.hasNonNull("forward_date")
                || message.path("is_automatic_forward").asBoolean() || message.hasNonNull("via_bot")) {
            return 0;
        }
        return sender;
    }

    public static long userId(JsonNode node) {
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            return 0;
        }
        long id = node.asLong();
        return id > 0 && id < USER_ID_LIMIT ? id : 0;
    }

    public boolean permits(Action action) {
        return action.kind() == Kind.OWNER_COMMAND && action.chat() == action.user() && isOwner(action.user());
    }
}
