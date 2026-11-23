package org.telegramantibot.cleanup;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;
import org.telegramantibot.config.CleanupSettings;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.telegram.BotApi;
import tools.jackson.databind.ObjectMapper;

@Component
public class MtProtoParticipantProvider implements ParticipantProvider {
    private static final int MAX_OUTPUT = 256 * 1024;
    private final CleanupSettings settings;
    private final TelegramSettings telegram;
    private final BotApi api;
    private final ObjectMapper mapper;

    public MtProtoParticipantProvider(CleanupSettings settings, TelegramSettings telegram,
                                      BotApi api, ObjectMapper mapper) {
        this.settings = settings;
        this.telegram = telegram;
        this.api = api;
        this.mapper = mapper;
    }

    @Override
    public boolean configured() {
        return telegram.online() && settings.mtprotoEnabled() && settings.apiId() > 0
                && settings.apiHash().matches("[0-9a-fA-F]{32}") && !settings.sessionDir().isBlank();
    }

    @Override
    public Scan scan(long chat) {
        return query(chat, 0);
    }

    @Override
    public Scan confirm(long chat, long user) {
        return user > 0 ? query(chat, user) : Scan.unavailable(Status.UNAVAILABLE, "invalid_user");
    }

    private Scan query(long chat, long user) {
        if (!configured()) {
            return Scan.unavailable(Status.NOT_CONFIGURED, "mtproto_configuration_missing");
        }
        var group = api.call("getChat", Map.of("chat_id", chat));
        if (!"supergroup".equals(group.path("type").asText())) {
            return Scan.unavailable(Status.UNAVAILABLE, "supergroup_required");
        }
        String chatId = Long.toString(chat);
        String username = group.path("username").asText();
        String reference = username.matches("[A-Za-z0-9_]{4,32}") ? "@" + username : chatId;
        var command = new ProcessBuilder(settings.python(), "-I", settings.script(), chatId,
                reference, Integer.toString(settings.scanLimit()));
        if (user > 0) {
            command.command().add(Long.toString(user));
        }
        command.redirectError(ProcessBuilder.Redirect.DISCARD);
        var env = command.environment();
        var inherited = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        inherited.putAll(env);
        env.clear();
        for (String key : new String[]{"PATH", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "LANG"}) {
            if (inherited.containsKey(key)) {
                env.put(key, inherited.get(key));
            }
        }
        env.put("TELEGRAM_TOKEN", telegram.token());
        env.put("MTPROTO_API_ID", Integer.toString(settings.apiId()));
        env.put("MTPROTO_API_HASH", settings.apiHash());
        env.put("MTPROTO_SESSION_DIR", settings.sessionDir());

        Process process;
        try {
            process = command.start();
        } catch (IOException exception) {
            return Scan.unavailable(Status.UNAVAILABLE, "bridge_start_failed");
        }
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var output = executor.submit(() -> {
                try (var stream = process.getInputStream()) {
                    return stream.readNBytes(MAX_OUTPUT + 1);
                }
            });
            try {
                if (!process.waitFor(90, TimeUnit.SECONDS)) {
                    return Scan.unavailable(Status.UNAVAILABLE, "bridge_timeout");
                }
                byte[] bytes = output.get(2, TimeUnit.SECONDS);
                if (process.exitValue() != 0 || bytes.length > MAX_OUTPUT) {
                    return Scan.unavailable(Status.UNAVAILABLE, "bridge_invalid_result");
                }
                return parse(new String(bytes, StandardCharsets.UTF_8));
            } finally {
                process.destroyForcibly();
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return Scan.unavailable(Status.UNAVAILABLE, "bridge_interrupted");
        } catch (Exception exception) {
            return Scan.unavailable(Status.UNAVAILABLE, "bridge_invalid_result");
        }
    }

    Scan parse(String json) {
        var response = mapper.readTree(json);
        Status status = Status.valueOf(response.path("status").asText());
        int observed = response.path("observed").asInt();
        Integer total = response.hasNonNull("total") ? Math.max(0, response.path("total").asInt()) : null;
        var candidates = new ArrayList<Participant>();
        for (var candidate : response.path("candidates")) {
            long id = candidate.path("id").asLong();
            if (id > 0) {
                candidates.add(new Participant(id, Deletion.valueOf(candidate.path("status").asText())));
            }
        }
        String detail = response.path("detail").asText();
        return new Scan(status, Math.max(0, observed), total, List.copyOf(candidates),
                detail.matches("[a-z_]{1,64}") ? detail : "unspecified", response.path("retry_after").asLong());
    }
}
