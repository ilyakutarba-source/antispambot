package org.telegramantibot.telegram;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

public interface BotApi {
    List<String> PERMISSIONS = List.of("can_send_messages", "can_send_audios", "can_send_documents",
            "can_send_photos", "can_send_videos", "can_send_video_notes", "can_send_voice_notes",
            "can_send_polls", "can_send_other_messages", "can_add_web_page_previews", "can_react_to_messages",
            "can_edit_tag", "can_change_info", "can_invite_users", "can_pin_messages", "can_manage_topics");

    JsonNode call(String method, Map<String, ?> body);

    default Member member(long chat, long user) {
        JsonNode result = call("getChatMember", target(chat, user));
        var member = Member.from(result);
        if (!member.known() || result.path("user").path("id").asLong() != user) {
            throw new TelegramException("getChatMember", 0, 0);
        }
        return member;
    }

    default long send(long chat, String text, Map<String, ?> extras) {
        var body = new LinkedHashMap<String, Object>();
        body.put("chat_id", chat);
        body.put("text", text);
        body.putAll(extras);
        long id = call("sendMessage", body).path("message_id").asLong();
        if (id <= 0) {
            throw new TelegramException("sendMessage", 0, 0);
        }
        return id;
    }

    default void restrict(long chat, long user, boolean lift, Instant until) {
        var permissions = new LinkedHashMap<String, Boolean>();
        PERMISSIONS.forEach(permission -> permissions.put(permission, lift));
        requireTrue("restrictChatMember", Map.of("chat_id", chat, "user_id", user,
                "permissions", permissions, "use_independent_chat_permissions", true,
                "until_date", until.getEpochSecond()));
    }

    default void ban(long chat, long user, Instant until) {
        requireTrue("banChatMember", Map.of("chat_id", chat, "user_id", user,
                "until_date", until.getEpochSecond(), "revoke_messages", false));
    }

    default void unban(long chat, long user) {
        requireTrue("unbanChatMember", Map.of("chat_id", chat, "user_id", user, "only_if_banned", true));
    }

    default void kick(long chat, long user) {
        // Telegram removes a current member when only_if_banned is false and permits rejoining.
        requireTrue("unbanChatMember", Map.of("chat_id", chat, "user_id", user, "only_if_banned", false));
    }

    default void requireTrue(String method, Map<String, ?> body) {
        if (!call(method, body).asBoolean()) {
            throw new TelegramException(method, 0, 0);
        }
    }

    static Map<String, Long> target(long chat, long user) {
        return Map.of("chat_id", chat, "user_id", user);
    }

    record Member(String status, boolean present, long until, boolean maySend, boolean bot,
                  boolean canRestrict, boolean canInvite) {
        public static Member from(JsonNode value) {
            String status = value.path("status").asText();
            boolean present = switch (status) {
                case "member", "administrator", "creator" -> true;
                case "restricted" -> value.path("is_member").asBoolean();
                default -> false;
            };
            boolean maySend = PERMISSIONS.stream().anyMatch(key -> value.path(key).asBoolean());
            return new Member(status, present, value.path("until_date").asLong(), maySend,
                    value.path("user").path("is_bot").asBoolean(),
                    value.path("can_restrict_members").asBoolean(),
                    value.path("can_invite_users").asBoolean());
        }

        public boolean known() {
            return present || "restricted".equals(status) || "left".equals(status) || "kicked".equals(status);
        }

        public boolean admin() {
            return "administrator".equals(status) || "creator".equals(status);
        }

        public boolean ownsMute(Instant expected) {
            return present && "restricted".equals(status) && !maySend && until == expected.getEpochSecond();
        }
    }
}
