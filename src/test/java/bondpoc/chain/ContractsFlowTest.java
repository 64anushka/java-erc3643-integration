package bondpoc.chain;

import static bondpoc.chain.FakeEthNode.word;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import bondpoc.chain.contracts.DVDTransferManager;
import bondpoc.chain.contracts.ERC20;
import bondpoc.chain.contracts.MockCashToken;
import bondpoc.chain.contracts.Ownable;
import bondpoc.chain.contracts.TREXGateway;
import bondpoc.config.AppProperties;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.web3j.crypto.ContractUtils;
import org.web3j.crypto.Hash;
import org.web3j.crypto.Keys;
import org.web3j.crypto.SignedRawTransaction;
import org.web3j.crypto.transaction.type.Transaction1559;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.http.HttpService;
import org.web3j.utils.Numeric;

/**
 * Wrapper -> {@link SignerTransactionManager} -> {@link ChainClient} -> signed raw transaction, against
 * {@link FakeEthNode}: checks what actually reaches the node (signer, nonce, target, calldata, gas) and what the
 * services get back.
 */
class ContractsFlowTest {
    private static final String INVESTOR = "0x00000000000000000000000000000000000000a1";
    private static final String DVD = "0x00000000000000000000000000000000000000d1";
    private static final String TRANSFER_ID = "0x" + "ab".repeat(32);

    private static final BigInteger GWEI = BigInteger.TEN.pow(9);
    private static final BigInteger PRIORITY_FEE = new BigInteger("1500000000"); // the configured 1.5 gwei (static gas)
    private static final BigInteger NODE_TIP = GWEI;                              // FakeEthNode's eth_maxPriorityFeePerGas
    private static final BigInteger BASE_FEE = GWEI.multiply(BigInteger.TWO);    // FakeEthNode's base fee

    private FakeEthNode node;
    private TxSigner signer;
    private Contracts contracts;
    private ChainAwareGasProvider gasProvider;
    private ChainClient chain;
    private Web3j web3j;

    @BeforeEach
    void setUp() throws Exception {
        node = new FakeEthNode();
        signer = new PrivateKeyTxSigner(Numeric.toHexStringWithPrefixZeroPadded(Keys.createEcKeyPair().getPrivateKey(), 64));
        contracts = contracts(gas("auto", 25));
    }

    @AfterEach
    void tearDown() {
        web3j.shutdown();
        node.close();
    }

    /** app.chain.gas as in application.yml, with a priority fee of 1.5 gwei. */
    private static AppProperties.Gas gas(String strategy, int gasLimitBufferPercent) {
        return gas(strategy, new BigDecimal("100"), gasLimitBufferPercent);
    }

    private static AppProperties.Gas gas(String strategy, BigDecimal dynamicMaxFeeGwei, int gasLimitBufferPercent) {
        return new AppProperties.Gas(strategy, List.of(1337L, 31337L), new BigDecimal("1.5"), dynamicMaxFeeGwei,
                gasLimitBufferPercent, 15_000_000, new BigDecimal("20"));
    }

    /** Contracts wired like Web3Config does. */
    private Contracts contracts(AppProperties.Gas gas) {
        return contracts(gas, 10);
    }

    private Contracts contracts(AppProperties.Gas gas, long receiptTimeoutSeconds) {
        if (web3j != null) {
            web3j.shutdown();
        }
        HttpService http = new HttpService(node.url());
        web3j = Web3j.build(http);
        chain = new ChainClient(new AppProperties(new AppProperties.Chain(node.url(), receiptTimeoutSeconds, null, gas), null, null, null, null), web3j, http);
        gasProvider = new ChainAwareGasProvider(chain, web3j, gas);
        return new Contracts(web3j, new SignerTransactionManager(chain, web3j, () -> signer, gasProvider), gasProvider, chain);
    }

    private TxResult deployCashToken() {
        return contracts.deploy("MockCashToken", (w, tm, gas) -> MockCashToken.deploy(w, tm, gas, signer.address()));
    }

    private static Transaction1559 fees(SignedRawTransaction tx) {
        return (Transaction1559) tx.getTransaction();
    }

    // ------------------------------------------------------------------ gas strategy

    @Test
    void aPublicChainGetsDynamicGas() {
        deployCashToken(); // the fake node reports a public chain id

        SignedRawTransaction tx = node.sent.getFirst();
        assertThat(node.estimateGasCalls).isEqualTo(1);
        assertThat(tx.getGasLimit()).as("estimate + 25%").isEqualTo(BigInteger.valueOf(FakeEthNode.GAS_ESTIMATE * 125 / 100));
        assertThat(fees(tx).getMaxPriorityFeePerGas()).as("the node's priority fee").isEqualTo(NODE_TIP);
        assertThat(fees(tx).getMaxFeePerGas()).as("2 x base fee + node tip").isEqualTo(BASE_FEE.multiply(BigInteger.TWO).add(NODE_TIP));
    }

    @Test
    void theDynamicGasLimitBufferIsConfigurable() {
        contracts = contracts(gas("dynamic", 10));

        deployCashToken();

        SignedRawTransaction tx = node.sent.getFirst();
        assertThat(tx.getGasLimit()).as("estimate + 10%").isEqualTo(BigInteger.valueOf(FakeEthNode.GAS_ESTIMATE * 110 / 100));
    }

    @Test
    void theDynamicFeesAreCappedAgainstSpikes() {
        contracts = contracts(gas("dynamic", new BigDecimal("3"), 25)); // cap 3 gwei; the node asks 2 x 2 + 1 = 5 gwei

        deployCashToken();

        SignedRawTransaction tx = node.sent.get(0);
        assertThat(fees(tx).getMaxFeePerGas()).as("capped").isEqualTo(GWEI.multiply(BigInteger.valueOf(3)));
        assertThat(fees(tx).getMaxPriorityFeePerGas()).isEqualTo(NODE_TIP);
    }

    @Test
    void aLocalChainGetsStaticGasWithoutEstimating() {
        node.chainId = 31337; // Hardhat

        deployCashToken();
        contracts.send("mint", contracts.load(MockCashToken::load, INVESTOR).mint(INVESTOR, BigInteger.ONE));

        assertThat(node.estimateGasCalls).isZero();
        for (SignedRawTransaction tx : node.sent) {
            assertThat(tx.getGasLimit()).isEqualTo(BigInteger.valueOf(15_000_000));
            assertThat(fees(tx).getMaxPriorityFeePerGas()).isEqualTo(PRIORITY_FEE);
            assertThat(fees(tx).getMaxFeePerGas()).isEqualTo(GWEI.multiply(BigInteger.valueOf(20)));
            assertThat(fees(tx).getChainId()).isEqualTo(31337);
        }
    }

    @Test
    void anUnsignedInvestorTransactionGetsItsGasFromTheGasProvider() {
        var unsigned = chain.buildUnsignedTransaction(INVESTOR, DVD, "0x095ea7b3", "approve",
                gasProvider.forTransaction(INVESTOR, DVD, "0x095ea7b3"));

        assertThat(Numeric.toBigInt(unsigned.gas())).isEqualTo(BigInteger.valueOf(FakeEthNode.GAS_ESTIMATE * 125 / 100));
        assertThat(Numeric.toBigInt(unsigned.maxPriorityFeePerGas())).isEqualTo(NODE_TIP);
        assertThat(Numeric.toBigInt(unsigned.maxFeePerGas())).isEqualTo(BASE_FEE.multiply(BigInteger.TWO).add(NODE_TIP));
        assertThat(node.sent).as("built, not sent").isEmpty();
    }

    @Test
    void theStrategyCanBeForced() {
        contracts = contracts(gas("static", 25)); // static although the node reports a public chain

        deployCashToken();

        assertThat(node.estimateGasCalls).isZero();
        assertThat(node.sent.getFirst().getGasLimit()).isEqualTo(BigInteger.valueOf(15_000_000));
    }

    @Test
    void theHandWrittenDeployTrexSuiteUsesTheSameGasProvider() {
        node.chainId = 1337;
        var tokenDetails = new TREXGateway.TokenDetails(signer.address(), "Bond", "BND", 0, Contracts.ZERO_ADDRESS,
                Contracts.ZERO_ADDRESS, List.of(signer.address()), List.of(signer.address()), List.of(DVD), List.of(new byte[] {1}));

        contracts.send("gateway.deployTREXSuite", contracts.load(TREXGateway::load, DVD)
                .deployTREXSuite(tokenDetails, TREXGateway.ClaimDetails.none()));

        assertThat(node.sent.getFirst().getGasLimit()).isEqualTo(BigInteger.valueOf(15_000_000));
        assertThat(fees(node.sent.getFirst()).getMaxFeePerGas()).isEqualTo(GWEI.multiply(BigInteger.valueOf(20)));
    }

    // ------------------------------------------------------------------ transactions and reads

    @Test
    void deploysWithTheSignerAndReturnsTheNewAddress() throws Exception {
        TxResult deployed = deployCashToken();

        SignedRawTransaction tx = node.sent.getFirst();
        assertThat(tx.getFrom()).isEqualToIgnoringCase(signer.address());
        assertThat(tx.getNonce()).isZero();
        assertThat(tx.getData()).isEqualToIgnoringCase(Numeric.cleanHexPrefix(MockCashToken.BINARY)
                + word(Numeric.cleanHexPrefix(signer.address()).toLowerCase()));
        assertThat(fees(tx).getChainId()).isEqualTo(FakeEthNode.PUBLIC_CHAIN_ID);
        assertThat(deployed.label()).isEqualTo("deploy MockCashToken");
        assertThat(deployed.contractAddress()).isEqualToIgnoringCase(ContractUtils.generateContractAddress(signer.address(), BigInteger.ZERO));
    }

    @Test
    void sendsCallsWithIncreasingNoncesAndReadsResults() {
        String token = deployCashToken().contractAddress();
        ERC20 cash = contracts.load(ERC20::load, token);
        MockCashToken mockCash = contracts.load(MockCashToken::load, token);

        TxResult mint = contracts.send("mint", mockCash.mint(INVESTOR, BigInteger.valueOf(500)));

        SignedRawTransaction tx = node.sent.get(1);
        assertThat(tx.getNonce()).isOne();
        assertThat(tx.getTo()).isEqualToIgnoringCase(token);
        assertThat("0x" + tx.getData()).isEqualTo(mockCash.mint(INVESTOR, BigInteger.valueOf(500)).encodeFunctionCall());
        assertThat(mint.blockNumber()).isNotNull();

        node.calls = data -> data.startsWith("0x8da5cb5b") ? "0x" + word(Numeric.cleanHexPrefix(signer.address()))  // owner()
                : data.startsWith("0x70a08231") ? "0x" + word("1f4")                                                // balanceOf() = 500
                : "0x";
        assertThat(contracts.call(contracts.load(Ownable::load, token).owner())).isEqualToIgnoringCase(signer.address());
        assertThat(contracts.call(cash.balanceOf(INVESTOR))).isEqualTo(BigInteger.valueOf(500));
    }

    @Test
    void readsTheCashTokensDecimalsAndSymbolFromTheContractOnce() {
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        String usdx = word(Long.toHexString(4)) + "55534458" + "0".repeat(56); // ABI string "USDX"
        node.calls = data -> {
            reads.incrementAndGet();
            return data.startsWith("0x313ce567") ? "0x" + word("12")                    // decimals() = 18
                    : data.startsWith("0x95d89b41") ? "0x" + word("20") + usdx          // symbol()
                    : "0x";
        };
        CashTokens cashTokens = new CashTokens(contracts);

        CashToken token = cashTokens.get(INVESTOR);
        cashTokens.get(INVESTOR.toUpperCase().replace("0X", "0x")); // same token, other spelling: from the cache

        assertThat(token.decimals()).isEqualTo(18);
        assertThat(token.symbol()).isEqualTo("USDX");
        assertThat(token.toRaw(new BigDecimal("1.5"))).isEqualTo(new BigInteger("1500000000000000000"));
        assertThat(reads.get()).as("decimals() and symbol() read once").isEqualTo(2);
    }

    @Test
    void readsTheTransferIdFromTheDvdEvent() {
        String topic = Numeric.toHexString(Hash.sha3(
                "DVDTransferInitiated(bytes32,address,address,uint256,address,address,uint256)".getBytes(StandardCharsets.UTF_8)));
        node.logs = tx -> List.of(node.log(DVD, List.of(topic, TRANSFER_ID, "0x" + word("a1"), "0x" + word("a2")),
                "0x" + word("c1") + word("a") + word("c2") + word("2a")));

        var receipt = contracts.receipt("dvd.initiateDVDTransfer", contracts.load(DVDTransferManager::load, DVD)
                .initiateDVDTransfer(INVESTOR, BigInteger.TEN, INVESTOR, INVESTOR, BigInteger.valueOf(42)));

        var events = DVDTransferManager.getDVDTransferInitiatedEvents(receipt);
        assertThat(events).hasSize(1);
        assertThat(Numeric.toHexString(events.getFirst().transferID)).isEqualTo(TRANSFER_ID);
    }

    @Test
    void aRevertedTransactionNamesTheCallAndTheNextOneUsesTheNextNonce() {
        DVDTransferManager dvd = contracts.load(DVDTransferManager::load, DVD);
        node.revertNext = true;

        assertThatThrownBy(() -> contracts.send("dvd.takeDVDTransfer", dvd.takeDVDTransfer(Numeric.hexStringToByteArray(TRANSFER_ID))))
                .isInstanceOf(ChainException.class)
                .hasMessageStartingWith("dvd.takeDVDTransfer reverted on-chain transaction");

        // the hand-written deployTREXSuite path (ManagedTransaction.send) after the mined revert
        var tokenDetails = new TREXGateway.TokenDetails(signer.address(), "Bond", "BND", 0, Contracts.ZERO_ADDRESS,
                Contracts.ZERO_ADDRESS, List.of(signer.address()), List.of(signer.address()), List.of(DVD), List.of(new byte[] {1}));
        contracts.send("gateway.deployTREXSuite", contracts.load(TREXGateway::load, DVD)
                .deployTREXSuite(tokenDetails, TREXGateway.ClaimDetails.none()));

        assertThat(node.sent.get(1).getNonce()).isOne();
        assertThat("0x" + node.sent.get(1).getData())
                .isEqualTo(TREXGateway.encodeDeployTREXSuite(tokenDetails, TREXGateway.ClaimDetails.none()));
    }

    @Test
    void aTransactionWithoutAReceiptInTimeIsReportedAsSentNotAsFailed() {
        contracts = contracts(gas("auto", 25), 0); // no time to wait for the receipt
        DVDTransferManager dvd = contracts.load(DVDTransferManager::load, DVD);

        assertThatThrownBy(() -> contracts.send("dvd.takeDVDTransfer", dvd.takeDVDTransfer(Numeric.hexStringToByteArray(TRANSFER_ID))))
                .isInstanceOfSatisfying(TxOutcomeUnknownException.class, e -> {
                    assertThat(e).hasMessageStartingWith("dvd.takeDVDTransfer: ").hasMessageContaining("may still be mined");
                    assertThat(e.hash()).startsWith("0x");
                });
        assertThat(node.sent).hasSize(1);
    }

    @Test
    void aCallThatWouldRevertIsNotSent() {
        node.revertingAddress = DVD;

        assertThatThrownBy(() -> contracts.send("gateway.addDeployer", contracts.load(TREXGateway::load, DVD).addDeployer(INVESTOR)))
                .isInstanceOf(ChainException.class)
                .hasMessageStartingWith("gateway.addDeployer: ")
                .hasMessageContaining("would fail (gas estimation)");
        assertThat(node.sent).isEmpty();
    }
}
