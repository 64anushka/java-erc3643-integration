package bondpoc.events;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import bondpoc.api.ApprovalEventController;
import bondpoc.chain.Contracts;
import bondpoc.chain.FakeEthNode;
import bondpoc.chain.contracts.MockCashToken;
import bondpoc.config.AppProperties;
import bondpoc.config.ApprovalListenerProperties;
import bondpoc.service.DeploymentState;
import bondpoc.service.StateStore;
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
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.http.HttpService;
import org.web3j.tx.ReadonlyTransactionManager;
import org.web3j.tx.gas.StaticGasProvider;
import org.web3j.utils.Async;

/**
 * The approval listener against {@link FakeEthNode} (eth_newFilter / eth_getFilterChanges / eth_getLogs, driven by
 * the generated wrapper's approvalEventFlowable), storing into an in-memory H2 created by the Flyway migrations.
 * Not wrapped in a test transaction, so the repository commits like it does in the app.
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

    private FakeEthNode node;
    private Web3j web3j;
    private StateStore stateStore;
    private ApprovalListener listener;

    @BeforeEach
    void setUp() throws Exception {
        repository.deleteAll();
        node = new FakeEthNode();
        web3j = Web3j.build(new HttpService(node.url()), 100, Async.defaultExecutorService()); // polls every 100 ms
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
    void replaysFromTheStartBlockThenStoresNewApprovalsAsTheyArrive() throws Exception {
        node.setLatestBlock(200);
        approval(CASH, 140, "0xa0");                                                                   // before the start
        approval(CASH, 160, "0xa1");
        node.addChainLog(CASH, List.of(TRANSFER_TOPIC, topic(INVESTOR), topic(DVD)), word(1), 170, "0xa2", 0); // not an approval
        approval(OTHER, 165, "0xa3");                                                                  // not watched
        listener = listener(150L, 99);

        listener.refresh();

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
        approval(BOND, 205, "0xa4"); // a new approval: delivered by web3j's filter polling
        waitFor(() -> repository.count() == 2);
        assertThat(repository.findByTransactionHashAndLogIndex("0xa4", 0)).isPresent();
        assertThat(node.newFilterCalls).isEqualTo(1);
    }

    @Test
    void aFilterTheNodeDroppedIsReinstalledByWeb3jWithoutLosingEvents() throws Exception {
        node.setLatestBlock(200);
        listener = listener(150L, 99);
        listener.refresh();

        node.dropFilters();
        approval(CASH, 201, "0xb1");
        node.setLatestBlock(201);

        waitFor(() -> repository.count() == 1);
        assertThat(repository.findByTransactionHashAndLogIndex("0xb1", 0)).isPresent();
        assertThat(node.newFilterCalls).as("re-installed").isGreaterThanOrEqualTo(2);
    }

    @Test
    void aNewDealIsWatchedFromTheNewestStoredEvent() throws Exception {
        node.setLatestBlock(200);
        approval(CASH, 160, "0xc1");
        listener = listener(150L, 99);
        listener.refresh();
        waitFor(() -> repository.count() == 1);

        when(stateStore.all()).thenReturn(List.of(deal(CASH, BOND), deal(NEW_CASH, BOND)));
        approval(NEW_CASH, 199, "0xc2");
        listener.refresh();
        listener.refresh(); // nothing changed since: no new filter

        waitFor(() -> repository.count() == 2);
        assertThat(node.filterFromBlocks).containsExactly(150L, 160L);
        assertThat(listener.status().watchedContracts()).containsExactly(CASH, BOND, NEW_CASH);
    }

    @Test
    void aFirstRunStartsAtTheCurrentBlockAndOlderApprovalsAreBackfilledOnce() throws Exception {
        node.setLatestBlock(200);
        approval(CASH, 150, "0xd1");
        listener = listener(null, 10);

        listener.refresh();
        Thread.sleep(300);
        assertThat(repository.count()).isZero();
        assertThat(listener.status().fromBlock()).isEqualTo(BigInteger.valueOf(200));

        var first = listener.backfill(100, 200, null);
        var again = listener.backfill(100, 200, null);

        assertThat(first.stored()).isEqualTo(1);
        assertThat(again.found()).isEqualTo(1);
        assertThat(again.stored()).isZero();
        assertThat(node.getLogsCalls).as("2 x 101 blocks in batches of 10").isEqualTo(22);
    }

    @Test
    void aReorgMarksTheEventRemovedAndQueriesHideIt() {
        listener = listener(150L, 99);
        assertThat(listener.store(MockCashToken.getApprovalEventFromLog(log(false)))).isTrue();
        assertThat(listener.store(MockCashToken.getApprovalEventFromLog(log(true)))).isFalse();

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

    // ------------------------------------------------------------------ helpers

    private ApprovalListener listener(Long startBlock, int batchSize) {
        Contracts contracts = mock(Contracts.class);
        when(contracts.<MockCashToken>load(any(), anyString())).thenAnswer(call -> MockCashToken.load(call.getArgument(1),
                web3j, new ReadonlyTransactionManager(web3j, null), new StaticGasProvider(BigInteger.ZERO, BigInteger.ZERO)));
        return new ApprovalListener(new ApprovalListenerProperties(true, startBlock, 100, batchSize, List.of()),
                new AppProperties(new AppProperties.Chain(node.url(), 10, null, null), null, null, null, null),
                stateStore, contracts, web3j, repository);
    }

    private void approval(String token, long block, String txHash) {
        node.addChainLog(token, List.of(APPROVAL_TOPIC, topic(INVESTOR), topic(DVD)), word(999_000_000L), block, txHash, 0);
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
