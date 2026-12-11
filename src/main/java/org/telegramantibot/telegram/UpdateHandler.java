package org.telegramantibot.telegram;

import java.time.Clock;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.telegramantibot.admin.AdminCommands;
import org.telegramantibot.admin.AdvancedViews;
import org.telegramantibot.admin.OwnerAccess;
import org.telegramantibot.captcha.CaptchaService;
import org.telegramantibot.captcha.CaptchaService.JoinNote;
import org.telegramantibot.config.ModerationSettings;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.moderation.AdvancedProtection;
import org.telegramantibot.moderation.AdvancedProtection.Signal;
import org.telegramantibot.moderation.GroupReports;
import org.telegramantibot.spam.SpamService;
import org.telegramantibot.spam.PolicyRules;
import org.telegramantibot.storage.ActionStore;
import org.telegramantibot.storage.MemberStore;
import org.telegramantibot.telegram.BotApi.Member;
import tools.jackson.databind.JsonNode;

@Service
public class UpdateHandler {
    private final JdbcClient db;
    private final TelegramSettings telegram;
    private final ModerationSettings config;
    private final MemberStore members;
    private final CaptchaService captcha;
    private final SpamService spam;
    private final ActionStore actions;
    private final OwnerAccess owner;
    private final Clock clock;
    private final AdvancedProtection protection;
    private final GroupReports reports;
    private final PolicyRules rules;

    public UpdateHandler(JdbcClient db, TelegramSettings telegram, ModerationSettings config,
                         MemberStore members, CaptchaService captcha, SpamService spam, ActionStore actions,
                         OwnerAccess owner, Clock clock, AdvancedProtection protection, GroupReports reports, PolicyRules rules) {
        this.db = db;
        this.telegram = telegram;
        this.config = config;
        this.members = members;
        this.captcha = captcha;
        this.spam = spam;
        this.actions = actions;
        this.owner = owner;
        this.clock = clock;
        this.protection = protection;
        this.reports = reports;
        this.rules = rules;
    }

    @Transactional
    public boolean accept(JsonNode update) {
        long id = update.path("update_id").asLong(-1);
        if (id < 0 || db.sql("insert into processed_updates (update_id) values (:id) on conflict do nothing")
                .param("id", id).update() == 0) {
            return false;
        }
        if (update.hasNonNull("chat_member")) {
            membership(update.path("chat_member"));
        } else if (update.hasNonNull("chat_join_request")) {
            joinRequest(update.path("chat_join_request"));
        } else if (update.hasNonNull("callback_query")) {
            callback(id, update.path("callback_query"));
        } else if (update.hasNonNull("message")) {
            message(id, update.path("message"));
        } else if (update.hasNonNull("edited_message")) {
            edited(update.path("edited_message"));
        }
        return true;
    }

    private void membership(JsonNode value) {
        JsonNode chat = value.path("chat");
        long chatId = chat.path("id").asLong();
        if (!managed(chat)) {
            return;
        }
        JsonNode newMember = value.path("new_chat_member");
        Member before = Member.from(value.path("old_chat_member"));
        Member after = Member.from(newMember);
        long user = newMember.path("user").path("id").asLong();
        if (user <= 0 || !before.known() || !after.known()) {
            return;
        }
        Instant event = eventTime(value);
        boolean joined = !before.present() && after.present();
        if (!members.update(chatId, user, after, event, joined)) {
            return;
        }
        if (joined && !after.bot() && !event.equals(Instant.EPOCH)) {
            db.sql("insert into member_join_observation (chat_id,user_id,joined_at) values (:chat,:user,:at) on conflict do nothing")
                    .param("chat", chatId).param("user", user).param("at", java.sql.Timestamp.from(event)).update();
            if (!after.admin()) protection.observe(chatId, user, Signal.JOIN, event);
        }
        if (!after.present() || after.admin()) {
            captcha.cancel(chatId, user, false);
        } else if (joined) {
            boolean approvedByRequest = captchaRequestCompleted(chatId, user)
                    || value.path("via_join_request").asBoolean();
            if (!approvedByRequest && "supergroup".equals(chat.path("type").asText())
                    && "member".equals(after.status()) && !after.bot()) {
                captcha.start(chatId, user, chatId, false, event);
            } else if (!after.bot()) {
                captcha.noteJoin(chatId, user, event, approvedByRequest ? JoinNote.REQUEST_FLOW : JoinNote.INELIGIBLE);
            }
        }
    }

    private boolean captchaRequestCompleted(long chat, long user) {
        boolean pending = db.sql("""
                select exists (select 1 from captcha_challenges where chat_id=:chat and user_id=:usr
                    and join_request and expires_at > now() - interval '30 seconds'
                    and state in ('PENDING','FAILED','PASSED','EXPIRED'))
                """).param("chat", chat).param("usr", user).query(Boolean.class).single();
        if (pending) {
            captcha.cancel(chat, user, true);
        }
        return pending;
    }

    private void joinRequest(JsonNode value) {
        JsonNode from = value.path("from");
        JsonNode chat = value.path("chat");
        long user = from.path("id").asLong();
        long privateChat = value.path("user_chat_id").asLong();
        if (managed(chat) && user > 0 && !from.path("is_bot").asBoolean()) {
            protection.observe(chat.path("id").asLong(), user, Signal.REQUEST, eventTime(value));
        }
        if (config.joinRequests() && !value.hasNonNull("query_id") && managed(chat) && user > 0 && privateChat > 0
                && !from.path("is_bot").asBoolean()) {
            captcha.start(chat.path("id").asLong(), user, privateChat, true, eventTime(value));
        }
    }

    private Instant eventTime(JsonNode value) {
        long seconds = value.path("date").asLong();
        Instant now = clock.instant();
        return seconds > 0 && seconds <= now.getEpochSecond() + 5 ? Instant.ofEpochSecond(seconds) : Instant.EPOCH;
    }

    private void callback(long id, JsonNode value) {
        JsonNode message = value.path("message");
        long user = OwnerAccess.userId(value.path("from").path("id"));
        if (user == 0 || value.path("from").path("is_bot").asBoolean()) {
            return;
        }
        String data = value.path("data").asText();
        String callbackId = value.path("id").asText();
        if (data.startsWith("panel:") || data.startsWith("report:")) {
            var chat = message.path("chat");
            long privateId = value.path("from").path("is_bot").isBoolean() && "private".equals(chat.path("type").asText())
                    && OwnerAccess.userId(chat.path("id")) == user && !value.hasNonNull("inline_message_id") ? user : 0;
            if (callbackId.matches("[-A-Za-z0-9_:]{1,128}")) {
                boolean report = data.startsWith("report:");
                String token = report ? (data.matches("report:[0-9a-f-]{36}:[vrbd]") ? data.substring(7) : "")
                        : (data.matches("panel:[0-9a-f-]{36}") ? data.substring(6) : "");
                actions.enqueue("panel:" + id, privateId, user, report ? ActionStore.Kind.REPORT_CALLBACK : ActionStore.Kind.PANEL_CALLBACK, null,
                        callbackId + "\n" + message.path("message_id").asLong() + "\n" + token);
            }
            return;
        }
        captcha.answer(id, callbackId, user,
                message.path("chat").path("id").asLong(), message.path("message_id").asLong(),
                data);
    }

    private void message(long id, JsonNode value) {
        JsonNode from = value.path("from");
        JsonNode chat = value.path("chat");
        long chatId = chat.path("id").asLong();
        long user = from.path("id").asLong();
        boolean privateChat = "private".equals(chat.path("type").asText()) && chatId == user;
        if (user <= 0 || from.path("is_bot").asBoolean() || value.hasNonNull("sender_chat")
                || (!managed(chat) && !privateChat)) {
            return;
        }
        String text = value.path("text").asText();
        JsonNode first = value.path("entities").path(0);
        if (text.startsWith("/") && "bot_command".equals(first.path("type").asText())
                && first.path("offset").asInt(-1) == 0) {
            if (!privateChat && reports.isCommand(text, first.path("length").asInt(-1))) {
                reports.accept(id, chatId, user, value, text, eventTime(value));
            } else {
                queueCommand(id, value, text);
            }
        } else if (privateChat && !text.isBlank()) {
            queuePanelInput(id, value, text);
        } else if (!privateChat && (value.hasNonNull("text") || value.hasNonNull("caption")
                || value.hasNonNull("photo") || value.hasNonNull("video") || value.hasNonNull("sticker"))) {
            spam.observe(chatId, user, value);
        }
    }

    private void edited(JsonNode message) {
        var chat = message.path("chat");
        var from = message.path("from");
        long user = OwnerAccess.userId(from.path("id"));
        if (managed(chat) && user > 0 && from.path("is_bot").isBoolean() && !from.path("is_bot").asBoolean()
                && !message.hasNonNull("sender_chat") && (message.hasNonNull("text") || message.hasNonNull("caption"))) {
            spam.edit(chat.path("id").asLong(), user, message);
        }
    }

    private void queuePanelInput(long id, JsonNode message, String text) {
        long actor = OwnerAccess.privateSender(message);
        if (!owner.isOwner(actor) || !eventTime(message).plusSeconds(120).isAfter(clock.instant())) return;
        var pending = db.sql("select revision::text,input_kind,group_id from admin_panel where owner_id=:actor and input_kind is not null and expires_at>now()")
                .param("actor", actor).query((r, n) -> new PanelInput(r.getString(1), r.getString(2), r.getLong(3))).optional();
        if (pending.isPresent() && telegram.chatIds().contains(pending.get().group())) {
            var input = pending.get();
            String safe = safeInput(input, text.strip());
            actions.enqueue("panel-input:" + id, actor, actor, ActionStore.Kind.PANEL_INPUT, null,
                    input.revision() + "\n" + safe);
        }
    }

    private String safeInput(PanelInput input, String text) {
        if ("sample".equals(input.kind())) {
            if (text.length() > 500) return "Пример слишком длинный.";
            var result = rules.inspect(input.group(), text, java.util.List.of(), true, java.util.Set.of());
            var matches = result.matches().stream().limit(10).map(r -> "Правило #" + r.id() + " · "
                    + AdvancedViews.kindLabel(r.kind()) + " · " + AdvancedViews.reactionLabel(r.reaction())).toList();
            return (matches.isEmpty() ? "Совпадений с правилами нет." : String.join("\n", matches))
                    + (result.suspicious() ? "\nНайден подозрительный формат ссылки." : "")
                    + (result.promotion() ? "\nНайден рекламный сигнал." : "");
        }
        if (input.kind().startsWith("rule_value:")) {
            if (text.length() > 253) return "?";
            try {
                String type = input.kind().split(":")[2];
                return PolicyRules.parse(type + " LOG_ONLY " + text).value();
            } catch (IllegalArgumentException ex) {
                return "?";
            }
        }
        if (input.kind().startsWith("rule:")) {
            if (text.length() > 330) return "?";
            try {
                var draft = PolicyRules.parse(text);
                return draft.kind() + " " + draft.reaction() + " " + draft.value();
            } catch (IllegalArgumentException ex) {
                return "?";
            }
        }
        return text.length() <= 3500 && (text.matches("[-0-9A-Za-z., \\t\\n]+") || text.matches("[0-9]{2}:[0-9]{2}")) ? text : "?";
    }

    private record PanelInput(String revision, String kind, long group) {}

    private void queueCommand(long id, JsonNode message, String text) {
        long actor = OwnerAccess.privateSender(message);
        if (actor == 0 || !eventTime(message).plusSeconds(120).isAfter(clock.instant())) {
            return;
        }
        if (AdminCommands.isWhoami(text)) {
            actions.enqueue("whoami:" + id, actor, actor, ActionStore.Kind.WHOAMI, null, text.strip());
        } else if (owner.isOwner(actor) && AdminCommands.supported(text)) {
            actions.enqueue("owner-command:" + id, actor, actor, ActionStore.Kind.OWNER_COMMAND, null, text.strip());
        }
    }

    private boolean managed(JsonNode chat) {
        return telegram.chatIds().contains(chat.path("id").asLong())
                && ("supergroup".equals(chat.path("type").asText()) || "group".equals(chat.path("type").asText()));
    }
}
