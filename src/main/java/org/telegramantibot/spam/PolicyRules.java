package org.telegramantibot.spam;

import java.net.IDN;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.telegramantibot.admin.AdminPreferences;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.admin.OwnerAccess;
import org.telegramantibot.moderation.ModerationGuard;

@Service
public class PolicyRules {
    public enum Kind { WORD, PHRASE, DOMAIN, SUBDOMAINS, PHRASE_LINK, ALLOW_DOMAIN }
    public enum Reaction { LOG_ONLY, ESCALATE_FOR_REVIEW, WARNING, DELETE_MESSAGE, TEMPORARY_RESTRICTION }
    public record Rule(long id, Kind kind, String value, Reaction reaction, boolean enabled) {}
    public record Draft(Kind kind, String value, Reaction reaction) {}
    public record Result(List<Rule> matches, boolean links, boolean denied, boolean suspicious, boolean promotion) {}
    private record Host(String domain, boolean suspicious) {}

    private static final Pattern URL = Pattern.compile("(?iu)(?:https?://|hxxps?://|www\\.)[^\\s<>\\p{Cc}]{1,2048}");
    private static final Pattern ADVERTISING = Pattern.compile("(?iu)(?<![\\p{L}\\p{N}])(?:заработок|гарантированный доход|промокод|casino|airdrop|казино)(?![\\p{L}\\p{N}])");
    private static final Set<String> SHORTENERS = Set.of("bit.ly", "tinyurl.com", "t.co", "ow.ly", "clck.ru", "is.gd", "cutt.ly");
    private final JdbcClient db;
    private final AdminPreferences preferences;
    private final OwnerAccess owner;
    private final ModerationGuard guard;

    public PolicyRules(JdbcClient db, AdminPreferences preferences, OwnerAccess owner, ModerationGuard guard) {
        this.db = db;
        this.preferences = preferences;
        this.owner = owner;
        this.guard = guard;
    }

    public List<Rule> list(long chat, int page) {
        return list(chat, page, "all");
    }

    public List<Rule> list(long chat, int page, String filter) {
        return db.sql("""
                select id,kind,value,reaction,enabled from protection_rule where chat_id=:chat and enabled and
                    (:filter='all' or (:filter='allow' and kind='ALLOW_DOMAIN')
                    or (:filter='deny' and kind in ('DOMAIN','SUBDOMAINS'))
                    or (:filter='phrases' and kind in ('PHRASE','WORD','PHRASE_LINK')))
                order by id desc limit 6 offset :offset
                """).param("chat", chat).param("filter", filter).param("offset", Math.max(0, page) * 5).query(PolicyRules::map).list();
    }

    public java.util.Optional<Rule> find(long chat, long id) {
        return db.sql("select id,kind,value,reaction,enabled from protection_rule where chat_id=:chat and id=:id")
                .param("chat", chat).param("id", id).query(PolicyRules::map).optional();
    }

    @Transactional
    public long save(long chat, long actor, long id, Draft draft) {
        if (!owner.isOwner(actor) || !guard.manages(chat)) return 0;
        db.sql("select pg_advisory_xact_lock(7, hashint8(:chat))").param("chat", chat).query((r, n) -> 0).single();
        if (id > 0) {
            return db.sql("""
                    update protection_rule set kind=:kind,value=:value,reaction=:reaction,actor_id=:actor,changed_at=now()
                    where chat_id=:chat and id=:id and enabled and not exists
                    (select 1 from protection_rule r where r.chat_id=:chat and r.id<>:id and r.kind=:kind and r.value=:value)
                    returning id
                    """).param("id", id).param("chat", chat).param("actor", actor).param("kind", draft.kind().name())
                    .param("value", draft.value()).param("reaction", draft.reaction().name()).query(Long.class).optional().orElse(0L);
        }
        return db.sql("""
                insert into protection_rule(chat_id,kind,value,reaction,actor_id)
                select :chat,:kind,:value,:reaction,:actor where (select count(*) from protection_rule where chat_id=:chat and enabled)<100
                on conflict(chat_id,kind,value) do update set enabled=true,reaction=excluded.reaction,actor_id=excluded.actor_id,changed_at=now()
                where not protection_rule.enabled returning id
                """).param("chat", chat).param("actor", actor).param("kind", draft.kind().name())
                .param("value", draft.value()).param("reaction", draft.reaction().name()).query(Long.class).optional().orElse(0L);
    }

    public boolean remove(long chat, long actor, long id) {
        if (!owner.isOwner(actor) || !guard.manages(chat)) return false;
        return db.sql("update protection_rule set enabled=false,actor_id=:actor,changed_at=now() where chat_id=:chat and id=:id and enabled")
                .param("chat", chat).param("id", id).param("actor", actor).update() == 1;
    }

    public static Draft parse(String input) {
        String[] parts = input.strip().split("\\s+", 3);
        if (parts.length != 3) throw new IllegalArgumentException("Укажите тип, действие и значение.");
        Kind kind;
        Reaction reaction;
        try {
            kind = Kind.valueOf(parts[0].toUpperCase(Locale.ROOT));
            reaction = Reaction.valueOf(parts[1].toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Тип или действие неизвестны. Произвольные регулярные выражения отключены.");
        }
        String value = SpamText.normalize(parts[2]);
        if (kind == Kind.DOMAIN || kind == Kind.SUBDOMAINS || kind == Kind.ALLOW_DOMAIN) {
            if (kind == Kind.SUBDOMAINS && value.startsWith("*.")) value = value.substring(2);
            value = domain(value);
            if (value.isEmpty()) throw new IllegalArgumentException("Введите домен без пути, схемы и параметров.");
        } else if (value.isBlank() || value.length() > 120 || !value.matches("[\\p{L}\\p{M}\\p{N} .,!?'’_–-]+")
                || !value.matches(".*[\\p{L}\\p{N}].*") || (kind == Kind.WORD && !value.matches("[\\p{L}\\p{M}\\p{N}_]+"))) {
            throw new IllegalArgumentException("Слово или фраза должны содержать буквы или цифры и занимать до 120 символов.");
        }
        return new Draft(kind, value, kind == Kind.ALLOW_DOMAIN ? Reaction.LOG_ONLY : reaction);
    }

    public Result inspect(long chat, String raw, List<String> entities, boolean preview, Set<String> legacyDenied) {
        return inspect(chat, raw, entities, preview, legacyDenied, false);
    }

    Result inspect(long chat, String raw, List<String> entities, boolean preview, Set<String> legacyDenied, boolean strictLinks) {
        boolean useLinks = preview || strictLinks || preferences.flag(chat, Key.LINKS, false);
        boolean useBlacklist = preview || preferences.flag(chat, Key.BLACKLIST, false);
        var rules = db.sql("select id,kind,value,reaction,enabled from protection_rule where chat_id=:chat and enabled order by id")
                .param("chat", chat).query(PolicyRules::map).list();
        return evaluate(raw, entities, rules, legacyDenied, useLinks, useBlacklist);
    }

    static Result evaluate(String raw, List<String> entities, List<Rule> rules, Set<String> legacyDenied,
                           boolean useLinks, boolean useBlacklist) {
        String text = SpamText.normalize(raw);
        var urls = new LinkedHashSet<>(entities);
        String unfolded = text.replace("[.]", ".").replace("(.)", ".");
        URL.matcher(unfolded).results().limit(50).forEach(result -> urls.add(result.group()));
        var hosts = urls.stream().limit(80).map(PolicyRules::host).filter(java.util.Objects::nonNull).distinct().toList();
        var untrusted = hosts.stream().filter(h -> rules.stream().noneMatch(r -> r.kind() == Kind.ALLOW_DOMAIN
                && boundary(h.domain(), r.value()))).toList();
        var matches = new ArrayList<Rule>();
        for (Rule rule : rules) {
            boolean matched = switch (rule.kind()) {
                case ALLOW_DOMAIN -> false;
                case DOMAIN -> (useLinks || useBlacklist) && untrusted.stream().anyMatch(h -> h.domain().equals(rule.value()));
                case SUBDOMAINS -> (useLinks || useBlacklist) && untrusted.stream().anyMatch(h -> h.domain().endsWith("." + rule.value()));
                case WORD, PHRASE -> useBlacklist && phrase(text, rule.value());
                case PHRASE_LINK -> useBlacklist && !untrusted.isEmpty() && phrase(text, rule.value());
            };
            if (matched) matches.add(rule);
        }
        boolean denied = useLinks && untrusted.stream().anyMatch(h -> legacyDenied.stream().anyMatch(d -> boundary(h.domain(), d)));
        return new Result(List.copyOf(matches), useLinks && !untrusted.isEmpty(), denied,
                useLinks && untrusted.stream().anyMatch(h -> h.suspicious() || SHORTENERS.contains(h.domain())),
                useLinks && !untrusted.isEmpty() && ADVERTISING.matcher(text).find());
    }

    private static boolean phrase(String text, String value) {
        return Pattern.compile("(?<![\\p{L}\\p{M}\\p{N}_])" + Pattern.quote(value) + "(?![\\p{L}\\p{M}\\p{N}_])")
                .matcher(text).find();
    }

    private static Host host(String raw) {
        String value = raw.strip().replaceFirst("[.,;!?)}]+$", "");
        if (value.isEmpty() || value.length() > 2048) return null;
        try {
            URI uri = URI.create(value.contains("://") ? value : "https://" + value);
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            String authority = uri.getRawAuthority();
            if (authority == null || !Set.of("http", "https", "hxxp", "hxxps").contains(scheme)) return null;
            String hostname = authority.substring(authority.lastIndexOf('@') + 1);
            if (hostname.startsWith("[")) return new Host("", true);
            String normalized = domain(hostname.replaceFirst(":\\d+$", ""));
            boolean suspicious = normalized.isEmpty() || normalized.matches("[0-9.]+") || normalized.contains("xn--")
                    || authority.contains("@") || scheme.startsWith("hxxp");
            return new Host(normalized, suspicious);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static boolean boundary(String host, String domain) {
        return !domain.isBlank() && (host.equals(domain) || host.endsWith("." + domain));
    }

    static String domain(String value) {
        try {
            String ascii = IDN.toASCII(value, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT).replaceFirst("[.]$", "");
            return ascii.length() <= 253 && ascii.matches("[a-z0-9-]+(?:\\.[a-z0-9-]+)+") ? ascii : "";
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }

    private static Rule map(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Rule(rs.getLong(1), Kind.valueOf(rs.getString(2)), rs.getString(3), Reaction.valueOf(rs.getString(4)), rs.getBoolean(5));
    }
}
