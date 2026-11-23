package org.telegramantibot.admin;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.telegramantibot.storage.ActionStore.Action;
import org.telegramantibot.storage.ActionStore.Kind;
import tools.jackson.databind.ObjectMapper;

class OwnerAccessTest {
    @Test
    void absentOrInvalidOwnerHasNoAdministrativeAuthority() {
        for (String id : new String[]{"", "0", "-100123", "@owner", "9007199254740991", "12.0"}) {
            assertThat(new OwnerAccess(id).permits(action(42, 42))).isFalse();
        }
    }

    @Test
    void permitsExactNumericOwnerInOwnPrivateQueueOnly() {
        var owner = new OwnerAccess("53600000000");
        assertThat(owner.permits(action(53600000000L, 53600000000L))).isTrue();
        assertThat(owner.permits(action(-100123, 53600000000L))).isFalse();
        assertThat(owner.permits(action(53600000000L, 42))).isFalse();
        var message = new ObjectMapper().readTree("""
                {"from":{"id":53600000000,"is_bot":false},"chat":{"type":"private","id":53600000000}}
                """);
        assertThat(OwnerAccess.privateSender(message)).isEqualTo(53600000000L);
    }

    private static Action action(long chat, long user) {
        return new Action(1, chat, user, Kind.OWNER_COMMAND, null, "/status", 0, Instant.now());
    }
}
