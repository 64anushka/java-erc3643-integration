package bondpoc.events;

import bondpoc.chain.contracts.MockCashToken;
import bondpoc.chain.contracts.MockCashToken.ApprovalEventResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.web3j.protocol.core.methods.response.Log;

/**
 * Stores an Approval event once (unique transaction hash + log index). Every way of receiving events (WebSocket push,
 * polling, catch-up, backfill API) ends here, so receiving one twice is harmless.
 */
@Component
public class ApprovalStore {
    private static final Logger log = LoggerFactory.getLogger(ApprovalStore.class);

    private final ApprovalEventRepository repository;

    public ApprovalStore(ApprovalEventRepository repository) {
        this.repository = repository;
    }

    /** Decodes the log with the generated wrapper and stores it. @return true if it was new */
    public boolean store(Log eventLog) {
        return store(MockCashToken.getApprovalEventFromLog(eventLog));
    }

    /**
     * A log the node reports as removed (chain reorganisation) marks the stored event as removed.
     *
     * @return true if it was new
     */
    public boolean store(ApprovalEventResponse approval) {
        ApprovalEvent event = ApprovalEvent.of(approval);
        var stored = repository.findByTransactionHashAndLogIndex(event.getTransactionHash(), event.getLogIndex());
        if (stored.isPresent()) {
            if (event.isRemoved() && !stored.get().isRemoved()) {
                stored.get().markRemoved();
                repository.save(stored.get());
                log.warn("Approval {}#{} was removed by a chain reorganisation", event.getTransactionHash(), event.getLogIndex());
            }
            return false;
        }
        if (event.isRemoved()) {
            return false;
        }
        try {
            repository.save(event);
        } catch (DataIntegrityViolationException storedMeanwhile) {
            return false; // same event stored a moment ago by another path
        }
        log.info("Approval stored: token={} owner={} spender={} amount={} block={} tx={}", event.getContractAddress(),
                event.getOwnerAddress(), event.getSpenderAddress(), event.getAmount(), event.getBlockNumber(),
                event.getTransactionHash());
        return true;
    }
}
