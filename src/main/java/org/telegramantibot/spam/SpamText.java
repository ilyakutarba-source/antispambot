package org.telegramantibot.spam;

import java.net.IDN;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

final class SpamText {
    private static final Pattern URL = Pattern.compile("(?iu)(?:https?://|www\\.)[^\\s<>\\p{Cc}]+");
    private static final Pattern SEPARATORS = Pattern.compile("[\\p{Z}\\s]+");
    private static final Pattern FORMAT = Pattern.compile("\\p{Cf}+");

    enum LinkRisk { NONE, SUSPICIOUS, DENIED }

    static String normalize(String text) {
        return SEPARATORS.matcher(FORMAT.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC))
                .replaceAll("").toLowerCase(Locale.ROOT)).replaceAll(" ").strip();
    }

    static String fingerprint(String text, List<String> hiddenUrls) {
        try {
            String input = text + "\n" + String.join("\n", hiddenUrls);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    static List<String> entityUrls(JsonNode entities, String raw) {
        var urls = new ArrayList<String>();
        for (JsonNode entity : entities) {
            if ("text_link".equals(entity.path("type").asText())) {
                urls.add(entity.path("url").asText());
            } else if ("url".equals(entity.path("type").asText())) {
                int offset = entity.path("offset").asInt(-1);
                int length = entity.path("length").asInt(-1);
                if (offset >= 0 && offset <= raw.length() && length > 0 && length <= raw.length() - offset) {
                    urls.add(raw.substring(offset, offset + length));
                }
            }
        }
        return urls;
    }

    static LinkRisk risk(String text, List<String> entities, Set<String> deniedHosts) {
        var urls = new ArrayList<>(entities);
        URL.matcher(text).results().map(result -> result.group()).forEach(urls::add);
        LinkRisk risk = LinkRisk.NONE;
        for (String url : urls) {
            LinkRisk candidate = linkRisk(url, deniedHosts);
            if (candidate.ordinal() > risk.ordinal()) {
                risk = candidate;
            }
        }
        return risk;
    }

    private static LinkRisk linkRisk(String raw, Set<String> deniedHosts) {
        String url = raw.strip().replaceFirst("[.,;!?)}]+$", "");
        if (url.isEmpty()) {
            return LinkRisk.NONE;
        }
        try {
            URI uri = URI.create(url.contains("://") ? url : "https://" + url);
            String authority = uri.getRawAuthority();
            if (authority == null || !("http".equalsIgnoreCase(uri.getScheme())
                    || "https".equalsIgnoreCase(uri.getScheme()))) {
                return LinkRisk.NONE;
            }
            String host = authority.substring(authority.lastIndexOf('@') + 1);
            if (host.startsWith("[")) {
                return LinkRisk.SUSPICIOUS;
            }
            host = IDN.toASCII(host.replaceFirst(":\\d+$", "")).toLowerCase(Locale.ROOT)
                    .replaceFirst("[.]$", "");
            for (String denied : deniedHosts) {
                if (host.equals(denied) || host.endsWith("." + denied)) {
                    return LinkRisk.DENIED;
                }
            }
            return authority.contains("@") || host.matches("[0-9.]+") || host.contains("xn--")
                    ? LinkRisk.SUSPICIOUS : LinkRisk.NONE;
        } catch (IllegalArgumentException exception) {
            return LinkRisk.NONE;
        }
    }
}
