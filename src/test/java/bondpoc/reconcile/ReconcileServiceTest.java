package bondpoc.reconcile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import bondpoc.chain.CashToken;
import bondpoc.chain.CashTokens;
import bondpoc.chain.ChainClient;
import bondpoc.chain.FakeEthNode;
import bondpoc.chain.contracts.IdentityRegistry;
import bondpoc.config.AppProperties;
import bondpoc.config.ReconcileProperties;
import bondpoc.events.RpcLogFetcher;
import bondpoc.events.SyncCheckpointRepository;
import bondpoc.events.SyncCheckpointService;
import bondpoc.model.PlatformContracts;
import bondpoc.reconcile.ReconcileStore.Finding;
import bondpoc.service.DeploymentState;
import bondpoc.service.OperationGuard;
import bondpoc.service.PlatformStore;
import bondpoc.service.StateStore;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.web3j.abi.EventEncoder;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.http.HttpService;

/**
 * The factory reconciliation against {@link FakeEthNode}: the factory's and the gateway's events (eth_getLogs) and a few
 * contract reads (eth_call, answered by selector), with the runs and findings stored in an in-memory H2 built by the
 * Flyway migrations, and the saved deals in temporary files.
 */
@DataJpaTest
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ReconcileServiceTest {
    private static final String ADMIN = "0x00000000000000000000000000000000000000a0";
    private static final String OTHER = "0x00000000000000000000000000000000000000e0";
    private static final String FACTORY = "0x00000000000000000000000000000000000000f1";
    private static final String GATEWAY = "0x00000000000000000000000000000000000000f2";
    private static final String AUTHORITY = "0x00000000000000000000000000000000000000f3";
    private static final String ID_FACTORY = "0x00000000000000000000000000000000000000f4";
    private static final String SUPPLY_MODULE = "0x00000000000000000000000000000000000000f5";
    private static final String CASH = "0x00000000000000000000000000000000000000c1";
    private static final String DVD = "0x00000000000000000000000000000000000000d1";
    private static final String TOKEN_A = "0x00000000000000000000000000000000000000a1";
    private static final String REGISTRY_A = "0x00000000000000000000000000000000000000a2";
    private static final String COMPLIANCE_A = "0x00000000000000000000000000000000000000a3";
    private static final String TOKEN_B = "0x00000000000000000000000000000000000000b1";
    private static final String REGISTRY_B = "0x00000000000000000000000000000000000000b2";
    private static final String COMPLIANCE_B = "0x00000000000000000000000000000000000000b3";
    private static final String INVESTOR = "0x70997970c51812dc3a010c7d01b50e0d17dc79c8";
    private static final BigInteger PRICE = BigInteger.valueOf(99_900_000);

    private static final String TOPIC_DEPLOYED = EventEncoder.encode(FactoryEventHandlers.TREX_SUITE_DEPLOYED);
    private static final String TOPIC_PROCESSED = EventEncoder.encode(FactoryEventHandlers.GATEWAY_SUITE_DEPLOYMENT_PROCESSED);
    private static final String TOPIC_PUBLIC = EventEncoder.encode(FactoryEventHandlers.PUBLIC_DEPLOYMENT_STATUS_SET);
    private static final String TOPIC_DEPLOYER_ADDED = EventEncoder.encode(FactoryEventHandlers.DEPLOYER_ADDED);
    private static final String TOPIC_DEPLOYER_REMOVED = EventEncoder.encode(FactoryEventHandlers.DEPLOYER_REMOVED);
    private static final String TOPIC_REGISTERED = EventEncoder.encode(IdentityRegistry.IDENTITYREGISTERED_EVENT);

    @Autowired private DataSource dataSource;
    @Autowired private SyncCheckpointRepository checkpointRepository;
    @TempDir Path dir;

    private FakeEthNode node;
    private Web3j web3j;
    private Web3j stateWeb3j;
    private JdbcClient jdbc;
    private ReconcileStore store;
    private StateStore stateStore;
    private PlatformStore platformStore;
    private SyncCheckpointService checkpoints;
    private final Map<String, String> answers = new HashMap<>();
    private final AtomicInteger nameReads = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        jdbc = JdbcClient.create(dataSource);
        jdbc.sql("delete from reconciliation_finding").update();
        jdbc.sql("delete from reconciliation_run").update();
        jdbc.sql("delete from reconciliation_deal").update();
        checkpointRepository.deleteAll();
        node = new FakeEthNode();
        node.setLatestBlock(300);
        node.calls = data -> {
            String selector = data.substring(0, 10);
            if (selector.equals(selector("name"))) {
                nameReads.incrementAndGet();
            }
            return answers.getOrDefault(selector, "0x");
        };
        healthyPlatform();
        AppProperties app = new AppProperties(new AppProperties.Chain(node.url(), 10, null, null), null,
                dir.resolve("deployment-state.json").toString(), dir.resolve("implementations-state.json").toString(), null);
        HttpService stateHttp = new HttpService(node.url());
        stateWeb3j = Web3j.build(stateHttp);
        stateStore = new StateStore(app, new ChainClient(app, stateWeb3j, stateHttp));
        platformStore = new PlatformStore(app);
        store = new ReconcileStore(jdbc);
        checkpoints = new SyncCheckpointService(checkpointRepository);
        savePlatform(100L);
    }

    @AfterEach
    void tearDown() {
        if (web3j != null) {
            web3j.shutdown();
        }
        stateWeb3j.shutdown();
        node.close();
    }

    // ------------------------------------------------------------------ A: deals missing locally

    @Test
    void aDealCreatedByOurAdminThatIsNotSavedIsImportedWithoutAPrice() {
        factoryDeploys(TOKEN_A, REGISTRY_A, COMPLIANCE_A, 150, "0xd1", ADMIN);
        node.addChainLog(REGISTRY_A, List.of(TOPIC_REGISTERED, topic(INVESTOR), topic(OTHER)), "0x", 151, "0xd2", 0);
        answers.put(selector("name"), text("Bond A"));
        answers.put(selector("symbol"), text("BNDA"));
        answers.put(selector("getSupplyLimit", new Address(COMPLIANCE_A)), "0x" + word(5000));

        ReconcileService.Result result = service(props("flag", "chain-wins", "import")).run("MANUAL");

        assertThat(result.status()).isEqualTo("OK");
        assertThat(result.repaired()).isEqualTo(1);
        assertThat(stateStore.all()).singleElement().satisfies(deal -> {
            assertThat(deal.token()).isEqualTo(TOKEN_A);
            assertThat(deal.identityRegistry()).isEqualTo(REGISTRY_A);
            assertThat(deal.compliance()).isEqualTo(COMPLIANCE_A);
            assertThat(deal.tokenName()).isEqualTo("Bond A");
            assertThat(deal.tokenSymbol()).isEqualTo("BNDA");
            assertThat(deal.supplyLimit()).isEqualTo(5000);
            assertThat(deal.whitelisted()).containsExactly(INVESTOR);
            assertThat(deal.cashToken()).isEqualTo(CASH);
            assertThat(deal.pricePerBondRaw()).as("exists only in the backend").isNull();
        });
        assertThat(store.findings(ReconcileStore.RESOLVED)).extracting(Finding::type).contains("MISSING_LOCALLY");
    }

    @Test
    void findingsCanBeReadInPages() {
        store.raise(1, "TEST", "first", "INFO", "first");
        store.raise(1, "TEST", "second", "INFO", "second");
        store.raise(1, "TEST", "third", "INFO", "third");

        assertThat(store.findings(null, 2, 1))
                .extracting(Finding::subject)
                .containsExactly("second", "first");
    }

    @Test
    void aSecondRunReadsOnlyTheNewBlocksAndImportsNothingTwice() {
        factoryDeploys(TOKEN_A, REGISTRY_A, COMPLIANCE_A, 150, "0xd1", ADMIN);
        answers.put(selector("name"), text("Bond A"));
        answers.put(selector("symbol"), text("BNDA"));
        ReconcileService service = service(props("flag", "chain-wins", "import"));
        service.run("MANUAL");
        int callsAfterFirst = node.getLogsCalls;

        ReconcileService.Result second = service.run("SCHEDULED");

        assertThat(second.repaired()).isZero();
        assertThat(stateStore.all()).hasSize(1);
        assertThat(node.getLogsCalls).as("the head did not move: no logs to read").isEqualTo(callsAfterFirst);
        assertThat(checkpoints.lastProcessedBlock(ReconcileService.CHECKPOINT_KEY)).contains(300L);
    }

    @Test
    void aDealDeployedByAnotherRequesterIsNotImportedAndIsFlagged() {
        factoryDeploys(TOKEN_A, REGISTRY_A, COMPLIANCE_A, 150, "0xd1", OTHER);

        service(props("flag", "chain-wins", "import")).run("MANUAL");

        assertThat(stateStore.all()).isEmpty();
        assertThat(store.findings(ReconcileStore.OPEN)).singleElement().satisfies(finding -> {
            assertThat(finding.type()).isEqualTo("FOREIGN_DEAL");
            assertThat(finding.subject()).isEqualTo(TOKEN_A);
            assertThat(finding.severity()).isEqualTo("WARN");
        });
    }

    @Test
    void withTheReportOnlyPolicyAMissingDealIsFlaggedNotImported() {
        factoryDeploys(TOKEN_A, REGISTRY_A, COMPLIANCE_A, 150, "0xd1", ADMIN);

        service(props("flag", "chain-wins", "report-only")).run("MANUAL");

        assertThat(stateStore.all()).isEmpty();
        assertThat(store.findings(ReconcileStore.OPEN)).extracting(Finding::type).containsExactly("MISSING_LOCALLY");
    }

    @Test
    void anImportedDealCanBeUsedOnceItsPriceIsSet() {
        factoryDeploys(TOKEN_A, REGISTRY_A, COMPLIANCE_A, 150, "0xd1", ADMIN);
        answers.put(selector("name"), text("Bond A"));
        answers.put(selector("symbol"), text("BNDA"));
        ReconcileService service = service(props("flag", "chain-wins", "import"));
        service.run("MANUAL");

        DeploymentState priced = service.setPrice(TOKEN_A, new BigDecimal("99.9"));

        assertThat(priced.pricePerBondRaw()).isEqualTo(PRICE);
        assertThat(stateStore.all().getFirst().pricePerBondRaw()).isEqualTo(PRICE);
    }

    // ------------------------------------------------------------------ B: orphans

    @Test
    void aSavedDealWithoutCodeOnChainIsFlaggedAndKept() {
        stateStore.save(deal(TOKEN_B, REGISTRY_B, COMPLIANCE_B, "Bond B", "BNDB"));
        node.noCode.add(TOKEN_B);

        service(props("flag", "chain-wins", "import")).run("MANUAL");

        assertThat(stateStore.all()).hasSize(1);
        assertThat(store.findings(ReconcileStore.OPEN)).singleElement().satisfies(finding -> {
            assertThat(finding.type()).isEqualTo("ORPHAN");
            assertThat(finding.subject()).isEqualTo(TOKEN_B);
        });
    }

    @Test
    void theRemovePolicyDeletesAnOrphanAndIgnoreLeavesItAlone() {
        stateStore.save(deal(TOKEN_B, REGISTRY_B, COMPLIANCE_B, "Bond B", "BNDB"));
        node.noCode.add(TOKEN_B);

        service(props("ignore", "chain-wins", "import")).run("MANUAL");
        assertThat(stateStore.all()).hasSize(1);
        assertThat(store.findings(null)).isEmpty();

        service(props("remove", "chain-wins", "import")).run("MANUAL");
        assertThat(stateStore.all()).isEmpty();
        assertThat(store.findings(ReconcileStore.RESOLVED)).extracting(Finding::type).containsExactly("ORPHAN");
    }

    // ------------------------------------------------------------------ C: details

    @Test
    void aSavedDealThatDiffersFromTheEventTakesTheChainsValuesAndKeepsItsPrice() {
        stateStore.save(deal(TOKEN_A, "0x00000000000000000000000000000000000000ee", COMPLIANCE_A, "Bond A", "BNDA"));
        stateStore.save(deal(TOKEN_B, REGISTRY_B, COMPLIANCE_B, "Bond B", "BNDB")); // the latest deal must stay the latest
        factoryDeploys(TOKEN_A, REGISTRY_A, COMPLIANCE_A, 150, "0xd1", ADMIN);
        confirmB();

        service(props("flag", "chain-wins", "import")).run("MANUAL");

        assertThat(stateStore.all()).extracting(DeploymentState::token).containsExactly(TOKEN_A, TOKEN_B);
        assertThat(stateStore.all().getFirst().identityRegistry()).isEqualTo(REGISTRY_A);
        assertThat(stateStore.all().getFirst().pricePerBondRaw()).isEqualTo(PRICE);
        assertThat(store.findings(ReconcileStore.RESOLVED)).extracting(Finding::type).contains("DETAILS_MISMATCH");
    }

    @Test
    void withTheReportOnlyPolicyADifferenceIsFlaggedAndNothingChanges() {
        stateStore.save(deal(TOKEN_A, "0x00000000000000000000000000000000000000ee", COMPLIANCE_A, "Bond A", "BNDA"));
        factoryDeploys(TOKEN_A, REGISTRY_A, COMPLIANCE_A, 150, "0xd1", ADMIN);

        service(props("flag", "report-only", "import")).run("MANUAL");

        assertThat(stateStore.all().getFirst().identityRegistry()).isEqualTo("0x00000000000000000000000000000000000000ee");
        assertThat(store.findings(ReconcileStore.OPEN)).extracting(Finding::type).containsExactly("DETAILS_MISMATCH");
    }

    @Test
    void anUnknownSavedDealThatChecksOutIsConfirmedOnceAndNotReadAgain() {
        stateStore.save(deal(TOKEN_B, REGISTRY_B, COMPLIANCE_B, "Bond B", "BNDB"));
        confirmB();
        ReconcileService service = service(props("flag", "chain-wins", "import"));

        service.run("MANUAL");
        int readsAfterFirst = nameReads.get();
        service.run("SCHEDULED");

        assertThat(readsAfterFirst).isEqualTo(1);
        assertThat(nameReads.get()).as("confirmed: not read from the chain again").isEqualTo(readsAfterFirst);
        assertThat(store.deals()).extracting(ReconcileStore.ChainDeal::token).containsExactly(TOKEN_B);
        assertThat(store.findings(ReconcileStore.OPEN)).isEmpty();
    }

    // ------------------------------------------------------------------ D, E: platform and permissions

    @Test
    void wiringAndPermissionDriftIsFlaggedAndResolvedWhenItIsFixed() {
        answers.put(selector("owner"), address(OTHER));
        answers.put(selector("isDeployer", new Address(ADMIN)), bool(false));
        answers.put(selector("getPublicDeploymentStatus"), bool(true));
        ReconcileService service = service(props("flag", "chain-wins", "import"));

        service.run("MANUAL");

        assertThat(store.findings(ReconcileStore.OPEN)).extracting(f -> f.type() + ":" + f.subject()).containsExactlyInAnyOrder(
                "WIRING:factory.owner", "PERMISSION:admin-is-deployer", "PERMISSION:public-deployment");

        healthyPlatform();
        service.run("MANUAL");

        assertThat(store.findings(ReconcileStore.OPEN)).isEmpty();
        assertThat(store.findings(ReconcileStore.RESOLVED)).hasSize(3);
    }

    @Test
    void anAddedDeployerIsFlaggedAndClearedWhenItIsRemoved() {
        node.addChainLog(GATEWAY, List.of(TOPIC_DEPLOYER_ADDED, topic(OTHER)), "0x", 150, "0xe1", 0);
        ReconcileService service = service(props("flag", "chain-wins", "import"));

        service.run("MANUAL");

        assertThat(store.findings(ReconcileStore.OPEN)).singleElement().satisfies(finding -> {
            assertThat(finding.type()).isEqualTo("PERMISSION");
            assertThat(finding.subject()).isEqualTo("deployer:" + OTHER);
        });

        node.setLatestBlock(310);
        node.addChainLog(GATEWAY, List.of(TOPIC_DEPLOYER_REMOVED, topic(OTHER)), "0x", 305, "0xe2", 0);
        service.run("SCHEDULED");

        assertThat(store.findings(ReconcileStore.OPEN)).isEmpty();
    }

    @Test
    void aPastPublicDeploymentSwitchIsNotFlaggedWhenTheChainSaysItIsOffNow() {
        node.addChainLog(GATEWAY, List.of(TOPIC_PUBLIC, "0x" + word(1)), "0x", 150, "0xe1", 0); // switched on at block 150 ...
        // ... and off again later (the platform answers "off" now)

        service(props("flag", "chain-wins", "import")).run("MANUAL");

        assertThat(store.findings(ReconcileStore.OPEN)).isEmpty();
    }

    // ------------------------------------------------------------------ where the scan starts, and a lagging node

    @Test
    void withoutAStartBlockOnlyDealsCreatedFromNowAreFound() {
        factoryDeploys(TOKEN_A, REGISTRY_A, COMPLIANCE_A, 150, "0xd1", ADMIN); // before "now": not searched
        savePlatform(null);
        answers.put(selector("name"), text("Bond C"));
        answers.put(selector("symbol"), text("BNDC"));
        ReconcileService service = service(props("flag", "chain-wins", "import"));

        service.run("MANUAL");

        assertThat(stateStore.all()).isEmpty();
        assertThat(store.findings(ReconcileStore.OPEN)).extracting(Finding::type).containsExactly("NO_START_BLOCK");
        assertThat(store.lastRun()).get().extracting(ReconcileStore.Run::openFindings).as("INFO is not a warning").isEqualTo(0);
        assertThat(checkpoints.lastProcessedBlock(ReconcileService.CHECKPOINT_KEY)).contains(300L);

        node.setLatestBlock(310);
        factoryDeploys(TOKEN_B, REGISTRY_B, COMPLIANCE_B, 305, "0xd9", ADMIN);
        service.run("SCHEDULED");

        assertThat(stateStore.all()).extracting(DeploymentState::token).containsExactly(TOKEN_B);
    }

    @Test
    void aNodeBehindTheHeadDefersTheRunWithoutMovingTheCheckpoint() {
        node.getLogsError = "block range extends beyond current head block";

        ReconcileService.Result result = service(props("flag", "chain-wins", "import")).run("MANUAL");

        assertThat(result.status()).isEqualTo("DEFERRED");
        assertThat(checkpoints.lastProcessedBlock(ReconcileService.CHECKPOINT_KEY)).isEmpty();
    }

    @Test
    void aRunIsSkippedWhileAnotherOperationHoldsTheAdminWallet() {
        OperationGuard busy = new OperationGuard();
        busy.acquire();
        ReconcileService service = service(props("flag", "chain-wins", "import"), busy);

        ReconcileService.Result result = service.run("SCHEDULED");

        assertThat(result.status()).isEqualTo("SKIPPED");
        assertThat(store.lastRun()).isEmpty();
    }

    // ------------------------------------------------------------------ helpers

    private ReconcileService service(ReconcileProperties properties) {
        return service(properties, new OperationGuard());
    }

    private ReconcileService service(ReconcileProperties properties, OperationGuard guard) {
        if (web3j != null) {
            web3j.shutdown();
        }
        HttpService http = new HttpService(node.url());
        web3j = Web3j.build(http);
        AppProperties app = new AppProperties(new AppProperties.Chain(node.url(), 10, null, null), null, null, null, null);
        ChainClient chain = new ChainClient(app, web3j, http);
        RpcLogFetcher fetcher = new RpcLogFetcher(web3j);
        ChainReads reads = new ChainReads(chain);
        CashTokens cashTokens = mock(CashTokens.class);
        when(cashTokens.get(CASH)).thenReturn(new CashToken(CASH, "EURd", 6));
        return new ReconcileService(properties, chain, reads, fetcher, platformStore, stateStore, checkpoints, store,
                new DealImporter(reads, fetcher, properties), guard, cashTokens);
    }

    private static ReconcileProperties props(String orphan, String details, String missing) {
        return new ReconcileProperties(true, 3_600_000, 0, null, 99, orphan, details, missing);
    }

    private void savePlatform(Long factoryBlock) {
        PlatformContracts platform = new PlatformContracts();
        platform.admin = ADMIN;
        platform.trexFactory = FACTORY;
        platform.gateway = GATEWAY;
        platform.implementationAuthority = AUTHORITY;
        platform.idFactory = ID_FACTORY;
        platform.supplyLimitModule = SUPPLY_MODULE;
        platform.cashToken = CASH;
        platform.dvdManager = DVD;
        platform.factoryBlock = factoryBlock;
        platformStore.save(node.chainId, platform);
    }

    /** The platform as it should be: factory owned by the gateway, admin a deployer, public deployment off. */
    private void healthyPlatform() {
        answers.put(selector("owner"), address(GATEWAY));
        answers.put(selector("getFactory"), address(FACTORY));
        answers.put(selector("getImplementationAuthority"), address(AUTHORITY));
        answers.put(selector("getIdFactory"), address(ID_FACTORY));
        answers.put(selector("isDeployer", new Address(ADMIN)), bool(true));
        answers.put(selector("getPublicDeploymentStatus"), bool(false));
    }

    /** What token B answers when its details are looked up. */
    private void confirmB() {
        answers.put(selector("identityRegistry"), address(REGISTRY_B));
        answers.put(selector("compliance"), address(COMPLIANCE_B));
        answers.put(selector("name"), text("Bond B"));
        answers.put(selector("symbol"), text("BNDB"));
    }

    /** The two events of a deployment through the gateway: the factory's TREXSuiteDeployed and the gateway's request. */
    private void factoryDeploys(String token, String registry, String compliance, long block, String tx, String requester) {
        String other = word(0);
        node.addChainLog(FACTORY, List.of(TOPIC_DEPLOYED, topic(token), "0x" + "ab".repeat(32)),
                "0x" + word(registry) + other + other + other + word(compliance), block, tx, 0);
        node.addChainLog(GATEWAY, List.of(TOPIC_PROCESSED, topic(requester)), "0x" + word(ADMIN) + word(0), block, tx, 1);
    }

    private static DeploymentState deal(String token, String registry, String compliance, String name, String symbol) {
        return new DeploymentState(ADMIN, AUTHORITY, ID_FACTORY, FACTORY, GATEWAY, SUPPLY_MODULE, CASH, DVD, token, registry,
                compliance, name, symbol, 5000, PRICE, List.of(), List.of(), Instant.now());
    }

    private static String selector(String name, org.web3j.abi.datatypes.Type<?>... inputs) {
        return FunctionEncoder.encode(new Function(name, List.of(inputs), List.of())).substring(0, 10);
    }

    private static String word(long value) {
        String hex = Long.toHexString(value);
        return "0".repeat(64 - hex.length()) + hex;
    }

    private static String word(String address) {
        return "0".repeat(24) + address.substring(2);
    }

    private static String topic(String address) {
        return "0x" + word(address);
    }

    private static String address(String address) {
        return "0x" + word(address);
    }

    private static String bool(boolean value) {
        return "0x" + word(value ? 1 : 0);
    }

    private static String text(String value) {
        return "0x" + FunctionEncoder.encodeConstructor(List.of(new Utf8String(value)));
    }
}
