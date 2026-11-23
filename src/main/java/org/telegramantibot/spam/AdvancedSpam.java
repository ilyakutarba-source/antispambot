package org.telegramantibot.spam;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.telegramantibot.admin.AdminPreferences;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.config.SpamSettings;
import org.telegramantibot.moderation.AdvancedProtection;
import org.telegramantibot.moderation.ModerationGuard;
import org.telegramantibot.moderation.Sanctions;
import org.telegramantibot.spam.PolicyRules.Reaction;
import org.telegramantibot.storage.ActionStore;
import org.telegramantibot.storage.ActionStore.Action;
import org.telegramantibot.telegram.BotApi;
import tools.jackson.databind.JsonNode;

@Service
public class AdvancedSpam {
    private final JdbcClient db;
    private final AdminPreferences preferences;
    private final AdvancedProtection protection;
    private final ModerationGuard guard;
    private final PolicyRules rules;
    private final ActionStore actions;
    private final Sanctions sanctions;
    private final SpamSettings settings;
    private final BotApi api;
    private final Clock clock;

    public AdvancedSpam(JdbcClient db, AdminPreferences preferences, AdvancedProtection protection, ModerationGuard guard,
                        PolicyRules rules, ActionStore actions, Sanctions sanctions, SpamSettings settings, BotApi api, Clock clock) {
        this.db = db;
        this.preferences = preferences;
        this.protection = protection;
        this.guard = guard;
        this.rules = rules;
        this.actions = actions;
        this.sanctions = sanctions;
        this.settings = settings;
        this.api = api;
        this.clock = clock;
    }

    public void edit(long chat, long user, JsonNode message) {
        if (!preferences.flag(chat, Key.EDITED_MESSAGES, false) || guard.trusted(chat, user)) return;
        long date = message.path("edit_date").asLong();
        long published = message.path("date").asLong();
        long now = clock.instant().getEpochSecond();
        if (published <= 0 || date < published || date < now - 120 || date > now + 5) return;
        boolean text = message.hasNonNull("text");
        String raw = message.path(text ? "text" : "caption").asText();
        inspect(chat, user, message.path("message_id").asLong(), raw,
                SpamText.entityUrls(message.path(text ? "entities" : "caption_entities"), raw), Instant.ofEpochSecond(date),
                0, 0, true, published > now - 47 * 3600);
    }

    void inspect(long chat, long user, long message, String raw, List<String> urls, Instant at,
                 int rate, int repeats, boolean edited, boolean recentMessage) {
        if (message <= 0 || !guard.manages(chat)) return;
        boolean links = preferences.flag(chat, Key.LINKS, false);
        boolean blacklist = preferences.flag(chat, Key.BLACKLIST, false);
        boolean probation = protection.probation(chat, user, at);
        boolean raid = protection.raidActive(chat) && protection.recent(chat, user, at);
        if (!links && !blacklist && !probation && !raid && !edited && !preferences.flag(chat, Key.EDITED_MESSAGES, false)) return;
        String fingerprint = SpamText.fingerprint(SpamText.normalize(raw), urls.stream().distinct().sorted().toList());
        var args = Map.of("chat", chat, "msg", message, "hash", fingerprint, "at", Timestamp.from(at));
        if (db.sql("""
                insert into content_revision(chat_id,message_id,revision_at,fingerprint) values (:chat,:msg,:at,:hash)
                on conflict(chat_id,message_id) do update set revision_at=excluded.revision_at,fingerprint=excluded.fingerprint
                where content_revision.revision_at <= excluded.revision_at
                """).params(args).update() == 0) return;
        if (db.sql("insert into content_inspection (chat_id,message_id,fingerprint) values (:chat,:msg,:hash) on conflict do nothing")
                .params(args).update() == 0) return;
        var denied = legacyDenied(chat);
        var result = rules.inspect(chat, raw, urls, false, denied,
                raid || (probation && preferences.flag(chat, Key.PROBATION_LINKS, true)) || edited);
        var match = result.matches().stream().max(Comparator.comparing(PolicyRules.Rule::reaction)).orElse(null);
        int limitedRate = preferences.number(chat, Key.PROBATION_RATE, 4);
        boolean promoted = result.promotion() && (result.suspicious() || repeats >= 2);
        boolean newcomerSpam = (probation || raid) && !edited && (promoted || result.suspicious())
                && (rate >= (raid ? Math.max(2, limitedRate - 1) : limitedRate) || repeats >= 2);
        if (match == null && !result.denied() && !promoted && !newcomerSpam) return;
        String reason = match != null ? "Правило #" + match.id() : result.denied() ? "Запрещённый домен"
                : newcomerSpam ? "Серия ссылок новичка" : "Рекламный сигнал со ссылкой";
        preferences.event(chat, edited ? "EDITED_FLAG" : "POLICY_FLAG", reason);
        if (newcomerSpam) protection.observe(chat, user, AdvancedProtection.Signal.NEWCOMER_SPAM, at);
        if (match != null && match.reaction() == Reaction.ESCALATE_FOR_REVIEW) {
            preferences.event(chat, "POLICY_REVIEW_PENDING", reason);
        }
        if (match == null && !result.denied() && !newcomerSpam) return;
        Reaction reaction = match == null ? (result.denied() ? Reaction.DELETE_MESSAGE : Reaction.WARNING) : match.reaction();
        if (reaction.ordinal() < Reaction.WARNING.ordinal() || !recentMessage || !protection.applies(chat, user)) return;
        actions.enqueue("policy:" + chat + ":" + message, chat, user, ActionStore.Kind.POLICY_ACTION, null,
                message + ":" + fingerprint + ":" + reaction + ":" + (match == null ? 0 : match.id()) + ":"
                        + (match == null ? legacyPolicy(denied) : ruleVersion(match)) + ":" + edited);
    }

    public boolean execute(Action action) {
        long chat = action.chat();
        long user = action.user();
        if (!protection.applies(chat, user) || !guard.telegramAvailable() || action.createdAt().plusSeconds(120).isBefore(clock.instant())) return false;
        String[] parts = action.payload().split(":", -1);
        long message = Long.parseLong(parts[0]);
        Reaction reaction = Reaction.valueOf(parts[2]);
        long rule = Long.parseLong(parts[3]);
        boolean edited = Boolean.parseBoolean(parts[5]);
        if (edited && !preferences.flag(chat, Key.EDITED_MESSAGES, false)) return false;
        if (rule > 0) {
            var live = rules.find(chat, rule).filter(PolicyRules.Rule::enabled).orElse(null);
            if (live == null || live.reaction() != reaction || !ruleVersion(live).equals(parts[4])
                    || (!preferences.flag(chat, Key.BLACKLIST, false) && !preferences.flag(chat, Key.LINKS, false))) return false;
        } else {
            Instant at = clock.instant();
            boolean probation = protection.probation(chat, user, at);
            boolean raid = protection.raidActive(chat) && protection.recent(chat, user, at);
            if (reaction == Reaction.WARNING ? !probation && !raid
                    : (!preferences.flag(chat, Key.LINKS, false) && !edited && !raid && !probation)
                    || !legacyPolicy(legacyDenied(chat)).equals(parts[4])) return false;
        }
        boolean latest = db.sql("select exists(select 1 from content_revision where chat_id=:chat and message_id=:msg and fingerprint=:hash)")
                .param("chat", chat).param("msg", message).param("hash", parts[1]).query(Boolean.class).single();
        if (!latest) return false;
        var target = api.member(chat, user);
        if (!target.present() || guard.protectedTarget(target)) return false;
        String reason = rule > 0 ? "Правило #" + rule : reaction == Reaction.WARNING ? "Серия ссылок новичка" : "Запрещённый домен";
        return switch (reaction) {
            case DELETE_MESSAGE -> {
                if (!guard.canDelete(chat)) yield false;
                yield "APPLIED".equals(sanctions.delete(action.id(), chat, user, message, edited ? "EDITED" : "POLICY", reason));
            }
            case WARNING -> {
                api.send(chat, "Сообщение нарушает правило группы.", Map.of("reply_parameters", Map.of("message_id", message)));
                preferences.event(chat, "POLICY_WARNING", reason);
                yield true;
            }
            case TEMPORARY_RESTRICTION -> {
                if (!guard.canRestrict(chat) || !"member".equals(target.status())
                        || !"supergroup".equals(api.call("getChat", Map.of("chat_id", chat)).path("type").asText())) yield false;
                Instant until = clock.instant().plusSeconds(settings.muteSeconds()).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
                sanctions.apply(action.id(), chat, user, Sanctions.Kind.TEMPORARY_RESTRICTION, "POLICY", reason, until,
                        () -> api.restrict(chat, user, false, until));
                yield true;
            }
            default -> false;
        };
    }

    private Set<String> legacyDenied(long chat) {
        return Set.copyOf(Arrays.asList(preferences.text(chat, Key.DENIED_HOSTS, String.join(",", settings.deniedHosts())).split(",")));
    }

    private static String legacyPolicy(Set<String> rules) {
        return SpamText.fingerprint("legacy", rules.stream().sorted().toList());
    }

    private static String ruleVersion(PolicyRules.Rule rule) {
        return SpamText.fingerprint(rule.kind() + ":" + rule.reaction(), List.of(rule.value()));
    }
}
