package bondpoc.events;

import bondpoc.config.AppProperties;
import bondpoc.config.ApprovalListenerProperties;
import bondpoc.service.DeploymentState;
import bondpoc.service.StateStore;
import io.reactivex.disposables.Disposable;
import jakarta.annotation.PreDestroy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.methods.response.EthSubscribe;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.websocket.WebSocketService;
import org.web3j.protocol.websocket.events.LogNotification;

/**
 * Stores the ERC-20 Approval events of the cash and bond token of every deployed deal (plus
 * app.approval-listener.extra-contracts).
 *
 * <p>Two ways to get the events (app.approval-listener.strategy):
 * <ul>
 *   <li><b>websocket</b> (needs app.approval-listener.ws-url): an {@code eth_subscribe("logs")} push subscription.
 *       After a connection failure it reconnects with exponential backoff and, after every successful (re)connect,
 *       fills the gap since the last processed block with an RPC catch-up;</li>
 *   <li><b>polling</b>: every poll interval, {@link ApprovalCatchUp} reads {@code eth_getLogs} from the last processed
 *       block to the chain head.</li>
 * </ul>
 * Both share the block checkpoint ({@link SyncCheckpointService}, so a restart resumes where it stopped) and
 * {@link ApprovalStore} (an event received twice is stored once).
 *
 * <p>Every poll interval {@link #refresh()} also notices a new deal (changed watched contracts): the new contracts
 * are scanned from a few blocks before the checkpoint (new-contract-lookback-blocks), and a WebSocket subscription is renewed for them. On the first
 * run the listener starts at APPROVAL_LISTENER_START_BLOCK, or at the current block.
 */
@Component
public class ApprovalListener {
    private static final Logger log = LoggerFactory.getLogger(ApprovalListener.class);

    private final ApprovalListenerProperties properties;
    private final AppProperties appProperties;
    private final StateStore stateStore;
    private final ApprovalEventRepository repository;
    private final ApprovalStore store;
    private final ApprovalCatchUp catchUp;
    private final RpcLogFetcher fetcher;
    private final SyncCheckpointService checkpoints;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "approval-listener");
        thread.setDaemon(true);
        return thread;
    });

    private final AtomicInteger reconnectAttempts = new AtomicInteger();
    private volatile boolean running;
    private volatile boolean shuttingDown;
    private volatile boolean reconnectPending;
    private volatile WebSocketService wsService;
    private volatile Disposable subscription;
    private volatile List<String> watching = List.of();
    private volatile Long fromBlock;

    public ApprovalListener(ApprovalListenerProperties properties, AppProperties appProperties, StateStore stateStore,
                            ApprovalEventRepository repository, ApprovalStore store, ApprovalCatchUp catchUp,
                            RpcLogFetcher fetcher, SyncCheckpointService checkpoints) {
        this.properties = properties;
        this.appProperties = appProperties;
        this.stateStore = stateStore;
        this.repository = repository;
        this.store = store;
        this.catchUp = catchUp;
        this.fetcher = fetcher;
        this.checkpoints = checkpoints;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        String rpcUrl = appProperties.chain().rpcUrl();
        if (!properties.enabled() || rpcUrl == null || rpcUrl.isBlank()) {
            log.info("Approval listener not started ({})", properties.enabled() ? "EVM_RPC_URL is not configured" : "disabled");
            return;
        }
        if ("websocket".equalsIgnoreCase(properties.strategy()) && !properties.useWebSocket()) {
            log.warn("Approval listener: strategy is websocket but EVM_WS_URL is not configured, polling instead");
        }
        running = true;
        log.info("Approval listener starting ({})", properties.useWebSocket() ? "websocket" : "polling every "
                + properties.pollIntervalMs() + " ms");
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                refresh();
            } catch (HeadNotReachedException e) {
                log.debug("Approval listener: {}; asking again on the next poll", e.getMessage());
            } catch (Exception e) {
                log.warn("Approval listener: {}, retrying on the next poll", e.getMessage());
            }
        }, 0, properties.pollIntervalMs(), TimeUnit.MILLISECONDS);
    }

    /**
     * One round of the listener: notices a changed set of watched contracts, then polls (polling) or makes sure the
     * subscription is up (websocket). Package-private for tests.
     */
    synchronized void refresh() {
        List<String> addresses = watchedContracts();
        if (addresses.isEmpty()) {
            closeConnection();
            watching = List.of();
            return; // nothing deployed yet
        }
        initialiseCheckpoint();

        List<String> previous = watching;
        boolean changed = !previous.isEmpty() && !addresses.equals(previous);
        if (changed) {
            List<String> added = new ArrayList<>(addresses);
            added.removeAll(previous);
            if (!added.isEmpty()) {
                // a new deal: its first approvals may be slightly older than the checkpoint, so scan a bit further back
                catchUp.catchUpFrom(added, newContractsStartBlock(), false);
            }
        }
        watching = addresses;

        if (properties.useWebSocket()) {
            if (changed) {
                closeConnection();
                reconnectAttempts.set(0);
                connect();
            } else if (subscription == null && !reconnectPending) {
                connect();
            }
        } else {
            catchUp.catchUpToLatest(addresses, properties.startBlock());
        }
    }

    /** First run: start at the configured block, or just before the current one, so the current block is included. */
    private void initialiseCheckpoint() {
        var checkpoint = checkpoints.lastProcessedBlock();
        if (checkpoint.isPresent()) {
            if (fromBlock == null) {
                fromBlock = checkpoint.get() + 1;
            }
        } else if (properties.startBlock() != null) {
            fromBlock = properties.startBlock();
        } else {
            long head = fetcher.latestBlockNumber();
            checkpoints.advance(Math.max(head - 1, 0));
            fromBlock = head;
        }
    }

    /**
     * Where a newly watched contract is scanned from: app.approval-listener.new-contract-lookback-blocks before the
     * checkpoint (the deal was deployed shortly before it was noticed). Deliberately not the newest stored event: that
     * can be days old, and public nodes have pruned logs that old.
     */
    private long newContractsStartBlock() {
        long checkpoint = checkpoints.lastProcessedBlock().orElse(0L);
        return Math.max(checkpoint + 1 - properties.newContractLookbackBlocks(), 0);
    }

    // ================================================================== websocket

    private synchronized void connect() {
        reconnectPending = false;
        if (shuttingDown) {
            return;
        }
        try {
            log.info("Approval listener: connecting to the WebSocket endpoint");
            // Pin where the gap-fill starts *before* subscribing: pushed events move the checkpoint, so reading it
            // afterwards would skip the blocks missed while offline.
            Long gapFillStart = checkpoints.lastProcessedBlock().map(block -> Long.valueOf(block + 1)).orElse(properties.startBlock());
            WebSocketService service = new WebSocketService(properties.wsUrl(), true);
            service.connect();

            Disposable newSubscription = subscribe(service, watching);
            if (newSubscription.isDisposed()) {
                // a rejected subscription already ran onError -> handleDisconnect() (which scheduled the reconnect)
                closeQuietly(service);
                return;
            }
            this.subscription = newSubscription;
            this.wsService = service;
            reconnectAttempts.set(0);
            log.info("Approval listener: subscribed to {} contract(s)", watching.size());

            if (gapFillStart != null) {
                try {
                    catchUp.catchUpFrom(watching, gapFillStart, true);
                } catch (Exception e) {
                    log.error("Approval listener: gap-fill after connecting failed; the subscription continues", e);
                }
            }
        } catch (Exception e) {
            log.error("Approval listener: cannot connect to the WebSocket endpoint: {}", e.getMessage());
            scheduleReconnect();
        }
    }

    private Disposable subscribe(WebSocketService service, List<String> addresses) {
        Map<String, Object> filter = new LinkedHashMap<>();
        filter.put("address", addresses);
        filter.put("topics", List.of(ApprovalCatchUp.APPROVAL_TOPIC));
        Request<Object, EthSubscribe> request = new Request<>("eth_subscribe", Arrays.<Object>asList("logs", filter),
                service, EthSubscribe.class);
        return service.subscribe(request, "eth_unsubscribe", LogNotification.class).subscribe(
                this::handleNotification,
                error -> {
                    log.error("Approval listener: subscription error, reconnecting", error);
                    handleDisconnect();
                },
                () -> {
                    log.warn("Approval listener: subscription ended, reconnecting");
                    handleDisconnect();
                });
    }

    /** A pushed log: stored, then the checkpoint moves up to the block before it (the block itself may be incomplete). */
    void handleNotification(LogNotification notification) {
        Log pushed = toCoreLog(notification.getParams().getResult());
        try {
            if (pushed.getTopics().isEmpty() || !ApprovalCatchUp.APPROVAL_TOPIC.equalsIgnoreCase(pushed.getTopics().get(0))) {
                return;
            }
            store.store(pushed);
            if (pushed.getBlockNumber() != null && pushed.getBlockNumber().signum() > 0) {
                checkpoints.advance(pushed.getBlockNumber().longValueExact() - 1);
            }
        } catch (Exception e) {
            log.error("Approval listener: failed to process the pushed log {}", pushed, e);
        }
    }

    /** The push type has no "removed" flag and carries raw hex strings; the core Log parses them like an RPC answer. */
    private static Log toCoreLog(org.web3j.protocol.websocket.events.Log pushed) {
        return new Log(false, pushed.getLogIndex(), pushed.getTransactionIndex(), pushed.getTransactionHash(),
                pushed.getBlockHash(), pushed.getBlockNumber(), pushed.getAddress(), pushed.getData(), null, pushed.getTopics());
    }

    private synchronized void handleDisconnect() {
        if (shuttingDown) {
            return;
        }
        closeConnection();
        scheduleReconnect();
    }

    private void scheduleReconnect() {
        if (shuttingDown) {
            return;
        }
        int attempt = reconnectAttempts.incrementAndGet();
        long delay = reconnectDelayMs(attempt);
        log.info("Approval listener: reconnecting in {} ms (attempt {})", delay, attempt);
        reconnectPending = true;
        scheduler.schedule(this::connect, delay, TimeUnit.MILLISECONDS);
    }

    /** initial delay x multiplier^(attempt - 1), at most the maximum delay. */
    long reconnectDelayMs(int attempt) {
        double delay = properties.reconnectInitialDelayMs() * Math.pow(properties.reconnectMultiplier(), attempt - 1);
        return (long) Math.min(delay, properties.reconnectMaxDelayMs());
    }

    private synchronized void closeConnection() {
        Disposable current = subscription;
        if (current != null && !current.isDisposed()) {
            current.dispose();
        }
        subscription = null;
        closeQuietly(wsService);
        wsService = null;
    }

    private static void closeQuietly(WebSocketService service) {
        if (service == null) {
            return;
        }
        try {
            service.close();
        } catch (Exception e) {
            log.debug("Error closing the WebSocket service", e);
        }
    }

    // ================================================================== backfill

    public record BackfillResult(long fromBlock, long toBlock, int found, int stored) {}

    /**
     * Stores the approvals of a past block range (eth_getLogs in batches of app.approval-listener.batch-size blocks).
     * For approvals from before the listener first started.
     */
    public BackfillResult backfill(long from, long to, List<String> addresses) {
        List<String> targets = addresses == null || addresses.isEmpty() ? watchedContracts() : addresses;
        ApprovalCatchUp.Result result = catchUp.scanRange(targets, from, to);
        return new BackfillResult(from, to, result.found(), result.stored());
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

    /**
     * @param strategy         websocket or polling, as actually used
     * @param subscribed       websocket: the push subscription is up; polling: the listener is running
     * @param lastProcessedBlock the checkpoint: every block up to this one is stored
     */
    public record Status(boolean running, String strategy, boolean subscribed, List<String> watchedContracts,
                         BigInteger fromBlock, Long lastProcessedBlock) {}

    public Status status() {
        Disposable current = subscription;
        boolean websocket = properties.useWebSocket();
        return new Status(running, websocket ? "websocket" : "polling", websocket ? current != null && !current.isDisposed() : running,
                watching, fromBlock == null ? null : BigInteger.valueOf(fromBlock), checkpoints.lastProcessedBlock().orElse(null));
    }

    @PreDestroy
    public void stop() {
        shuttingDown = true;
        scheduler.shutdownNow();
        closeConnection();
    }
}
