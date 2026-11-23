package org.telegramantibot.telegram;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.storage.PgLease;
import tools.jackson.databind.ObjectMapper;

class HttpBotApiTest {
    @Test
    void retriesHonorTelegramRetryAfterAndSanitizeResponse() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] response = """
                {"ok":false,"error_code":429,"description":"private marker","parameters":{"retry_after":38}}
                """.getBytes(StandardCharsets.UTF_8);
        server.createContext("/bot9:test-token/getMe", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(429, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            var api = new HttpBotApi(new ObjectMapper(), new TelegramSettings(true, "9:test-token", Set.of()),
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"));
            assertThatThrownBy(() -> api.call("getMe", Map.of()))
                    .isInstanceOfSatisfying(TelegramException.class, failure -> {
                        assertThat(failure.getMessage()).doesNotContain("private marker", "test-token");
                        assertThat(failure.delaySeconds(0)).isEqualTo(38);
                        assertThat(failure.retryable()).isTrue();
                    });
        } finally {
            server.stop(0);
        }
    }

    @Test
    void missingTokenPreventsPollingAndCalls() {
        var settings = new TelegramSettings(true, "", Set.of(-100L));
        var unstubbedBot = mock(BotApi.class);
        var updates = mock(UpdateHandler.class);
        var lease = mock(PgLease.class);
        var clock = Clock.systemUTC();
        new PollingWorker(settings, unstubbedBot, updates, lease, clock, new PollingHealth(clock)).tick();
        verifyNoInteractions(unstubbedBot, updates, lease);
        assertThatThrownBy(() -> new HttpBotApi(new ObjectMapper(), settings).call("getMe", Map.of()))
                .isInstanceOf(TelegramException.class);
    }
}
