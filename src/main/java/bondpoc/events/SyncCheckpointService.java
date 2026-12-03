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
        return lastProcessedBlock(APPROVAL_LISTENER);
    }

    public synchronized void advance(long block) {
        advance(APPROVAL_LISTENER, block);
    }

    /** The checkpoint of another scanner (e.g. the factory reconciliation), by its key. */
    public Optional<Long> lastProcessedBlock(String key) {
        return repository.findById(key).map(SyncCheckpoint::getLastProcessedBlock);
    }

    public synchronized void advance(String key, long block) {
        SyncCheckpoint checkpoint = repository.findById(key).orElse(null);
        if (checkpoint == null) {
            repository.save(new SyncCheckpoint(key, block));
        } else if (block > checkpoint.getLastProcessedBlock()) {
            checkpoint.moveTo(block);
            repository.save(checkpoint);
        }
    }
}
