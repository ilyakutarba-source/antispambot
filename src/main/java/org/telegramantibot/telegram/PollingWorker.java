package org.telegramantibot.telegram;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.storage.PgLease;
import tools.jackson.databind.JsonNode;

@Component
@ConditionalOnProperty(name = "workers.enabled", matchIfMissing = true)
public class PollingWorker {
    private static final Logger LOG = LoggerFactory.getLogger(PollingWorker.class);
    private final TelegramSettings settings;
    private final BotApi api;
    private final UpdateHandler updates;
    private final PgLease lease;
    private final Clock clock;
    private final PollingHealth health;
    private Long offset;
    private Instant lastUpdate = Instant.EPOCH;
    private Instant retryAt = Instant.EPOCH;
    private int failures;
    private boolean connected;

    public PollingWorker(TelegramSettings settings, BotApi api, UpdateHandler updates, PgLease lease, Clock clock,
                         PollingHealth health) {
        this.settings = settings;
        this.api = api;
        this.updates = updates;
        this.lease = lease;
        this.clock = clock;
        this.health = health;
    }

    @Scheduled(fixedDelay = 500)
    public void tick() {
        if (settings.online() && !settings.chatIds().isEmpty() && !clock.instant().isBefore(retryAt)) {
            lease.run(1, 0, this::poll);
        }
    }

    private void poll() {
        var body = new LinkedHashMap<String, Object>();
        body.put("timeout", 25);
        body.put("allowed_updates", List.of("chat_member", "chat_join_request", "message", "edited_message", "callback_query"));
        // Telegram may choose a different update_id range after a week without updates.
        if (offset != null && lastUpdate.plusSeconds(6 * 86400L).isAfter(clock.instant())) {
            body.put("offset", offset);
        } else {
            offset = null;
        }
        try {
            var batch = new ArrayList<JsonNode>();
            JsonNode result = api.call("getUpdates", body);
            if (!result.isArray()) {
                throw new TelegramException("getUpdates", 0, 0);
            }
            result.forEach(batch::add);
            batch.sort(Comparator.comparingLong(value -> value.path("update_id").asLong(-1)));
            for (JsonNode update : batch) {
                updates.accept(update);
                long id = update.path("update_id").asLong(-1);
                if (id >= 0) {
                    offset = id + 1;
                    lastUpdate = clock.instant();
                }
            }
            health.succeeded();
            if (!connected) {
                LOG.info("Telegram polling received a successful response");
                connected = true;
            }
            failures = 0;
        } catch (TelegramException exception) {
            long delay = exception.delaySeconds(++failures);
            pause(delay, false);
            LOG.warn("Telegram polling paused for {} seconds ({})", delay, exception.getMessage());
        } catch (RuntimeException exception) {
            long delay = 1L << Math.min(++failures, 8);
            pause(delay, true);
            LOG.error("Telegram polling paused after an update processing error ({})", exception.getClass().getSimpleName());
        }
    }

    private void pause(long seconds, boolean internal) {
        connected = false;
        health.failed(internal);
        retryAt = clock.instant().plusSeconds(seconds).plusMillis(ThreadLocalRandom.current().nextLong(250, 1251));
    }
}
