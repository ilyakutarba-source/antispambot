package org.telegramantibot.spam;

import static org.telegramantibot.storage.ActionStore.Kind.SPAM_BAN;
import static org.telegramantibot.storage.ActionStore.Kind.SPAM_MUTE;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.telegramantibot.admin.AdminPreferences;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.config.SpamSettings;
import org.telegramantibot.moderation.ModerationGuard;
import org.telegramantibot.moderation.Sanctions;
import org.telegramantibot.storage.ActionStore;
import org.telegramantibot.storage.ActionStore.Action;
import org.telegramantibot.storage.MemberStore;
import org.telegramantibot.telegram.BotApi;
import tools.jackson.databind.JsonNode;

@Service
public class SpamService {
    private final SpamSettings settings;
    private final MemberStore members;
    private final ModerationGuard guard;
    private final ActionStore actions;
    private final BotApi api;
    private final JdbcClient db;
    private final Clock clock;
    private final AdminPreferences preferences;
    private final AdvancedSpam advanced;
    private final Sanctions sanctions;

    public SpamService(SpamSettings settings, MemberStore members, ModerationGuard guard,
                       ActionStore actions, BotApi api, JdbcClient db, Clock clock, AdminPreferences preferences,
                       AdvancedSpam advanced, Sanctions sanctions) {
        this.settings = settings;
        this.members = members;
        this.guard = guard;
        this.actions = actions;
        this.api = api;
        this.db = db;
        this.clock = clock;
        this.preferences = preferences;
        this.advanced = advanced;
        this.sanctions = sanctions;
    }

    public void edit(long chat, long user, JsonNode message) {
        advanced.edit(chat, user, message);
    }

    public void observe(long chat, long user, JsonNode message) {
        long messageId = message.path("message_id").asLong();
        long date = message.path("date").asLong();
        Instant now = clock.instant();
        if (messageId <= 0 || date <= 0 || date > now.getEpochSecond() + 5
                || date < now.getEpochSecond() - Math.max(settings.repeatSeconds(), settings.rateSeconds())
                || guard.trusted(chat, user)) {
            return;
        }
        boolean hasText = message.hasNonNull("text");
        String raw = message.path(hasText ? "text" : "caption").asText();
        var entities = message.path(hasText ? "entities" : "caption_entities");
        List<String> urls = SpamText.entityUrls(entities, raw);
        String text = SpamText.normalize(raw);
        String fingerprint = SpamText.fingerprint(text, urls.stream().map(SpamText::normalize).toList());
        Instant at = Instant.ofEpochSecond(date);
        if (!append(chat, user, messageId, fingerprint, at)) {
            return;
        }
        Counts counts = counts(chat, user, fingerprint, at);
        advanced.inspect(chat, user, messageId, raw, urls, at, counts.rate(), counts.repeated(), false, true);
        var denied = preferences.text(chat, Key.DENIED_HOSTS, String.join(",", settings.deniedHosts()));
        SpamText.LinkRisk risk = SpamText.risk(text, urls, new java.util.HashSet<>(java.util.Arrays.asList(denied.split(","))));
        boolean newcomer = members.recentJoin(chat, user, at.minusSeconds(settings.newcomerSeconds()), at);
        Evidence evidence = classify(settings, counts, risk, newcomer, text.codePointCount(0, text.length()),
                preferences.number(chat, Key.RATE_COUNT, settings.rateCount()));
        if (evidence != null && record(chat, user, messageId, fingerprint, evidence.reason())) {
            preferences.event(chat, "SPAM_FLAG", evidence.reason());
            int violations = violations(chat, user);
            if (violations >= settings.muteAfter() && guard.spamEnabled(chat) && guard.automatic(chat, user)) {
                var kind = evidence.severe() && violations >= settings.banAfter() && guard.spamBanEnabled(chat)
                        ? SPAM_BAN : SPAM_MUTE;
                actions.enqueue("spam:" + chat + ":" + messageId, chat, user, kind, null, evidence.reason());
            }
        }
    }

    record Counts(int rate, int repeated, int senders) {}
    record Evidence(String reason, boolean severe) {}

    static Evidence classify(SpamSettings settings, Counts counts, SpamText.LinkRisk risk,
                             boolean newcomer, int textLength) {
        return classify(settings, counts, risk, newcomer, textLength, settings.rateCount());
    }

    private static Evidence classify(SpamSettings settings, Counts counts, SpamText.LinkRisk risk,
                                     boolean newcomer, int textLength, int rateCount) {
        boolean lengthOrLink = textLength >= settings.minimumTextLength() || risk != SpamText.LinkRisk.NONE;
        boolean repeats = lengthOrLink && counts.repeated() >= settings.repeatCount();
        boolean coordinated = lengthOrLink && counts.senders() >= settings.crossUsers();
        boolean fast = counts.rate() >= rateCount;
        if (risk == SpamText.LinkRisk.DENIED && (repeats || coordinated || (fast && newcomer))) {
            return new Evidence("DENIED_LINK_WITH_CORROBORATION", true);
        }
        if (coordinated && (risk == SpamText.LinkRisk.SUSPICIOUS || (newcomer && (fast || repeats)))) {
            return new Evidence("COORDINATED_SPAM", risk == SpamText.LinkRisk.SUSPICIOUS);
        }
        if (repeats) {
            return new Evidence("REPEATED_MESSAGE", false);
        }
        if (risk == SpamText.LinkRisk.SUSPICIOUS && fast && newcomer) {
            return new Evidence("NEWCOMER_LINK_BURST", false);
        }
        return null;
    }

    private boolean append(long chat, long user, long message, String fingerprint, Instant at) {
        return db.sql("""
                insert into message_signals (chat_id,user_id,message_id,seen_at,fingerprint)
                values (:chat,:usr,:msg,:at,:hash) on conflict do nothing
                """).param("chat", chat).param("usr", user).param("msg", message)
                .param("hash", fingerprint).param("at", Timestamp.from(at)).update() == 1;
    }

    private Counts counts(long chat, long user, String fingerprint, Instant at) {
        var params = java.util.Map.of("chat", chat, "usr", user, "hash", fingerprint, "at", Timestamp.from(at),
                "rate", Timestamp.from(at.minusSeconds(settings.rateSeconds())),
                "repeat", Timestamp.from(at.minusSeconds(settings.repeatSeconds())));
        return db.sql("""
                select
                    (select count(*) from message_signals where chat_id=:chat and user_id=:usr
                        and seen_at between :rate and :at),
                    (select count(*) from message_signals where chat_id=:chat and user_id=:usr
                        and fingerprint=:hash and seen_at between :repeat and :at),
                    (select count(distinct user_id) from message_signals where chat_id=:chat
                        and fingerprint=:hash and seen_at between :repeat and :at)
                """).params(params).query((rs, row) -> new Counts(rs.getInt(1), rs.getInt(2), rs.getInt(3))).single();
    }

    private boolean record(long chat, long user, long message, String fingerprint, String reason) {
        Instant now = clock.instant();
        return db.sql("""
                insert into spam_violations (chat_id,user_id,message_id,fingerprint,reason,created_at,expires_at)
                select :chat,:usr,:msg,:hash,:reason,:now,:expires
                where not exists (select 1 from spam_violations where chat_id=:chat and user_id=:usr
                    and fingerprint=:hash and created_at > :cutoff)
                on conflict do nothing
                """).param("chat", chat).param("usr", user).param("msg", message).param("hash", fingerprint)
                .param("reason", reason).param("now", Timestamp.from(now))
                .param("expires", Timestamp.from(now.plusSeconds(settings.violationSeconds())))
                .param("cutoff", Timestamp.from(now.minusSeconds(settings.repeatSeconds()))).update() == 1;
    }

    private int violations(long chat, long user) {
        return db.sql("select count(*) from spam_violations where chat_id=:chat and user_id=:usr and expires_at > now()")
                .param("chat", chat).param("usr", user).query(Integer.class).single();
    }

    public boolean execute(Action action) {
        long chat = action.chat();
        long user = action.user();
        if (!guard.spamEnabled(chat) || (action.kind() == SPAM_BAN && !guard.spamBanEnabled(chat))
                || !guard.automatic(chat, user) || !guard.telegramAvailable()
                || action.createdAt().plusSeconds(settings.repeatSeconds()).isBefore(clock.instant())
                || !guard.canRestrict(chat)) {
            return false;
        }
        var member = api.member(chat, user);
        if (!member.present() || guard.protectedTarget(member)) {
            return false;
        }
        if (action.kind() == SPAM_BAN) {
            sanctions.apply(action.id(), chat, user, Sanctions.Kind.BAN, "SPAM", action.payload(), Instant.EPOCH,
                    () -> api.ban(chat, user, Instant.EPOCH));
            return true;
        }
        if (!"member".equals(member.status()) || !"supergroup".equals(api.call("getChat",
                java.util.Map.of("chat_id", chat)).path("type").asText())) {
            return false;
        }
        Instant until = clock.instant().plusSeconds(settings.muteSeconds()).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        sanctions.apply(action.id(), chat, user, Sanctions.Kind.TEMPORARY_RESTRICTION, "SPAM", action.payload(), until,
                () -> api.restrict(chat, user, false, until));
        return true;
    }
}
