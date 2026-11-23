package org.telegramantibot.backup;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class BackupHealthTest {
    private static final Instant NOW = Instant.parse("2026-11-22T12:00:00Z");

    @Test
    void distinguishesVerifiedArchiveMissingSessionAndUnverifiedRestore() {
        var full = parse(60, 120, "VERIFIED", "VERIFIED", 1000, 100000000);
        assertThat(full.postgres()).isEqualTo("VERIFIED");
        assertThat(full.mtproto()).isEqualTo("VERIFIED");
        assertThat(full.restore()).isEqualTo("VERIFIED");
        var missing = parse(60, 120, "VERIFIED", "UNVERIFIED", 0, 100000000);
        assertThat(missing.mtproto()).isEqualTo("MISSING");
        assertThat(missing.restore()).isEqualTo("UNVERIFIED");
    }

    @Test
    void classifiesDarkStaleMissingDamagedAndLowDiskStates() {
        assertThat(parse(15000, 20000, "VERIFIED", "VERIFIED", 100, 10000000).postgres()).isEqualTo("UNKNOWN");
        assertThat(parse(5, 7200, "VERIFIED", "VERIFIED", 100, 100000000).postgres()).isEqualTo("STALE");
        assertThat(parse(5, 7200, "MISSING", "UNVERIFIED", 0, 100000000).postgres()).isEqualTo("MISSING");
        assertThat(parse(5, 7200, "DAMAGED", "VERIFIED", 0, 100000000).restore()).isEqualTo("UNVERIFIED");
        assertThat(parse(5, 60, "VERIFIED", "VERIFIED", 100, 10000000).postgres()).isEqualTo("LOW_DISK");
    }

    @Test
    void showsFailedAttemptSeparatelyFromTheLastValidArchiveAndRestore() {
        long time = NOW.getEpochSecond();
        var metadata = "2\t%d\t%d\t15\t27\t1000000000\tVERIFIED\tVERIFIED\tPOSTGRES_FAILED\t%d\t%d".formatted(
                time, time - 600, time - 60, time - 300);
        var result = BackupHealth.parse(metadata, NOW, 48);
        assertThat(result.backup()).isEqualTo("POSTGRES_FAILED");
        assertThat(result.postgres()).isEqualTo("VERIFIED");
        assertThat(result.attempted()).isEqualTo(NOW.minusSeconds(60));
        assertThat(result.restored()).isEqualTo(NOW.minusSeconds(300));
    }

    private BackupHealth.Snapshot parse(int reportAge, int backupAge, String status, String restore, long session, long free) {
        String metadata = String.join("\t", "1", Long.toString(NOW.minusSeconds(reportAge).getEpochSecond()),
                Long.toString(NOW.minusSeconds(backupAge).getEpochSecond()), "1000", Long.toString(session), Long.toString(free), status, restore);
        return BackupHealth.parse(metadata, NOW, 1);
    }
}
