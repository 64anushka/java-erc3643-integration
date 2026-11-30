package bondpoc.chain;

import static bondpoc.chain.FakeEthNode.word;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import bondpoc.chain.contracts.DVDTransferManager;
import bondpoc.chain.contracts.MockCashToken;
import bondpoc.chain.contracts.Ownable;
import bondpoc.chain.contracts.TREXGateway;
import bondpoc.config.AppProperties;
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
import org.web3j.tx.gas.StaticGasProvider;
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

    private FakeEthNode node;
    private TxSigner signer;
    private Contracts contracts;
    private Web3j web3j;

    @BeforeEach
    void setUp() throws Exception {
        node = new FakeEthNode();
        signer = new PrivateKeyTxSigner(Numeric.toHexStringWithPrefixZeroPadded(Keys.createEcKeyPair().getPrivateKey(), 64));
        HttpService http = new HttpService(node.url());
        web3j = Web3j.build(http);
        ChainClient chain = new ChainClient(new AppProperties(new AppProperties.Chain(node.url(), 10), null, null, null, null), web3j, http);
        contracts = new Contracts(web3j, new SignerTransactionManager(chain, web3j, () -> signer),
                new StaticGasProvider(BigInteger.ZERO, BigInteger.ZERO), chain);
    }

    @AfterEach
    void tearDown() {
        web3j.shutdown();
        node.close();
    }

    @Test
    void deploysWithTheSignerAndReturnsTheNewAddress() throws Exception {
        TxResult deployed = contracts.deploy("MockCashToken", (w, tm, gas) -> MockCashToken.deploy(w, tm, gas, signer.address()));

        SignedRawTransaction tx = node.sent.get(0);
        assertThat(tx.getFrom()).isEqualToIgnoringCase(signer.address());
        assertThat(tx.getNonce()).isZero();
        assertThat(tx.getData()).isEqualToIgnoringCase(Numeric.cleanHexPrefix(MockCashToken.BINARY)
                + word(Numeric.cleanHexPrefix(signer.address()).toLowerCase()));
        assertThat(tx.getTransaction()).isInstanceOfSatisfying(Transaction1559.class,
                t -> assertThat(t.getChainId()).isEqualTo(FakeEthNode.CHAIN_ID));
        assertThat(tx.getGasLimit()).as("estimate + 25%").isEqualTo(BigInteger.valueOf(FakeEthNode.GAS_ESTIMATE * 125 / 100));
        assertThat(deployed.label()).isEqualTo("deploy MockCashToken");
        assertThat(deployed.contractAddress()).isEqualToIgnoringCase(ContractUtils.generateContractAddress(signer.address(), BigInteger.ZERO));
    }

    @Test
    void sendsCallsWithIncreasingNoncesAndReadsResults() {
        String token = contracts.deploy("MockCashToken", (w, tm, gas) -> MockCashToken.deploy(w, tm, gas, signer.address())).contractAddress();
        MockCashToken cash = contracts.load(MockCashToken::load, token);

        TxResult mint = contracts.send("mint", cash.mint(INVESTOR, BigInteger.valueOf(500)));

        SignedRawTransaction tx = node.sent.get(1);
        assertThat(tx.getNonce()).isOne();
        assertThat(tx.getTo()).isEqualToIgnoringCase(token);
        assertThat("0x" + tx.getData()).isEqualTo(cash.mint(INVESTOR, BigInteger.valueOf(500)).encodeFunctionCall());
        assertThat(mint.blockNumber()).isNotNull();

        node.calls = data -> data.startsWith("0x8da5cb5b") ? "0x" + word(Numeric.cleanHexPrefix(signer.address()))  // owner()
                : data.startsWith("0x70a08231") ? "0x" + word("1f4")                                                // balanceOf() = 500
                : "0x";
        assertThat(contracts.call(contracts.load(Ownable::load, token).owner())).isEqualToIgnoringCase(signer.address());
        assertThat(contracts.call(cash.balanceOf(INVESTOR))).isEqualTo(BigInteger.valueOf(500));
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
        assertThat(Numeric.toHexString(events.get(0).transferID)).isEqualTo(TRANSFER_ID);
    }

    @Test
    void aRevertedTransactionNamesTheCallAndTheNextOneUsesTheNextNonce() {
        DVDTransferManager dvd = contracts.load(DVDTransferManager::load, DVD);
        node.revertNext = true;

        assertThatThrownBy(() -> contracts.send("dvd.takeDVDTransfer", dvd.takeDVDTransfer(Numeric.hexStringToByteArray(TRANSFER_ID))))
                .isInstanceOf(ChainException.class)
                .hasMessageStartingWith("dvd.takeDVDTransfer reverted on-chain");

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
    void aCallThatWouldRevertIsNotSent() {
        node.revertingAddress = DVD;

        assertThatThrownBy(() -> contracts.send("gateway.addDeployer", contracts.load(TREXGateway::load, DVD).addDeployer(INVESTOR)))
                .isInstanceOf(ChainException.class)
                .hasMessageStartingWith("gateway.addDeployer: ")
                .hasMessageContaining("would fail (gas estimation)");
        assertThat(node.sent).isEmpty();
    }
}
