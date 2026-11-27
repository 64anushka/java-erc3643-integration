package bondpoc.chain;

import static bondpoc.chain.Abi.addr;
import static bondpoc.chain.Abi.addressArray;
import static bondpoc.chain.Abi.bool;
import static bondpoc.chain.Abi.bytes;
import static bondpoc.chain.Abi.u256;

import bondpoc.model.PlatformContracts;
import java.math.BigInteger;
import java.util.List;
import org.springframework.stereotype.Component;
import org.web3j.abi.datatypes.DynamicStruct;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.generated.Bytes32;
import org.web3j.crypto.Keys;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.utils.Numeric;

/**
 * One Java method per smart-contract function the backend uses.
 *
 * <p>Services pass plain Java values (addresses as strings, amounts as BigInteger). Function signatures, ABI
 * encoding and bytecode loading stay inside this class, so no service needs to know about web3j.
 *
 * <ul>
 *   <li>Write methods send a transaction, wait until it is mined and return the {@link TxResult}
 *       (for a deployment, {@link TxResult#contractAddress()} is the new contract).</li>
 *   <li>Read methods ({@code get...}, {@code is...}, {@code balanceOf}, ...) are free eth_calls.</li>
 * </ul>
 */
@Component
public class ContractClient {
    public static final String ZERO_ADDRESS = "0x0000000000000000000000000000000000000000";

    /** The six T-REX implementation contracts deployed in step 1. */
    public static final List<String> TREX_IMPLEMENTATION_CONTRACTS = List.of(
            "Token", "ClaimTopicsRegistry", "TrustedIssuersRegistry", "IdentityRegistryStorage", "IdentityRegistry", "ModularCompliance");

    private static final String DVD_TRANSFER_INITIATED_EVENT =
            "DVDTransferInitiated(bytes32,address,address,uint256,address,address,uint256)";

    private final ChainClient chainClient;
    private final ArtifactStore artifactStore;

    public ContractClient(ChainClient chainClient, ArtifactStore artifactStore) {
        this.chainClient = chainClient;
        this.artifactStore = artifactStore;
    }

    /** Settings of a new deal, deployed through TREXGateway.deployTREXSuite. */
    public record TrexSuiteRequest(
            String ownerAddress,
            String tokenName,
            String tokenSymbol,
            int tokenDecimals,
            String supplyLimitModuleAddress,
            long supplyLimit) {}

    /** The initiateDVDTransfer transaction and the transfer id read from its event. */
    public record DvdTransferInitiation(TxResult transaction, String transferId) {}

    // ================================================================== network

    public long chainId() {
        return chainClient.chainId();
    }

    /** ETH balance of an account, in wei. */
    public BigInteger ethBalance(String accountAddress) {
        return chainClient.balance(accountAddress);
    }

    /** True if a contract is deployed at the address. */
    public boolean hasContractCode(String contractAddress) {
        return chainClient.hasCode(contractAddress);
    }

    /** EIP-55 checksummed form of an address. */
    public static String toChecksumAddress(String address) {
        return Keys.toChecksumAddress(address);
    }

    // ================================================================== step 1-6: deploy the platform

    /** Deploys one of the {@link #TREX_IMPLEMENTATION_CONTRACTS} (they have no constructor arguments). */
    public TxResult deployTrexImplementation(TxSigner deployer, String contractName) {
        return deployTrexContract(deployer, contractName);
    }

    /** TREXImplementationAuthority as the reference authority (no factory / authority-factory yet). */
    public TxResult deployTrexImplementationAuthority(TxSigner deployer) {
        return deployTrexContract(deployer, "TREXImplementationAuthority", bool(true), addr(ZERO_ADDRESS), addr(ZERO_ADDRESS));
    }

    /** TREXImplementationAuthority.addAndUseTREXVersion: registers the step 1 implementations as version 1.0.0. */
    public TxResult addAndUseTrexVersion(TxSigner sender, String implementationAuthorityAddress, PlatformContracts platform) {
        return chainClient.send(sender, implementationAuthorityAddress,
                Abi.call("addAndUseTREXVersion((uint8,uint8,uint8),(address,address,address,address,address,address))",
                        Abi.version(1, 0, 0),
                        Abi.trexContracts(
                                platform.tokenImplementation,
                                platform.claimTopicsRegistryImplementation,
                                platform.identityRegistryImplementation,
                                platform.identityRegistryStorageImplementation,
                                platform.trustedIssuersRegistryImplementation,
                                platform.modularComplianceImplementation)),
                "implementationAuthority.addAndUseTREXVersion");
    }

    /** ONCHAINID Identity: the master copy of every identity proxy. */
    public TxResult deployIdentityImplementation(TxSigner deployer, String managementKeyAddress) {
        return deployOnchainIdContract(deployer, "Identity", addr(managementKeyAddress), bool(true));
    }

    /** ONCHAINID ImplementationAuthority pointing at the Identity master copy. */
    public TxResult deployIdentityImplementationAuthority(TxSigner deployer, String identityImplementationAddress) {
        return deployOnchainIdContract(deployer, "ImplementationAuthority", addr(identityImplementationAddress));
    }

    public TxResult deployIdFactory(TxSigner deployer, String identityImplementationAuthorityAddress) {
        return deployOnchainIdContract(deployer, "IdFactory", addr(identityImplementationAuthorityAddress));
    }

    public TxResult deployTrexFactory(TxSigner deployer, String implementationAuthorityAddress, String idFactoryAddress) {
        return deployTrexContract(deployer, "TREXFactory", addr(implementationAuthorityAddress), addr(idFactoryAddress));
    }

    /** IdFactory.addTokenFactory: lets the TREXFactory create token identities. */
    public TxResult addTokenFactory(TxSigner sender, String idFactoryAddress, String trexFactoryAddress) {
        return chainClient.send(sender, idFactoryAddress,
                Abi.call("addTokenFactory(address)", addr(trexFactoryAddress)), "idFactory.addTokenFactory");
    }

    /** TREXGateway in front of the factory; public deployments are disabled (only approved deployers). */
    public TxResult deployTrexGateway(TxSigner deployer, String factoryAddress) {
        return deployTrexContract(deployer, "TREXGateway", addr(factoryAddress), bool(false));
    }

    /** Ownable.transferOwnership on any owned contract. */
    public TxResult transferOwnership(TxSigner currentOwner, String contractAddress, String newOwnerAddress) {
        return chainClient.send(currentOwner, contractAddress,
                Abi.call("transferOwnership(address)", addr(newOwnerAddress)), "transferOwnership");
    }

    /** TREXGateway.addDeployer: allows {@code deployerAddress} to deploy deals. */
    public TxResult addDeployer(TxSigner sender, String gatewayAddress, String deployerAddress) {
        return chainClient.send(sender, gatewayAddress,
                Abi.call("addDeployer(address)", addr(deployerAddress)), "gateway.addDeployer");
    }

    public TxResult deploySupplyLimitModuleImplementation(TxSigner deployer) {
        return deployTrexContract(deployer, "SupplyLimitModule");
    }

    /** ModuleProxy in front of a compliance module; calls initialize() while deploying. */
    public TxResult deployModuleProxy(TxSigner deployer, String moduleImplementationAddress) {
        return deployTrexContract(deployer, "ModuleProxy", addr(moduleImplementationAddress), bytes(Abi.call("initialize()")));
    }

    /** MockCashToken (test EURd, 6 decimals); only {@code ownerAddress} can mint. */
    public TxResult deployMockCashToken(TxSigner deployer, String ownerAddress) {
        return deployTrexContract(deployer, "MockCashToken", addr(ownerAddress));
    }

    public TxResult deployDvdTransferManager(TxSigner deployer) {
        return deployTrexContract(deployer, "DVDTransferManager");
    }

    // ================================================================== reads used to check a saved platform

    /** Ownable.owner() of any owned contract. */
    public String getOwner(String contractAddress) {
        return readAddress(contractAddress, "owner()");
    }

    public String getFactoryImplementationAuthority(String factoryAddress) {
        return readAddress(factoryAddress, "getImplementationAuthority()");
    }

    public String getFactoryIdFactory(String factoryAddress) {
        return readAddress(factoryAddress, "getIdFactory()");
    }

    public String getGatewayFactory(String gatewayAddress) {
        return readAddress(gatewayAddress, "getFactory()");
    }

    public boolean isGatewayDeployer(String gatewayAddress, String deployerAddress) {
        return Abi.toBool(chainClient.call(gatewayAddress, Abi.call("isDeployer(address)", addr(deployerAddress))));
    }

    // ================================================================== step 7-8: deploy a deal

    /**
     * TREXGateway.deployTREXSuite: deploys the deal's token, identity registry (+ storage), compliance and the
     * token's identity. The owner is also the registry agent and token agent; the supply limit module is attached
     * with {@code setSupplyLimit}. No claim topics or trusted issuers (a plain wallet whitelist).
     */
    public TxResult deployTrexSuite(TxSigner sender, String gatewayAddress, TrexSuiteRequest suite) {
        return chainClient.send(sender, gatewayAddress, deployTrexSuiteCallData(suite), "gateway.deployTREXSuite");
    }

    /**
     * The token the factory created for a deal, or {@link #ZERO_ADDRESS} if there is none.
     * The gateway uses salt = owner address (lowercase hex) + token name, so a name can be used only once per owner.
     */
    public String getDeployedToken(String factoryAddress, String ownerAddress, String tokenName) {
        String salt = ownerAddress.toLowerCase() + tokenName;
        return Abi.toAddress(chainClient.call(factoryAddress, Abi.call("getToken(string)", Abi.str(salt))));
    }

    public String getIdentityRegistry(String tokenAddress) {
        return readAddress(tokenAddress, "identityRegistry()");
    }

    public String getCompliance(String tokenAddress) {
        return readAddress(tokenAddress, "compliance()");
    }

    /** IdentityRegistry.batchRegisterIdentity: each wallet becomes its own identity (country 0). */
    public TxResult batchRegisterIdentity(TxSigner registrar, String identityRegistryAddress, List<String> walletAddresses) {
        return chainClient.send(registrar, identityRegistryAddress,
                Abi.call("batchRegisterIdentity(address[],address[],uint16[])",
                        addressArray(walletAddresses), addressArray(walletAddresses),
                        Abi.uint16Array(walletAddresses.size(), 0)),
                "identityRegistry.batchRegisterIdentity");
    }

    /** IdentityRegistry.contains: true if the wallet is whitelisted. */
    public boolean isWhitelisted(String identityRegistryAddress, String walletAddress) {
        return Abi.toBool(chainClient.call(identityRegistryAddress, Abi.call("contains(address)", addr(walletAddress))));
    }

    // ================================================================== tokens (bond token and cash token)

    /** mint(address,uint256) on the bond token or the MockCashToken. */
    public TxResult mint(TxSigner minter, String tokenAddress, String recipientAddress, BigInteger amount) {
        return chainClient.send(minter, tokenAddress, mintCallData(recipientAddress, amount), "mint(" + recipientAddress + ")");
    }

    public boolean isPaused(String tokenAddress) {
        return Abi.toBool(chainClient.call(tokenAddress, Abi.call("paused()")));
    }

    public TxResult unpause(TxSigner agent, String tokenAddress) {
        return chainClient.send(agent, tokenAddress, Abi.call("unpause()"), "token.unpause");
    }

    public TxResult approve(TxSigner holder, String tokenAddress, String spenderAddress, BigInteger amount) {
        return chainClient.send(holder, tokenAddress, approveCallData(spenderAddress, amount), "approve(" + spenderAddress + ")");
    }

    /**
     * The same approve(spender, amount) call, but built for a holder whose key the backend does not have: returns the
     * unsigned transaction for the holder to sign in their own wallet.
     */
    public ChainClient.UnsignedTransaction buildApproveTransaction(String holderAddress, String tokenAddress,
                                                                   String spenderAddress, BigInteger amount) {
        return chainClient.buildUnsignedTransaction(holderAddress, tokenAddress, approveCallData(spenderAddress, amount),
                "approve(" + spenderAddress + ")");
    }

    /** Sends a transaction that was signed outside the backend (e.g. by an investor) and waits until it is mined. */
    public TxResult broadcastSignedTransaction(String signedRawTransaction) {
        return chainClient.broadcast(signedRawTransaction);
    }

    public BigInteger balanceOf(String tokenAddress, String ownerAddress) {
        return Abi.toUint(chainClient.call(tokenAddress, Abi.call("balanceOf(address)", addr(ownerAddress))));
    }

    public BigInteger allowance(String tokenAddress, String ownerAddress, String spenderAddress) {
        return Abi.toUint(chainClient.call(tokenAddress,
                Abi.call("allowance(address,address)", addr(ownerAddress), addr(spenderAddress))));
    }

    // ================================================================== settlement (step 11-12)

    /**
     * DVDTransferManager.initiateDVDTransfer: the seller offers {@code bondAmount} bonds to the buyer for
     * {@code cashAmount} of the cash token. Returns the transaction and the new transfer id.
     */
    public DvdTransferInitiation initiateDvdTransfer(TxSigner seller, String dvdManagerAddress, String bondTokenAddress,
                                                     BigInteger bondAmount, String buyerAddress, String cashTokenAddress,
                                                     BigInteger cashAmount) {
        TxResult transaction = chainClient.send(seller, dvdManagerAddress,
                Abi.call("initiateDVDTransfer(address,uint256,address,address,uint256)",
                        addr(bondTokenAddress), u256(bondAmount), addr(buyerAddress), addr(cashTokenAddress), u256(cashAmount)),
                "dvd.initiateDVDTransfer");
        Log initiatedEvent = chainClient.findLog(transaction, dvdManagerAddress, Abi.eventTopic(DVD_TRANSFER_INITIATED_EVENT));
        String transferId = initiatedEvent.getTopics().get(1); // the transfer id is the event's first indexed argument
        return new DvdTransferInitiation(transaction, transferId);
    }

    /**
     * DVDTransferManager.takeDVDTransfer: bonds and cash are swapped in one transaction.
     * The contract allows the counterparty OR the token owner/agent to execute it, so B&D (agent) sends it.
     * It still needs the buyer's cash approval to the DVD manager - without it the transaction reverts.
     */
    public TxResult takeDvdTransfer(TxSigner executor, String dvdManagerAddress, String transferId) {
        return chainClient.send(executor, dvdManagerAddress,
                Abi.call("takeDVDTransfer(bytes32)", new Bytes32(Numeric.hexStringToByteArray(transferId))),
                "dvd.takeDVDTransfer");
    }

    /** DVDTransferManager.cancelDVDTransfer: removes an offer that was not taken. */
    public TxResult cancelDvdTransfer(TxSigner sender, String dvdManagerAddress, String transferId) {
        return chainClient.send(sender, dvdManagerAddress,
                Abi.call("cancelDVDTransfer(bytes32)", new Bytes32(Numeric.hexStringToByteArray(transferId))),
                "dvd.cancelDVDTransfer");
    }

    // ================================================================== helpers (also used by GasEstimator)

    static String deployTrexSuiteCallData(TrexSuiteRequest suite) {
        DynamicStruct tokenDetails = Abi.tokenDetails(
                suite.ownerAddress(), suite.tokenName(), suite.tokenSymbol(), suite.tokenDecimals(),
                ZERO_ADDRESS, // let the factory deploy a new IdentityRegistryStorage
                ZERO_ADDRESS, // let the factory create the token's identity through the IdFactory
                List.of(suite.ownerAddress()),
                List.of(suite.ownerAddress()),
                List.of(suite.supplyLimitModuleAddress()),
                List.of(Abi.call("setSupplyLimit(uint256)", u256(suite.supplyLimit()))));
        return Abi.call("deployTREXSuite((address,string,string,uint8,address,address,address[],address[],address[],bytes[]),"
                + "(uint256[],address[],uint256[][]))", tokenDetails, Abi.emptyClaimDetails());
    }

    static String approveCallData(String spenderAddress, BigInteger amount) {
        return Abi.call("approve(address,uint256)", addr(spenderAddress), u256(amount));
    }

    static String mintCallData(String recipientAddress, BigInteger amount) {
        return Abi.call("mint(address,uint256)", addr(recipientAddress), u256(amount));
    }

    private String readAddress(String contractAddress, String functionSignature) {
        return Abi.toAddress(chainClient.call(contractAddress, Abi.call(functionSignature)));
    }

    private TxResult deployTrexContract(TxSigner deployer, String contractName, Type<?>... constructorArgs) {
        return chainClient.deploy(deployer, Abi.creation(artifactStore.trex(contractName), constructorArgs), "deploy " + contractName);
    }

    private TxResult deployOnchainIdContract(TxSigner deployer, String contractName, Type<?>... constructorArgs) {
        return chainClient.deploy(deployer, Abi.creation(artifactStore.onchainId(contractName), constructorArgs), "deploy " + contractName);
    }
}
