package org.telegramantibot.captcha;

import static org.telegramantibot.storage.ActionStore.Kind.*;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.telegramantibot.captcha.CaptchaStore.Challenge;
import org.telegramantibot.captcha.CaptchaStore.State;
import org.telegramantibot.admin.AdminPreferences;
import org.telegramantibot.moderation.ModerationGuard;
import org.telegramantibot.moderation.AdvancedProtection;
import org.telegramantibot.moderation.Sanctions;
import org.telegramantibot.storage.ActionStore;
import org.telegramantibot.storage.ActionStore.Action;
import org.telegramantibot.telegram.BotApi;

@Service
public class CaptchaService {
    private static final String NO_ANSWER = "no_answer";
    private final SecureRandom random = new SecureRandom();
    private final CaptchaStore store;
    private final ActionStore actions;
    private final ModerationGuard guard;
    private final AdminPreferences audit;
    private final BotApi api;
    private final Clock clock;
    private final AdvancedProtection advanced;
    private final Sanctions sanctions;

    public CaptchaService(CaptchaStore store, ActionStore actions, ModerationGuard guard,
                          AdminPreferences audit, BotApi api, Clock clock, AdvancedProtection advanced, Sanctions sanctions) {
        this.store = store;
        this.actions = actions;
        this.guard = guard;
        this.audit = audit;
        this.api = api;
        this.clock = clock;
        this.advanced = advanced;
        this.sanctions = sanctions;
    }

    @Transactional
    public void start(long chat, long user, long promptChat, boolean joinRequest, Instant event) {
        if (!captchaEnabled(chat)) {
            return;
        }
        Instant now = clock.instant();
        Instant expires = event.plusSeconds(guard.captchaSeconds(chat));
        if (expires.isBefore(now.plusSeconds(5))) {
            return;
        }
        if (joinRequest && guard.trustedJoin(chat, user)) {
            actions.enqueue("trusted-join:" + chat + ":" + user + ":" + event.getEpochSecond(), chat, user,
                    TRUSTED_JOIN, null, Long.toString(expires.getEpochSecond()));
            return;
        }
        if (!guard.automatic(chat, user)) {
            return;
        }
        int left = random.nextInt(2, 10);
        int right = random.nextInt(2, 10);
        var unique = new TreeSet<Integer>();
        unique.add(left + right);
        while (unique.size() < 6) {
            unique.add(random.nextInt(4, 19));
        }
        var options = new ArrayList<>(unique);
        Collections.shuffle(options, random);
        String values = options.stream().map(Object::toString).collect(Collectors.joining(","));
        var challenge = new Challenge(UUID.randomUUID(), chat, user, promptChat, null, left, right, values,
                State.PENDING, joinRequest, expires, expires.plusSeconds(120));
        if (store.insert(challenge)) {
            actions.enqueue("prompt:" + challenge.id(), chat, user, CAPTCHA_PROMPT, challenge.id(), "");
        }
    }

    @Transactional
    public void cancel(long chat, long user, boolean requestsOnly) {
        for (Challenge challenge : store.cancel(chat, user, requestsOnly)) {
            finish(challenge);
        }
    }

    @Transactional
    public void expire() {
        for (Challenge challenge : store.due(clock.instant())) {
            boolean unansweredMember = challenge.state() == State.PENDING && !challenge.request();
            boolean deliveredFailure = (challenge.state() == State.FAILED
                    || (unansweredMember && guard.captchaTimeoutKickEnabled(challenge.chat())))
                    && challenge.message() != null && guard.telegramAvailable();
            State outcome = deliveredFailure ? State.EXPIRED : State.CANCELLED;
            store.state(challenge.id(), outcome);
            finish(challenge, unansweredMember && deliveredFailure ? NO_ANSWER : "");
        }
    }

    @Transactional
    public void answer(long update, String callbackId, long user, long promptChat, long message, String data) {
        if (!data.matches("c:[0-9a-f-]{36}:[0-9]{1,2}") || callbackId.isBlank()) {
            return;
        }
        UUID id;
        try {
            id = UUID.fromString(data.substring(2, 38));
        } catch (IllegalArgumentException exception) {
            return;
        }
        var found = store.lock(id);
        if (found.isEmpty()) {
            return;
        }
        Challenge c = found.get();
        if (c.promptChat() != promptChat || c.message() == null || c.message() != message) {
            return;
        }
        String answer = answer(c, user, Integer.parseInt(data.substring(39)));
        actions.enqueue("callback:" + update, c.chat(), user, CALLBACK_ANSWER, id, callbackId + "\n" + answer);
    }

    private String answer(Challenge c, long user, int value) {
        if (c.user() != user) {
            return "Эта проверка предназначена другому участнику.";
        }
        if (c.state() != State.PENDING || !clock.instant().isBefore(c.expires())) {
            return "Проверка уже завершена.";
        }
        if (value != c.left() + c.right()) {
            store.state(c.id(), State.FAILED);
            return "Ответ неверный.";
        }
        store.state(c.id(), State.PASSED);
        finish(c);
        return c.request() ? "Ответ принят. Бот обработает заявку." : "Ответ принят.";
    }

    private void finish(Challenge c) {
        finish(c, "");
    }

    private void finish(Challenge c, String reason) {
        actions.enqueue("finish:" + c.id(), c.chat(), c.user(), CAPTCHA_FINISH, c.id(), reason);
        if (c.message() != null) {
            actions.enqueue("delete:" + c.id(), c.chat(), c.user(), CAPTCHA_DELETE, c.id(), "");
        }
    }

    public boolean execute(Action action) {
        boolean completion = action.kind() == CAPTCHA_FINISH || action.kind() == CAPTCHA_DELETE;
        if (!guard.manages(action.chat()) || (!captchaEnabled(action.chat()) && !completion)) {
            return false;
        }
        if (action.kind() == TRUSTED_JOIN) {
            return approveTrusted(action);
        }
        if (action.kind() == CALLBACK_ANSWER) {
            String[] parts = action.payload().split("\n", 2);
            api.requireTrue("answerCallbackQuery", Map.of("callback_query_id", parts[0], "text", parts[1]));
            return true;
        }
        Challenge c = store.lock(action.challenge()).orElseThrow();
        return switch (action.kind()) {
            case CAPTCHA_PROMPT -> prompt(c);
            case CAPTCHA_MUTE -> mute(c);
            case CAPTCHA_FINISH -> resolve(c, NO_ANSWER.equals(action.payload()));
            case CAPTCHA_DELETE -> delete(c);
            default -> throw new IllegalArgumentException("Unsupported CAPTCHA action");
        };
    }

    private boolean approveTrusted(Action action) {
        long chat = action.chat();
        long user = action.user();
        if (clock.instant().getEpochSecond() >= Long.parseLong(action.payload())
                || !guard.telegramAvailable() || !guard.trustedJoin(chat, user) || !guard.canInvite(chat)) {
            return false;
        }
        var member = api.member(chat, user);
        if (member.present() || guard.protectedTarget(member) || "kicked".equals(member.status())) {
            return false;
        }
        api.requireTrue("approveChatJoinRequest", BotApi.target(chat, user));
        return true;
    }

    private boolean prompt(Challenge c) {
        if (c.state() != State.PENDING || c.message() != null || !guard.automatic(c.chat(), c.user())
                || !guard.telegramAvailable() || !clock.instant().plusSeconds(5).isBefore(c.expires())) {
            return false;
        }
        if (c.request()) {
            if (!guard.canInvite(c.chat())) {
                return false;
            }
        } else {
            var member = api.member(c.chat(), c.user());
            if (!"member".equals(member.status()) || guard.protectedTarget(member) || !guard.canRestrict(c.chat())) {
                return false;
            }
        }
        String[] buttons = c.options().split(",");
        var rows = new ArrayList<List<Map<String, String>>>();
        for (int index = 0; index < buttons.length; index += 3) {
            var row = new ArrayList<Map<String, String>>();
            for (int offset = index; offset < index + 3; offset++) {
                row.add(Map.of("text", buttons[offset], "callback_data", "c:" + c.id() + ":" + buttons[offset]));
            }
            rows.add(row);
        }
        String mention = c.request() ? "" : "<a href=\"tg://user?id=" + c.user() + "\">Новый участник</a>, ";
        String text = mention + "выберите ответ: " + c.left() + " + " + c.right() + ". До "
                + Math.max(1, java.time.Duration.between(clock.instant(), c.expires()).toSeconds()) + " сек. на проверку.";
        long message = api.send(c.promptChat(), text, Map.of(
                "parse_mode", "HTML", "reply_markup", Map.of("inline_keyboard", rows)));
        store.delivered(c.id(), message);
        if (!c.request()) {
            actions.enqueue("mute:" + c.id(), c.chat(), c.user(), CAPTCHA_MUTE, c.id(), "");
        }
        return true;
    }

    private boolean mute(Challenge c) {
        if ((c.state() != State.PENDING && c.state() != State.FAILED) || c.message() == null
                || !clock.instant().isBefore(c.expires()) || !guard.automatic(c.chat(), c.user()) || !guard.telegramAvailable()
                || !guard.canRestrict(c.chat())) {
            return false;
        }
        var member = api.member(c.chat(), c.user());
        if (member.ownsMute(c.muteUntil())) {
            return true;
        }
        if (!"member".equals(member.status()) || guard.protectedTarget(member)) {
            return false;
        }
        sanctions.apply(null, c.chat(), c.user(), Sanctions.Kind.TEMPORARY_RESTRICTION, "CAPTCHA", "Ожидание CAPTCHA", c.muteUntil(),
                () -> api.restrict(c.chat(), c.user(), false, c.muteUntil()));
        return true;
    }

    private boolean resolve(Challenge c, boolean unanswered) {
        boolean automatic = guard.captchaEnabled(c.chat()) && guard.automatic(c.chat(), c.user()) && guard.telegramAvailable();
        if (c.message() == null) {
            return false;
        }
        if (c.request()) {
            return resolveRequest(c, automatic);
        }
        if (!guard.canRestrict(c.chat())) {
            return false;
        }
        var member = api.member(c.chat(), c.user());
        if (guard.protectedTarget(member) || !member.ownsMute(c.muteUntil())) {
            return false;
        }
        if (c.state() == State.EXPIRED && automatic && guard.automatic(c.chat(), c.user())
                && (!unanswered || guard.captchaTimeoutKickEnabled(c.chat()))
                && clock.instant().isBefore(c.muteUntil().minusSeconds(10))) {
            if (unanswered) {
                String reason = "Нет ответа на CAPTCHA до истечения срока";
                sanctions.apply(null, c.chat(), c.user(), Sanctions.Kind.KICK, "CAPTCHA", reason, null,
                        () -> api.kick(c.chat(), c.user()));
                audit.event(c.chat(), "CAPTCHA_KICK", reason);
            } else {
                Instant until = clock.instant().plusSeconds(90).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
                sanctions.apply(null, c.chat(), c.user(), Sanctions.Kind.CAPTCHA_TIMEOUT, "CAPTCHA", "Неверный ответ до завершения CAPTCHA", until,
                        () -> api.ban(c.chat(), c.user(), until));
                audit.event(c.chat(), "CAPTCHA_BAN", "Временная блокировка после неверного ответа");
            }
        } else {
            api.restrict(c.chat(), c.user(), true, Instant.EPOCH);
        }
        return true;
    }

    private boolean captchaEnabled(long chat) {
        return guard.captchaEnabled(chat) || (advanced.enforces(chat) && advanced.raidActive(chat));
    }

    private boolean resolveRequest(Challenge c, boolean automatic) {
        if (!automatic || (c.state() != State.PASSED && c.state() != State.EXPIRED)
                || !clock.instant().isBefore(c.expires().plusSeconds(30)) || !guard.canInvite(c.chat())) {
            return false;
        }
        var member = api.member(c.chat(), c.user());
        if (member.present() || guard.protectedTarget(member) || "kicked".equals(member.status())) {
            return false;
        }
        String method = c.state() == State.PASSED ? "approveChatJoinRequest" : "declineChatJoinRequest";
        api.requireTrue(method, BotApi.target(c.chat(), c.user()));
        return true;
    }

    private boolean delete(Challenge c) {
        if (c.message() == null) {
            return false;
        }
        api.requireTrue("deleteMessage", Map.of("chat_id", c.promptChat(), "message_id", c.message()));
        return true;
    }
}
