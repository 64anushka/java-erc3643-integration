package bondpoc.chain;

import static org.assertj.core.api.Assertions.assertThat;

import bondpoc.chain.contracts.ClaimTopicsRegistry;
import bondpoc.chain.contracts.DVDTransferManager;
import bondpoc.chain.contracts.IdFactory;
import bondpoc.chain.contracts.Identity;
import bondpoc.chain.contracts.IdentityRegistry;
import bondpoc.chain.contracts.IdentityRegistryStorage;
import bondpoc.chain.contracts.ImplementationAuthority;
import bondpoc.chain.contracts.MockCashToken;
import bondpoc.chain.contracts.ModularCompliance;
import bondpoc.chain.contracts.ModuleProxy;
import bondpoc.chain.contracts.Ownable;
import bondpoc.chain.contracts.SupplyLimitModule;
import bondpoc.chain.contracts.TREXFactory;
import bondpoc.chain.contracts.TREXGateway;
import bondpoc.chain.contracts.TREXImplementationAuthority;
import bondpoc.chain.contracts.Token;
import bondpoc.chain.contracts.TrustedIssuersRegistry;
import bondpoc.config.AppProperties;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.web3j.abi.EventEncoder;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.DynamicArray;
import org.web3j.abi.datatypes.DynamicBytes;
import org.web3j.abi.datatypes.DynamicStruct;
import org.web3j.abi.datatypes.StaticStruct;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.Bytes32;
import org.web3j.abi.datatypes.generated.Uint16;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.abi.datatypes.generated.Uint8;
import org.web3j.crypto.Hash;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.http.HttpService;
import org.web3j.tx.TransactionManager;
import org.web3j.utils.Numeric;

/**
 * The calldata the wrappers produce, compared with an independent encoding from the Solidity signature strings
 * (how the backend encoded calls before it used the generated wrappers). Needs no node: encoding is offline.
 */
class ContractEncodingTest {
    private static final String A = "0x1111111111111111111111111111111111111111";
    private static final String B = "0x2222222222222222222222222222222222222222";
    private static final String C = "0x3333333333333333333333333333333333333333";
    private static final String D = "0x4444444444444444444444444444444444444444";
    private static final String E = "0x5555555555555555555555555555555555555555";
    private static final String F = "0x6666666666666666666666666666666666666666";
    private static final BigInteger AMOUNT = new BigInteger("123456789000");
    private static final byte[] TRANSFER_ID = Numeric.hexStringToByteArray("0x" + "ab".repeat(32));

    private final Contracts contracts = offlineContracts();

    @Test
    void deployTrexSuiteMatchesTheHandWrittenSignature() {
        String setSupplyLimit = encode("setSupplyLimit(uint256)", new Uint256(1_000_000));
        String expected = encode("deployTREXSuite((address,string,string,uint8,address,address,address[],address[],address[],bytes[]),"
                        + "(uint256[],address[],uint256[][]))",
                new DynamicStruct(new Address(A), new Utf8String("Bond 2030"), new Utf8String("BND30"), new Uint8(0),
                        new Address(Contracts.ZERO_ADDRESS), new Address(Contracts.ZERO_ADDRESS),
                        addresses(A), addresses(A), addresses(B),
                        new DynamicArray<>(DynamicBytes.class, List.of(new DynamicBytes(Numeric.hexStringToByteArray(setSupplyLimit))))),
                new DynamicStruct(
                        new DynamicArray<>(Uint256.class, List.of()),
                        new DynamicArray<>(Address.class, List.of()),
                        new DynamicArray<>(DynamicArray.class, Collections.<DynamicArray>emptyList())));

        String fromWrappers = contracts.load(SupplyLimitModule::load, B).setSupplyLimit(BigInteger.valueOf(1_000_000)).encodeFunctionCall();
        String actual = TREXGateway.encodeDeployTREXSuite(
                new TREXGateway.TokenDetails(A, "Bond 2030", "BND30", 0, Contracts.ZERO_ADDRESS, Contracts.ZERO_ADDRESS,
                        List.of(A), List.of(A), List.of(B), List.of(Numeric.hexStringToByteArray(fromWrappers))),
                TREXGateway.ClaimDetails.none());

        assertThat(actual).isEqualTo(expected).startsWith("0xc8eebfcc");
    }

    @Test
    void platformCallsMatch() {
        assertThat(contracts.load(TREXImplementationAuthority::load, A).addAndUseTREXVersion(
                new TREXImplementationAuthority.Version(BigInteger.ONE, BigInteger.ZERO, BigInteger.ZERO),
                new TREXImplementationAuthority.TREXContracts(A, B, C, D, E, F)).encodeFunctionCall())
                .isEqualTo(encode("addAndUseTREXVersion((uint8,uint8,uint8),(address,address,address,address,address,address))",
                        new StaticStruct(new Uint8(1), new Uint8(0), new Uint8(0)),
                        new StaticStruct(new Address(A), new Address(B), new Address(C), new Address(D), new Address(E), new Address(F))));
        assertThat(contracts.load(IdFactory::load, A).addTokenFactory(B).encodeFunctionCall())
                .isEqualTo(encode("addTokenFactory(address)", new Address(B)));
        assertThat(contracts.load(Ownable::load, A).transferOwnership(B).encodeFunctionCall())
                .isEqualTo(encode("transferOwnership(address)", new Address(B)));
        assertThat(contracts.load(Ownable::load, A).owner().encodeFunctionCall()).isEqualTo(encode("owner()"));
        assertThat(contracts.load(TREXGateway::load, A).addDeployer(B).encodeFunctionCall())
                .isEqualTo(encode("addDeployer(address)", new Address(B)));
        assertThat(contracts.load(TREXGateway::load, A).isDeployer(B).encodeFunctionCall())
                .isEqualTo(encode("isDeployer(address)", new Address(B)));
        assertThat(contracts.load(TREXGateway::load, A).getFactory().encodeFunctionCall()).isEqualTo(encode("getFactory()"));
        String salt = A.toLowerCase() + "Bond 2030";
        assertThat(contracts.load(TREXFactory::load, A).getToken(salt).encodeFunctionCall())
                .isEqualTo(encode("getToken(string)", new Utf8String(salt)));
        assertThat(contracts.load(TREXFactory::load, A).getImplementationAuthority().encodeFunctionCall())
                .isEqualTo(encode("getImplementationAuthority()"));
        assertThat(contracts.load(TREXFactory::load, A).getIdFactory().encodeFunctionCall()).isEqualTo(encode("getIdFactory()"));
        assertThat(contracts.load(SupplyLimitModule::load, A).initialize().encodeFunctionCall()).isEqualTo(encode("initialize()"));
    }

    @Test
    void dealAndTokenCallsMatch() {
        List<String> wallets = List.of(A, B, C);
        assertThat(contracts.load(IdentityRegistry::load, A)
                .batchRegisterIdentity(wallets, wallets, Collections.nCopies(3, BigInteger.ZERO)).encodeFunctionCall())
                .isEqualTo(encode("batchRegisterIdentity(address[],address[],uint16[])", addresses(A, B, C), addresses(A, B, C),
                        new DynamicArray<>(Uint16.class, Collections.nCopies(3, new Uint16(0)))));
        assertThat(contracts.load(IdentityRegistry::load, A).contains(B).encodeFunctionCall())
                .isEqualTo(encode("contains(address)", new Address(B)));

        for (String token : List.of("bond", "cash")) {
            var mint = token.equals("bond") ? contracts.load(Token::load, D).mint(C, AMOUNT) : contracts.load(MockCashToken::load, D).mint(C, AMOUNT);
            var approve = token.equals("bond") ? contracts.load(Token::load, D).approve(C, AMOUNT) : contracts.load(MockCashToken::load, D).approve(C, AMOUNT);
            var balanceOf = token.equals("bond") ? contracts.load(Token::load, D).balanceOf(C) : contracts.load(MockCashToken::load, D).balanceOf(C);
            var allowance = token.equals("bond") ? contracts.load(Token::load, D).allowance(C, E) : contracts.load(MockCashToken::load, D).allowance(C, E);
            assertThat(mint.encodeFunctionCall()).isEqualTo(encode("mint(address,uint256)", new Address(C), new Uint256(AMOUNT)));
            assertThat(approve.encodeFunctionCall()).isEqualTo(encode("approve(address,uint256)", new Address(C), new Uint256(AMOUNT)));
            assertThat(balanceOf.encodeFunctionCall()).isEqualTo(encode("balanceOf(address)", new Address(C)));
            assertThat(allowance.encodeFunctionCall()).isEqualTo(encode("allowance(address,address)", new Address(C), new Address(E)));
        }
        Token bond = contracts.load(Token::load, D);
        assertThat(bond.paused().encodeFunctionCall()).isEqualTo(encode("paused()"));
        assertThat(bond.unpause().encodeFunctionCall()).isEqualTo(encode("unpause()"));
        assertThat(bond.identityRegistry().encodeFunctionCall()).isEqualTo(encode("identityRegistry()"));
        assertThat(bond.compliance().encodeFunctionCall()).isEqualTo(encode("compliance()"));
    }

    @Test
    void settlementCallsAndEventMatch() {
        DVDTransferManager dvd = contracts.load(DVDTransferManager::load, D);
        assertThat(dvd.initiateDVDTransfer(A, BigInteger.TEN, B, C, AMOUNT).encodeFunctionCall())
                .isEqualTo(encode("initiateDVDTransfer(address,uint256,address,address,uint256)",
                        new Address(A), new Uint256(BigInteger.TEN), new Address(B), new Address(C), new Uint256(AMOUNT)));
        assertThat(dvd.takeDVDTransfer(TRANSFER_ID).encodeFunctionCall())
                .isEqualTo(encode("takeDVDTransfer(bytes32)", new Bytes32(TRANSFER_ID)));
        assertThat(dvd.cancelDVDTransfer(TRANSFER_ID).encodeFunctionCall())
                .isEqualTo(encode("cancelDVDTransfer(bytes32)", new Bytes32(TRANSFER_ID)));
        assertThat(EventEncoder.encode(DVDTransferManager.DVDTRANSFERINITIATED_EVENT))
                .isEqualTo(keccak("DVDTransferInitiated(bytes32,address,address,uint256,address,address,uint256)"));
    }

    @Test
    void generatedBytecodeIsTheBundledArtifact() {
        ArtifactStore artifacts = new ArtifactStore();
        Map.ofEntries(
                Map.entry("Token", Token.BINARY), Map.entry("ClaimTopicsRegistry", ClaimTopicsRegistry.BINARY),
                Map.entry("TrustedIssuersRegistry", TrustedIssuersRegistry.BINARY),
                Map.entry("IdentityRegistryStorage", IdentityRegistryStorage.BINARY),
                Map.entry("IdentityRegistry", IdentityRegistry.BINARY), Map.entry("ModularCompliance", ModularCompliance.BINARY),
                Map.entry("TREXImplementationAuthority", TREXImplementationAuthority.BINARY),
                Map.entry("SupplyLimitModule", SupplyLimitModule.BINARY), Map.entry("ModuleProxy", ModuleProxy.BINARY),
                Map.entry("MockCashToken", MockCashToken.BINARY), Map.entry("DVDTransferManager", DVDTransferManager.BINARY)
        ).forEach((name, binary) -> assertThat(binary).as(name).isEqualTo(artifacts.trex(name)));
        assertThat(Identity.BINARY).isEqualTo(artifacts.onchainId("Identity"));
        assertThat(ImplementationAuthority.BINARY).isEqualTo(artifacts.onchainId("ImplementationAuthority"));
        assertThat(IdFactory.BINARY).isEqualTo(artifacts.onchainId("IdFactory"));
    }

    // ------------------------------------------------------------------ independent reference encoding

    private static String encode(String signature, Type<?>... args) {
        return keccak(signature).substring(0, 10) + FunctionEncoder.encodeConstructor(Arrays.<Type>asList(args));
    }

    private static String keccak(String text) {
        return Numeric.toHexString(Hash.sha3(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static DynamicArray<Address> addresses(String... addresses) {
        return new DynamicArray<>(Address.class, Arrays.stream(addresses).map(Address::new).toList());
    }

    /** Contracts whose transaction manager never sends anything: only encodeFunctionCall() is used here. */
    private static Contracts offlineContracts() {
        HttpService http = new HttpService("http://127.0.0.1:1");
        Web3j web3j = Web3j.build(http);
        ChainClient chain = new ChainClient(new AppProperties(new AppProperties.Chain("http://127.0.0.1:1", 5, null, null), null, null, null, null), web3j, http);
        ChainAwareGasProvider gas = new ChainAwareGasProvider(chain, web3j, new AppProperties.Gas("dynamic", List.of(), BigDecimal.ONE, BigDecimal.TEN, 25, 0, BigDecimal.ONE));
        TransactionManager tm = new SignerTransactionManager(chain, web3j, () -> {
            throw new IllegalStateException("offline");
        }, gas);
        return new Contracts(web3j, tm, gas, chain);
    }
}
