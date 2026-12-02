package bondpoc.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import bondpoc.api.ApprovalEventController;
import bondpoc.chain.ChainException;
import bondpoc.chain.FakeEthNode;
import bondpoc.chain.contracts.MockCashToken;
import bondpoc.config.AppProperties;
import bondpoc.config.ApprovalListenerProperties;
import bondpoc.service.DeploymentState;
import bondpoc.service.StateStore;
import java.io.IOException;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.web3j.protocol.ObjectMapperFactory;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.methods.response.EthBlockNumber;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.http.HttpService;
import org.web3j.protocol.websocket.events.LogNotification;
import org.web3j.utils.Async;

/**
 * The approval listener against {@link FakeEthNode} (eth_blockNumber / eth_getLogs), storing into an in-memory H2
 * created by the Flyway migrations. Not wrapped in a test transaction, so the repositories commit like in the app.
 * The WebSocket subscription itself is not exercised (the fake node speaks HTTP only); its notification handling and
 * reconnect backoff are.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ApprovalListenerTest {
    private static final String CASH = "0x00000000000000000000000000000000000000c1";
    private static final String BOND = "0x00000000000000000000000000000000000000b1";
    private static final String NEW_CASH = "0x00000000000000000000000000000000000000c2";
    private static final String OTHER = "0x00000000000000000000000000000000000000ff";
    private static final String INVESTOR = "0x70997970c51812dc3a010c7d01b50e0d17dc79c8";
    private static final String DVD = "0x00000000000000000000000000000000000000d1";
    private static final String TRANSFER_TOPIC = "0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef";
    private static final String APPROVAL_TOPIC = "0x8c5be1e5ebec7d5bd14f71427d1e84f3dd0314c0f7b2291e5b200ac8c7c3b925";

    @Autowired private ApprovalEventRepository repository;
    @Autowired private SyncCheckpointRepository checkpointRepository;

    private FakeEthNode node;
    private Web3j web3j;
    private StateStore stateStore;
    private ApprovalListener listener;

    @BeforeEach
    void setUp() throws Exception {
        repository.deleteAll();
        checkpointRepository.deleteAll();
        node = new FakeEthNode();
        web3j = Web3j.build(new HttpService(node.url()), 100, Async.defaultExecutorService());
        stateStore = mock(StateStore.class);
        when(stateStore.all()).thenReturn(List.of(deal(CASH, BOND)));
    }

    @AfterEach
    void tearDown() {
        if (listener != null) {
            listener.stop();
        }
        web3j.shutdown();
        node.close();
    }

    @Test
    void catchesUpFromTheStartBlockThenStoresNewApprovalsAsTheyArrive() throws Exception {
        node.setLatestBlock(200);
        approval(CASH, 140, "0xa0");                                                                   // before the start
        approval(CASH, 160, "0xa1");
        node.addChainLog(CASH, List.of(TRANSFER_TOPIC, topic(INVESTOR), topic(DVD)), word(1), 170, "0xa2", 0); // not an approval
        approval(OTHER, 165, "0xa3");                                                                  // not watched
        listener = listener(150L, 99);

        listener.start(); // polls every 100 ms

        waitFor(() -> repository.count() == 1);
        assertThat(repository.findAll()).singleElement().satisfies(e -> {
            assertThat(e.getContractAddress()).isEqualTo(CASH);
            assertThat(e.getOwnerAddress()).isEqualTo(INVESTOR);
            assertThat(e.getSpenderAddress()).isEqualTo(DVD);
            assertThat(e.getAmount()).isEqualTo(BigInteger.valueOf(999_000_000L));
            assertThat(e.getBlockNumber()).isEqualTo(160);
            assertThat(e.getCreatedAt()).isNotNull();
        });

        node.setLatestBlock(205);
        approval(CASH, 205, "0xa4"); // a new approval: found by the next poll
        waitFor(() -> repository.count() == 2);
        assertThat(repository.findByTransactionHashAndLogIndex("0xa4", 0)).isPresent();
        waitFor(() -> new SyncCheckpointService(checkpointRepository).lastProcessedBlock().orElse(0L) == 205);
        assertThat(listener.status().lastProcessedBlock()).isEqualTo(205L);
        assertThat(listener.status().strategy()).isEqualTo("polling");
    }

    @Test
    void aRestartContinuesAfterTheCheckpoint() {
        node.setLatestBlock(200);
        approval(CASH, 160, "0xb1");
        listener = listener(150L, 99);
        listener.refresh();
        assertThat(repository.count()).isEqualTo(1);
        assertThat(listener.status().lastProcessedBlock()).isEqualTo(200L);
        listener.stop();

        node.setLatestBlock(205);
        approval(CASH, 203, "0xb2");
        listener = listener(150L, 99); // a new process: only the checkpoint is remembered
        listener.refresh();

        assertThat(repository.count()).isEqualTo(2);
        assertThat(listener.status().fromBlock()).as("continues after the checkpoint").isEqualTo(BigInteger.valueOf(201));
        assertThat(listener.status().lastProcessedBlock()).isEqualTo(205L);
    }

    @Test
    void aNewDealIsScannedFromSomeBlocksBeforeTheCheckpointNotFromOldStoredEvents() {
        node.setLatestBlock(200);
        approval(CASH, 160, "0xc1");
        approval(BOND, 161, "0xc0"); // the bond token is not watched
        listener = listener(150L, 99);
        listener.refresh();
        assertThat(repository.count()).isEqualTo(1);

        when(stateStore.all()).thenReturn(List.of(deal(CASH, BOND), deal(NEW_CASH, BOND)));
        approval(NEW_CASH, 199, "0xc2"); // older than the checkpoint, but the contract was not watched yet
        listener.refresh();
        listener.refresh(); // nothing changed since

        assertThat(repository.count()).isEqualTo(2);
        assertThat(listener.status().watchedContracts()).containsExactly(CASH, NEW_CASH);
        assertThat(listener.status().lastProcessedBlock()).isEqualTo(200L);
    }

    @Test
    void aFirstRunStartsAtTheCurrentBlockAndOlderApprovalsAreBackfilledOnce() {
        node.setLatestBlock(200);
        approval(CASH, 150, "0xd1");
        listener = listener(null, 10);

        listener.refresh();
        assertThat(repository.count()).isZero();
        assertThat(listener.status().fromBlock()).isEqualTo(BigInteger.valueOf(200));
        int callsBefore = node.getLogsCalls;

        var first = listener.backfill(100, 200, null);
        var again = listener.backfill(100, 200, null);

        assertThat(first.stored()).isEqualTo(1);
        assertThat(again.found()).isEqualTo(1);
        assertThat(again.stored()).isZero();
        assertThat(node.getLogsCalls - callsBefore).as("2 x 101 blocks in batches of 10").isEqualTo(22);
        assertThat(listener.status().lastProcessedBlock()).as("backfill leaves the checkpoint alone").isEqualTo(200L);
    }

    @Test
    void aReorgMarksTheEventRemovedAndQueriesHideIt() {
        listener = listener(150L, 99);
        ApprovalStore store = new ApprovalStore(repository);
        assertThat(store.store(MockCashToken.getApprovalEventFromLog(log(false)))).isTrue();
        assertThat(store.store(MockCashToken.getApprovalEventFromLog(log(true)))).isFalse();

        ApprovalEventController api = new ApprovalEventController(repository, listener);
        assertThat(api.list(null, null, null, false, 0, 20).getContent()).isEmpty();
        assertThat(api.list(null, null, null, true, 0, 20).getContent()).singleElement()
                .satisfies(e -> assertThat(e.isRemoved()).isTrue());
    }

    @Test
    void theApiFiltersCaseInsensitivelyNewestFirst() {
        node.setLatestBlock(200);
        approval(CASH, 100, "0xe0");
        approval(CASH, 101, "0xe1");
        approval(BOND, 102, "0xe2");
        listener = listener(150L, 99);
        listener.backfill(100, 102, null);

        var cash = new ApprovalEventController(repository, listener)
                .list(CASH.toUpperCase().replace("0X", "0x"), INVESTOR.toUpperCase().replace("0X", "0x"), null, false, 0, 20);

        assertThat(cash.getContent()).extracting(ApprovalEvent::getBlockNumber).containsExactly(101L, 100L);
    }

    @Test
    void manyContractsAreScannedInGroupsOfTheNodesAddressLimit() {
        node.setLatestBlock(200);
        List<String> tokens = new java.util.ArrayList<>();
        for (int i = 0; i < 12; i++) {
            tokens.add("0x00000000000000000000000000000000000001%02x".formatted(i));
        }
        approval(tokens.get(11), 160, "0xf0"); // lands in the second group
        listener = listener(150L, 99);
        when(stateStore.all()).thenReturn(tokens.stream().map(t -> deal(t, t + "")).toList());
        int callsBefore = node.getLogsCalls;

        listener.refresh();

        assertThat(repository.count()).isEqualTo(1);
        assertThat(node.getLogsCalls - callsBefore).as("12 contracts, limit 10 -> 2 requests").isEqualTo(2);
    }

    // ------------------------------------------------------------------ websocket

    @Test
    void aPushedApprovalIsStoredOnceAndMovesTheCheckpointToTheBlockBefore() throws Exception {
        listener = listener(150L, 99);
        LogNotification push = notification(APPROVAL_TOPIC, "0xc8"); // block 200

        listener.handleNotification(push);
        listener.handleNotification(push); // delivered twice (e.g. again by the gap-fill)

        assertThat(repository.count()).isEqualTo(1);
        assertThat(repository.findAll().get(0).getBlockNumber()).isEqualTo(200L);
        assertThat(new SyncCheckpointService(checkpointRepository).lastProcessedBlock()).contains(199L);
    }

    @Test
    void aPushedLogThatIsNotAnApprovalIsIgnored() throws Exception {
        listener = listener(150L, 99);

        listener.handleNotification(notification(TRANSFER_TOPIC, "0xc8"));

        assertThat(repository.count()).isZero();
        assertThat(new SyncCheckpointService(checkpointRepository).lastProcessedBlock()).isEmpty();
    }

    @Test
    void theReconnectDelayGrowsExponentiallyUpToTheMaximum() {
        listener = listener(150L, 99);

        assertThat(listener.reconnectDelayMs(1)).isEqualTo(1000);
        assertThat(listener.reconnectDelayMs(2)).isEqualTo(2000);
        assertThat(listener.reconnectDelayMs(4)).isEqualTo(8000);
        assertThat(listener.reconnectDelayMs(20)).isEqualTo(60_000);
    }

    @Test
    void websocketNeedsAUrlOtherwisePollingIsUsed() {
        assertThat(props(null, 99, "websocket", "wss://node.example").useWebSocket()).isTrue();
        assertThat(props(null, 99, "websocket", "").useWebSocket()).isFalse();
        assertThat(props(null, 99, "polling", "wss://node.example").useWebSocket()).isFalse();
    }

    // ------------------------------------------------------------------ rpc retries

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void aTransientRpcFailureIsRetried() throws Exception {
        Web3j flaky = mock(Web3j.class);
        Request request = mock(Request.class);
        EthBlockNumber answer = new EthBlockNumber();
        answer.setResult("0x2a");
        when(flaky.ethBlockNumber()).thenReturn(request);
        when(request.send()).thenThrow(new IOException("connection reset")).thenReturn(answer);

        assertThat(new RpcLogFetcher(flaky, 3, 1, 5).latestBlockNumber()).isEqualTo(42);
    }

    @Test
    void aNodeBehindTheHeadAndPrunedHistoryAreNotRetried() {
        node.setLatestBlock(100);
        RpcLogFetcher fetcher = new RpcLogFetcher(web3j, 5, 1, 5);
        var filter = new org.web3j.protocol.core.methods.request.EthFilter();

        node.getLogsError = "block range extends beyond current head block";
        assertThatThrownBy(() -> fetcher.fetchLogs(filter)).isInstanceOf(HeadNotReachedException.class);
        node.getLogsError = "pruned history unavailable";
        assertThatThrownBy(() -> fetcher.fetchLogs(filter))
                .isInstanceOf(ChainException.class).hasMessageContaining("no longer serves logs that old");

        assertThat(node.getLogsCalls).as("one call each, no retries").isEqualTo(2);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void aPersistentRpcFailureEndsInAChainException() throws Exception {
        Web3j down = mock(Web3j.class);
        Request request = mock(Request.class);
        when(down.ethBlockNumber()).thenReturn(request);
        when(request.send()).thenThrow(new IOException("connection refused"));

        assertThatThrownBy(() -> new RpcLogFetcher(down, 3, 1, 5).latestBlockNumber())
                .isInstanceOf(ChainException.class).hasMessageContaining("after 3 attempts");
    }

    // ------------------------------------------------------------------ helpers

    private static ApprovalListenerProperties props(Long startBlock, int batchSize, String strategy, String wsUrl) {
        return new ApprovalListenerProperties(true, startBlock, 100, batchSize, List.of(), strategy, wsUrl, 1000, 60_000, 2.0, 1000, 10);
    }

    private ApprovalListener listener(Long startBlock, int batchSize) {
        ApprovalListenerProperties properties = props(startBlock, batchSize, "polling", "");
        ApprovalStore store = new ApprovalStore(repository);
        RpcLogFetcher fetcher = new RpcLogFetcher(web3j, 2, 10, 20);
        SyncCheckpointService checkpoints = new SyncCheckpointService(checkpointRepository);
        ApprovalCatchUp catchUp = new ApprovalCatchUp(properties, fetcher, store, checkpoints);
        return new ApprovalListener(properties,
                new AppProperties(new AppProperties.Chain(node.url(), 10, null, null), null, null, null, null),
                stateStore, repository, store, catchUp, fetcher, checkpoints);
    }

    private void approval(String token, long block, String txHash) {
        node.addChainLog(token, List.of(APPROVAL_TOPIC, topic(INVESTOR), topic(DVD)), word(999_000_000L), block, txHash, 0);
    }

    private static LogNotification notification(String topic0, String blockNumber) throws Exception {
        String json = """
                {"jsonrpc":"2.0","method":"eth_subscription","params":{"subscription":"0x1","result":{
                  "address":"%s","blockHash":"0x01","blockNumber":"%s","data":"%s","logIndex":"0x0",
                  "topics":["%s","%s","%s"],"transactionHash":"0xf9","transactionIndex":"0x0"}}}
                """.formatted(CASH, blockNumber, word(1), topic0, topic(INVESTOR), topic(DVD));
        return ObjectMapperFactory.getObjectMapper().readValue(json, LogNotification.class);
    }

    private static Log log(boolean removed) {
        return new Log(removed, "0x0", "0x0", "0xf1", "0x01", "0xa0", CASH, word(1), null,
                List.of(APPROVAL_TOPIC, topic(INVESTOR), topic(DVD)));
    }

    private static DeploymentState deal(String cashToken, String bondToken) {
        return new DeploymentState(INVESTOR, null, null, null, null, null, cashToken, DVD, bondToken, null, null, "Bond",
                "BND", 5000, BigInteger.ONE, List.of(), List.of(), Instant.now());
    }

    private static String topic(String address) {
        return "0x" + "0".repeat(24) + address.substring(2);
    }

    private static String word(long value) {
        String hex = Long.toHexString(value);
        return "0x" + "0".repeat(64 - hex.length()) + hex;
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        for (int i = 0; i < 100 && !condition.getAsBoolean(); i++) {
            Thread.sleep(50);
        }
    }
}
