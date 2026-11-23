package org.telegramantibot.cleanup;

import java.util.List;

public interface ParticipantProvider {
    enum Status { OK, NOT_CONFIGURED, UNAVAILABLE, RATE_LIMITED }
    enum Deletion { DELETED, ACTIVE, UNKNOWN }

    record Participant(long id, Deletion deletion) {}
    record Scan(Status status, int observed, Integer reportedTotal, List<Participant> candidates,
                String detail, long retryAfterSeconds) {
        static Scan unavailable(Status status, String reason) {
            return new Scan(status, 0, null, List.of(), reason, 0);
        }
    }

    boolean configured();
    Scan scan(long chat);
    Scan confirm(long chat, long user);
}
