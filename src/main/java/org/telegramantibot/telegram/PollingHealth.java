package org.telegramantibot.telegram;

import java.time.Clock;
import java.time.Instant;
import org.springframework.stereotype.Component;

@Component
public class PollingHealth {
    private final Clock clock;
    private Instant lastSuccess;
    private Instant outage;
    private Instant recoveredOutage;
    private boolean internalFailure;

    public PollingHealth(Clock clock) {
        this.clock = clock;
    }

    public synchronized boolean succeeded() {
        boolean first = lastSuccess == null;
        lastSuccess = clock.instant();
        if (outage != null && !outage.plusSeconds(60).isAfter(lastSuccess)) {
            recoveredOutage = outage;
        }
        outage = null;
        internalFailure = false;
        return first;
    }

    public synchronized void failed(boolean internal) {
        if (outage == null) {
            outage = clock.instant();
        }
        internalFailure = internal;
    }

    public synchronized boolean available() {
        return lastSuccess != null && outage == null && clock.instant().isBefore(lastSuccess.plusSeconds(45));
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(lastSuccess, outage, recoveredOutage, internalFailure);
    }

    public record Snapshot(Instant lastSuccess, Instant outage, Instant recoveredOutage, boolean internalFailure) {}
}
