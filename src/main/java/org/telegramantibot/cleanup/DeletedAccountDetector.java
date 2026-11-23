package org.telegramantibot.cleanup;

import org.springframework.stereotype.Component;

@Component
public class DeletedAccountDetector {
    public boolean confirmed(ParticipantProvider.Participant participant) {
        return participant.id() > 0 && participant.deletion() == ParticipantProvider.Deletion.DELETED;
    }
}
