package bondpoc.events;

import java.util.Optional;
import org.springframework.stereotype.Service;

/** Remembers the last fully processed block of the approval listener. It only ever moves forward. */
@Service
public class SyncCheckpointService {
    static final String APPROVAL_LISTENER = "approval-listener";

    private final SyncCheckpointRepository repository;

    public SyncCheckpointService(SyncCheckpointRepository repository) {
        this.repository = repository;
    }

    public Optional<Long> lastProcessedBlock() {
        return repository.findById(APPROVAL_LISTENER).map(SyncCheckpoint::getLastProcessedBlock);
    }

    public synchronized void advance(long block) {
        SyncCheckpoint checkpoint = repository.findById(APPROVAL_LISTENER).orElse(null);
        if (checkpoint == null) {
            repository.save(new SyncCheckpoint(APPROVAL_LISTENER, block));
        } else if (block > checkpoint.getLastProcessedBlock()) {
            checkpoint.moveTo(block);
            repository.save(checkpoint);
        }
    }
}
