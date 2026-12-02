package bondpoc.events;

import bondpoc.chain.ChainException;
import bondpoc.chain.Contracts;
import bondpoc.chain.contracts.MockCashToken;
import bondpoc.chain.contracts.MockCashToken.ApprovalEventResponse;
import bondpoc.config.AppProperties;
import bondpoc.config.ApprovalListenerProperties;
import bondpoc.service.DeploymentState;
import bondpoc.service.StateStore;
import io.reactivex.disposables.Disposable;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.web3j.abi.EventEncoder;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameter;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.request.EthFilter;
import org.web3j.protocol.core.methods.response.EthLog;
import org.web3j.protocol.core.methods.response.Log;

/**
 * Stores the ERC-20 Approval events of the cash and bond token of every deployed deal (plus
 * app.approval-listener.extra-contracts).
 *
 * <p>The generated wrapper does the work: {@code approvalEventFlowable(filter)} installs an eth_newFilter for all
 * watched contracts, replays the logs since the start block, then polls for new ones every
 * app.approval-listener.poll-interval-ms, re-installs a filter the node dropped, and decodes every log into an
 * {@link ApprovalEventResponse}. This class only decides what to watch and from where, and stores the events.
 *
 * <p>Every poll interval {@link #refresh()} subscribes again when the watched contracts changed (a new deal) or the
 * stream ended with an error. It then starts at the block of the newest stored event (on the first run: at
 * APPROVAL_LISTENER_START_BLOCK, or the current block), so nothing is missed; an event seen twice is stored once.
 */
@Component
public class ApprovalListener {
    private static final Logger log = LoggerFactory.getLogger(ApprovalListener.class);
    private static final String APPROVAL_TOPIC = EventEncoder.encode(MockCashToken.APPROVAL_EVENT);

    private final ApprovalListenerProperties properties;
    private final AppProperties appProperties;
    private final StateStore stateStore;
    private final Contracts contracts;
    private final Web3j web3j;
    private final ApprovalEventRepository repository;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "approval-listener");
        thread.setDaemon(true);
        return thread;
    });

    private volatile boolean running;
    private volatile Disposable subscription;
    private volatile List<String> watching = List.of();
    private volatile BigInteger fromBlock;

    public ApprovalListener(ApprovalListenerProperties properties, AppProperties appProperties, StateStore stateStore,
                            Contracts contracts, Web3j web3j, ApprovalEventRepository repository) {
        this.properties = properties;
        this.appProperties = appProperties;
        this.stateStore = stateStore;
        this.contracts = contracts;
        this.web3j = web3j;
        this.repository = repository;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        String rpcUrl = appProperties.chain().rpcUrl();
        if (!properties.enabled() || rpcUrl == null || rpcUrl.isBlank()) {
            log.info("Approval listener not started ({})", properties.enabled() ? "EVM_RPC_URL is not configured" : "disabled");
            return;
        }
        running = true;
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                refresh();
            } catch (Exception e) {
                log.warn("Approval listener: subscribing failed, retrying on the next poll: {}", e.getMessage());
            }
        }, 0, properties.pollIntervalMs(), TimeUnit.MILLISECONDS);
    }

    /** (Re)subscribes if the watched contracts changed or the stream ended. Package-private for tests. */
    synchronized void refresh() {
        List<String> addresses = watchedContracts();
        Disposable current = subscription;
        if (current != null && !current.isDisposed() && addresses.equals(watching)) {
            return;
        }
        stopSubscription();
        if (addresses.isEmpty()) {
            return; // nothing deployed yet
        }
        fromBlock = resumeBlock();
        // approvalEventFlowable(filter) only uses the filter, so one wrapper serves all watched contracts
        subscription = contracts.load(MockCashToken::load, addresses.get(0))
                .approvalEventFlowable(approvalFilter(DefaultBlockParameter.valueOf(fromBlock), DefaultBlockParameterName.LATEST, addresses))
                .subscribe(this::store, error -> log.warn("Approval listener: stream ended ({}), resubscribing", error.getMessage()));
        watching = addresses;
        log.info("Approval listener: watching {} contract(s) from block {}", addresses.size(), fromBlock);
    }

    /** The newest stored event's block (re-reading it is harmless), else this run's start, the configured start or now. */
    private BigInteger resumeBlock() {
        BigInteger newestStored = repository.findFirstByOrderByBlockNumberDesc()
                .map(event -> BigInteger.valueOf(event.getBlockNumber())).orElse(null);
        if (newestStored != null || fromBlock != null) {
            return newestStored == null ? fromBlock : fromBlock == null ? newestStored : newestStored.max(fromBlock);
        }
        if (properties.startBlock() != null) {
            return BigInteger.valueOf(properties.startBlock());
        }
        try {
            return web3j.ethBlockNumber().send().getBlockNumber();
        } catch (IOException e) {
            throw new ChainException("eth_blockNumber failed: " + e.getMessage(), e);
        }
    }

    /**
     * Stores an event once (unique transaction hash + log index). A log the node reports as removed (chain
     * reorganisation) marks the stored event as removed.
     *
     * @return true if it was new
     */
    boolean store(ApprovalEventResponse approval) {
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
            return false; // same event stored a moment ago by the backfill API
        }
        log.info("Approval stored: token={} owner={} spender={} amount={} block={} tx={}", event.getContractAddress(),
                event.getOwnerAddress(), event.getSpenderAddress(), event.getAmount(), event.getBlockNumber(),
                event.getTransactionHash());
        return true;
    }

    // ================================================================== backfill

    public record BackfillResult(long fromBlock, long toBlock, int found, int stored) {}

    /**
     * Stores the approvals of a past block range (eth_getLogs in batches of app.approval-listener.batch-size blocks,
     * decoded by the generated wrapper). For approvals from before the listener first started.
     */
    public BackfillResult backfill(long from, long to, List<String> addresses) {
        List<String> targets = addresses == null || addresses.isEmpty() ? watchedContracts() : addresses;
        int found = 0;
        int stored = 0;
        for (long start = from; start <= to; start += properties.batchSize()) {
            long end = Math.min(start + properties.batchSize() - 1, to);
            EthLog logs;
            try {
                logs = web3j.ethGetLogs(approvalFilter(DefaultBlockParameter.valueOf(BigInteger.valueOf(start)),
                        DefaultBlockParameter.valueOf(BigInteger.valueOf(end)), targets)).send();
            } catch (IOException e) {
                throw new ChainException("eth_getLogs failed: " + e.getMessage(), e);
            }
            if (logs.hasError()) {
                throw new ChainException("eth_getLogs [" + start + ", " + end + "] failed: " + logs.getError().getMessage());
            }
            for (EthLog.LogResult<?> result : logs.getLogs()) {
                found++;
                if (store(MockCashToken.getApprovalEventFromLog((Log) result.get()))) {
                    stored++;
                }
            }
        }
        return new BackfillResult(from, to, found, stored);
    }

    // ================================================================== helpers

    /** Lowercase, without duplicates: every deal's cash token and bond token, plus the extra contracts. */
    public List<String> watchedContracts() {
        Set<String> addresses = new LinkedHashSet<>();
        for (DeploymentState deal : stateStore.all()) {
            addresses.add(deal.cashToken().toLowerCase());
            addresses.add(deal.token().toLowerCase());
        }
        if (properties.extraContracts() != null) {
            properties.extraContracts().stream().filter(a -> !a.isBlank()).forEach(a -> addresses.add(a.trim().toLowerCase()));
        }
        return new ArrayList<>(addresses);
    }

    private static EthFilter approvalFilter(DefaultBlockParameter from, DefaultBlockParameter to, List<String> addresses) {
        EthFilter filter = new EthFilter(from, to, addresses);
        filter.addSingleTopic(APPROVAL_TOPIC);
        return filter;
    }

    public record Status(boolean running, boolean subscribed, List<String> watchedContracts, BigInteger fromBlock) {}

    public Status status() {
        Disposable current = subscription;
        return new Status(running, current != null && !current.isDisposed(), watching, fromBlock);
    }

    private void stopSubscription() {
        Disposable current = subscription;
        if (current != null && !current.isDisposed()) {
            current.dispose();
        }
        subscription = null;
        watching = List.of();
    }

    @PreDestroy
    public void stop() {
        scheduler.shutdownNow();
        stopSubscription();
    }
}
