package bondpoc.events;

import bondpoc.chain.contracts.MockCashToken;
import bondpoc.config.ApprovalListenerProperties;
import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.web3j.abi.EventEncoder;
import org.web3j.protocol.core.DefaultBlockParameter;
import org.web3j.protocol.core.methods.request.EthFilter;
import org.web3j.protocol.core.methods.response.Log;

/**
 * Pages through eth_getLogs in batches of app.approval-listener.batch-size blocks and stores the Approval events.
 * Shared by the startup sync, polling, the WebSocket gap-fill after a (re)connect, newly watched contracts and the
 * backfill API, so a backlog is handled the same way however it is discovered.
 */
@Component
public class ApprovalCatchUp {
    private static final Logger log = LoggerFactory.getLogger(ApprovalCatchUp.class);
    static final String APPROVAL_TOPIC = EventEncoder.encode(MockCashToken.APPROVAL_EVENT);

    /** @param found approval logs returned by the node; @param stored those that were new */
    public record Result(int found, int stored) {}

    private final ApprovalListenerProperties properties;
    private final RpcLogFetcher fetcher;
    private final ApprovalStore store;
    private final SyncCheckpointService checkpoints;

    public ApprovalCatchUp(ApprovalListenerProperties properties, RpcLogFetcher fetcher, ApprovalStore store,
                           SyncCheckpointService checkpoints) {
        this.properties = properties;
        this.fetcher = fetcher;
        this.store = store;
        this.checkpoints = checkpoints;
    }

    /**
     * From the block after the checkpoint (or {@code fallbackStart} if there is none yet) up to the chain head, moving
     * the checkpoint forward after every batch. Empty if there is nothing to start from.
     *
     * @return the chain head once caught up
     */
    public Optional<Long> catchUpToLatest(List<String> addresses, Long fallbackStart) {
        Long cursor = checkpoints.lastProcessedBlock().map(block -> Long.valueOf(block + 1)).orElse(fallbackStart);
        return cursor == null ? Optional.empty() : catchUpFrom(addresses, cursor, true);
    }

    /**
     * From an explicit block up to the chain head, ignoring the checkpoint (a WebSocket gap-fill pins its start at
     * connect time, because pushed events move the checkpoint meanwhile).
     *
     * @param moveCheckpoint false when only some contracts are scanned (newly watched ones): the checkpoint stands
     *                       for all of them, so it must not move
     */
    public Optional<Long> catchUpFrom(List<String> addresses, long startBlock, boolean moveCheckpoint) {
        if (addresses.isEmpty()) {
            return Optional.empty();
        }
        long cursor = startBlock;
        int found = 0;
        int stored = 0;
        while (true) {
            long head = fetcher.latestBlockNumber();
            if (cursor > head) {
                if (found > 0) {
                    log.info("Approval listener caught up to block {} ({} log(s), {} new)", head, found, stored);
                }
                return Optional.of(head);
            }
            long end = Math.min(cursor + batchSize() - 1, head);
            Result batch = scan(addresses, cursor, end);
            found += batch.found();
            stored += batch.stored();
            if (moveCheckpoint) {
                checkpoints.advance(end);
            }
            cursor = end + 1;
        }
    }

    /** The approvals of a block range, in batches. Leaves the checkpoint alone (backfill API). */
    public Result scanRange(List<String> addresses, long from, long to) {
        int found = 0;
        int stored = 0;
        for (long start = from; start <= to; start += batchSize()) {
            Result batch = scan(addresses, start, Math.min(start + batchSize() - 1, to));
            found += batch.found();
            stored += batch.stored();
        }
        return new Result(found, stored);
    }

    /** One block range; the contracts are asked for in groups, because public nodes cap the addresses per request. */
    private Result scan(List<String> addresses, long from, long to) {
        int groupSize = Math.max(properties.maxAddressesPerRequest(), 1);
        int found = 0;
        int stored = 0;
        for (int i = 0; i < addresses.size(); i += groupSize) {
            EthFilter filter = new EthFilter(DefaultBlockParameter.valueOf(BigInteger.valueOf(from)),
                    DefaultBlockParameter.valueOf(BigInteger.valueOf(to)),
                    addresses.subList(i, Math.min(i + groupSize, addresses.size())));
            filter.addSingleTopic(APPROVAL_TOPIC);
            for (Log eventLog : fetcher.fetchLogs(filter)) {
                found++;
                if (store.store(eventLog)) {
                    stored++;
                }
            }
        }
        return new Result(found, stored);
    }

    private long batchSize() {
        return Math.max(properties.batchSize(), 1);
    }
}
