package bondpoc.events;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** The last block a listener fully processed (table sync_checkpoint, one row per listener key). */
@Entity
@Table(name = "sync_checkpoint")
public class SyncCheckpoint {
    @Id
    private String syncKey;
    private Long lastProcessedBlock;
    private Instant updatedAt;

    protected SyncCheckpoint() {}

    SyncCheckpoint(String syncKey, long lastProcessedBlock) {
        this.syncKey = syncKey;
        this.lastProcessedBlock = lastProcessedBlock;
        this.updatedAt = Instant.now();
    }

    long getLastProcessedBlock() {
        return lastProcessedBlock;
    }

    void moveTo(long block) {
        this.lastProcessedBlock = block;
        this.updatedAt = Instant.now();
    }
}
