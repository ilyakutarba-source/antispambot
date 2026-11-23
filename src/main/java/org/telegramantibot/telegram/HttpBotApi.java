package org.telegramantibot.telegram;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.admin.AdminPreferences;
import tools.jackson.databind.ObjectMapper;

@Component
public class HttpBotApi implements BotApi {
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper mapper;
    private final URI base;
    private final AtomicLong callsBlockedUntil = new AtomicLong();
    private final AdminPreferences audit;

    @org.springframework.beans.factory.annotation.Autowired
    public HttpBotApi(ObjectMapper mapper, TelegramSettings settings, AdminPreferences audit) {
        this(mapper, settings, URI.create("https://api.telegram.org/"), audit);
    }

    HttpBotApi(ObjectMapper mapper, TelegramSettings settings) {
        this(mapper, settings, URI.create("https://api.telegram.org/"), null);
    }

    HttpBotApi(ObjectMapper mapper, TelegramSettings settings, URI origin) {
        this(mapper, settings, origin, null);
    }

    private HttpBotApi(ObjectMapper mapper, TelegramSettings settings, URI origin, AdminPreferences audit) {
        this.mapper = mapper;
        this.audit = audit;
        if (settings.online() && !settings.token().matches("[0-9]+:[A-Za-z0-9_-]+")) {
            throw new IllegalArgumentException("TELEGRAM_TOKEN has an invalid format");
        }
        base = settings.online() ? origin.resolve("/bot" + settings.token() + "/") : null;
    }

    @Override
    public tools.jackson.databind.JsonNode call(String method, Map<String, ?> body) {
        if (base == null) {
            throw new TelegramException(method, 503, 0);
        }
        boolean polling = "getUpdates".equals(method);
        long wait = callsBlockedUntil.get() - System.currentTimeMillis();
        if (!polling && wait > 0) {
            throw new TelegramException(method, 429, (wait + 999) / 1000);
        }
        try {
            var request = HttpRequest.newBuilder(base.resolve(method))
                    .timeout(Duration.ofSeconds(polling ? 35 : 8))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            var envelope = mapper.readTree(response.body());
            if (response.statusCode() == 200 && envelope.path("ok").asBoolean() && envelope.has("result")) {
                return envelope.path("result");
            }
            int code = envelope.path("error_code").asInt(response.statusCode());
            long retryAfter = envelope.path("parameters").path("retry_after").asLong();
            if (!polling && code == 429) {
                long delay = Math.clamp(retryAfter, 1, 366L * 86400);
                callsBlockedUntil.accumulateAndGet(System.currentTimeMillis() + delay * 1000, Math::max);
            }
            String reason = TelegramException.knownReason(envelope.path("description").asText());
            if (!"MESSAGE_NOT_MODIFIED".equals(reason)) record(method, code, body);
            throw new TelegramException(method, code, retryAfter, reason);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new TelegramException(method, 0, 0);
        } catch (IOException | tools.jackson.core.JacksonException exception) {
            record(method, 0, body);
            throw new TelegramException(method, 0, 0);
        }
    }

    private void record(String method, int code, Map<String, ?> body) {
        if (audit == null || !method.matches("[A-Za-z]{1,40}")) return;
        long chat = body.get("chat_id") instanceof Number number ? Math.min(0, number.longValue()) : 0;
        try {
            audit.event(chat, "API_ERROR", method + " · " + code);
        } catch (org.springframework.dao.DataAccessException ignored) {
            // Preserve the Telegram error if the local audit backend is unavailable.
        }
    }
}
