package org.telegramantibot.admin;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.moderation.ModerationGuard;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

@Component
public class AdminMiniApp {
    private static final long MAX_AGE_SECONDS = 600;
    private final String url;
    private final long chat;
    private final OwnerAccess owner;
    private final ModerationGuard guard;
    private final Clock clock;
    private final ObjectMapper json;
    private final byte[] key;

    public AdminMiniApp(@Value("${mini-app.url}") String url, @Value("${mini-app.chat-id}") long chat,
                        OwnerAccess owner, ModerationGuard guard, TelegramSettings telegram, Clock clock, ObjectMapper json) {
        this.url = validateUrl(url.strip());
        this.chat = chat;
        this.owner = owner;
        this.guard = guard;
        this.clock = clock;
        this.json = json;
        this.key = this.url.isEmpty() || !telegram.online() ? null
                : hmac("WebAppData".getBytes(StandardCharsets.UTF_8), telegram.token());
    }

    private static String validateUrl(String value) {
        if (value.isEmpty()) return value;
        URI uri = URI.create(value);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || !"/miniapp/".equals(uri.getRawPath()) || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("MINI_APP_URL must be an HTTPS URL ending in /miniapp/");
        }
        return uri.toASCIIString();
    }

    boolean available() {
        return key != null && owner.ownerId() > 0 && guard.manages(chat);
    }

    String url() { return url; }

    long chat() { return chat; }

    long actor() { return owner.ownerId(); }

    String sessionTag(String initData) {
        return HexFormat.of().formatHex(hmac(key, "miniapp-session\n" + initData));
    }

    boolean authorizes(String initData) {
        if (!available() || initData == null || initData.length() > 7500) return false;
        try {
            var fields = new TreeMap<String, String>();
            for (String part : initData.split("&", -1)) {
                int separator = part.indexOf('=');
                if (separator <= 0) return false;
                String name = URLDecoder.decode(part.substring(0, separator), StandardCharsets.UTF_8);
                String value = URLDecoder.decode(part.substring(separator + 1), StandardCharsets.UTF_8);
                if (!name.matches("[a-z_]+") || value.contains("\n") || value.contains("\r")
                        || fields.putIfAbsent(name, value) != null) return false;
            }
            String hash = fields.remove("hash");
            if (hash == null || !hash.matches("[a-f0-9]{64}")) return false;
            String data = fields.entrySet().stream().map(entry -> entry.getKey() + "=" + entry.getValue())
                    .collect(Collectors.joining("\n"));
            if (!MessageDigest.isEqual(HexFormat.of().parseHex(hash), hmac(key, data))) return false;

            String date = fields.getOrDefault("auth_date", "");
            if (!date.matches("[0-9]{1,12}")) return false;
            long age = clock.instant().getEpochSecond() - Long.parseLong(date);
            if (age < -30 || age > MAX_AGE_SECONDS || fields.getOrDefault("query_id", "").isBlank()
                    || fields.containsKey("chat") || fields.containsKey("receiver") || fields.containsKey("chat_type")) return false;
            String user = fields.get("user");
            return user != null && !user.isBlank() && owner.isOwner(OwnerAccess.userId(json.readTree(user).path("id")));
        } catch (IllegalArgumentException | JacksonException invalidData) {
            return false;
        }
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", error);
        }
    }
}
