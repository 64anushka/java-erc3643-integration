package bondpoc.chain;

import static bondpoc.chain.Contracts.ZERO_ADDRESS;

import bondpoc.chain.contracts.MockCashToken;
import bondpoc.chain.contracts.TREXGateway;
import bondpoc.chain.contracts.TREXGateway.TokenDetails;
import bondpoc.model.PlatformContracts;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.springframework.stereotype.Component;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Bool;
import org.web3j.abi.datatypes.Type;
import org.web3j.utils.Numeric;

/**
 * Estimates the gas of every transaction a deployment is about to send, before anything is sent.
 *
 * <p>Each transaction is estimated in the most accurate way possible:
 * <ol>
 *   <li><b>eth_estimateGas</b> - the node simulates the transaction. Used whenever all its inputs already exist.</li>
 *   <li><b>bytecode size</b> - for a contract whose constructor needs an address that does not exist yet.
 *       Deploying costs mostly 200 gas per byte of code stored on-chain, so the size gives a good estimate.</li>
 *   <li><b>budget</b> - a fixed, generous amount for a call on a contract that does not exist yet.</li>
 * </ol>
 */
@Component
public class GasEstimator {

    /** Gas of one transaction, and how it was estimated ("eth_estimateGas", "bytecode size" or "budget"). */
    public record GasLineItem(String transaction, BigInteger gas, String source) {}

    /**
     * @param expectedCostWei    total gas x (base fee + tip): what the deployment should cost at today's fees
     * @param requiredBalanceWei total gas x max fee (from the gas provider): the balance needed so every transaction is
     *                           accepted even if the base fee doubles during the deployment
     */
    public record GasEstimate(
            List<GasLineItem> transactions,
            BigInteger totalGas,
            BigInteger baseFeePerGas,
            BigInteger priorityFeePerGas,
            BigInteger maxFeePerGas,
            BigInteger expectedCostWei,
            BigInteger requiredBalanceWei) {}

    // Budgets for calls on contracts that do not exist yet (deliberately on the high side).
    private static final long ADD_TREX_VERSION_GAS = 300_000;
    private static final long ADD_TOKEN_FACTORY_GAS = 80_000;
    private static final long TRANSFER_OWNERSHIP_GAS = 60_000;
    private static final long ADD_DEPLOYER_GAS = 80_000;
    private static final long DEPLOY_TREX_SUITE_GAS = 7_000_000;
    private static final long REGISTER_IDENTITIES_BASE_GAS = 60_000;
    private static final long REGISTER_IDENTITY_PER_WALLET_GAS = 150_000;
    private static final long CASH_MINT_GAS = 90_000;

    // Cost model of a contract deployment (Ethereum gas schedule).
    private static final long TRANSACTION_BASE_GAS = 21_000;
    private static final long CONTRACT_CREATION_GAS = 32_000;
    private static final long GAS_PER_STORED_CODE_BYTE = 200;
    private static final long GAS_PER_ZERO_CALLDATA_BYTE = 4;
    private static final long GAS_PER_NONZERO_CALLDATA_BYTE = 16;
    private static final long GAS_PER_INITCODE_WORD = 2;
    private static final long CONSTRUCTOR_ALLOWANCE_GAS = 150_000;

    /** The six T-REX implementation contracts deployed in step 1. */
    private static final List<String> TREX_IMPLEMENTATION_CONTRACTS = List.of(
            "Token", "ClaimTopicsRegistry", "TrustedIssuersRegistry", "IdentityRegistryStorage", "IdentityRegistry", "ModularCompliance");

    private final ChainClient chainClient;
    private final ChainAwareGasProvider gasProvider;
    private final Contracts contracts;
    private final ArtifactStore artifactStore;

    public GasEstimator(ChainClient chainClient, ChainAwareGasProvider gasProvider, Contracts contracts,
                        ArtifactStore artifactStore) {
        this.chainClient = chainClient;
        this.gasProvider = gasProvider;
        this.contracts = contracts;
        this.artifactStore = artifactStore;
    }

    /**
     * @param platform       the platform after the reuse check: every null address will be deployed in this run
     * @param adminAddress   the wallet that sends every transaction
     * @param tokenDetails   the deal to deploy, or null while its supply limit module does not exist yet
     * @param whitelistSize  number of wallets registered in step 8
     * @param investors      wallets funded with the cash token after step 8
     * @param fundingPerWallet cash minted to each investor (raw units); null when the cash token is deployed in this run
     */
    public GasEstimate estimateDeployment(PlatformContracts platform, String adminAddress, TokenDetails tokenDetails,
                                          int whitelistSize, List<String> investors, BigInteger fundingPerWallet) {
        List<GasLineItem> items = new ArrayList<>();

        // Step 1: implementation contracts
        if (!platform.hasImplementations()) {
            for (String contractName : TREX_IMPLEMENTATION_CONTRACTS) {
                items.add(simulateDeployment(adminAddress, artifactStore.trexArtifact(contractName)));
            }
        }
        // Step 2: implementation authority
        if (platform.implementationAuthority == null) {
            items.add(simulateDeployment(adminAddress, artifactStore.trexArtifact("TREXImplementationAuthority"),
                    new Bool(true), new Address(ZERO_ADDRESS), new Address(ZERO_ADDRESS)));
            items.add(budget("implementationAuthority.addAndUseTREXVersion", ADD_TREX_VERSION_GAS));
        }
        // Steps 3 + 4: factories and gateway
        if (!platform.hasFactoriesAndGateway()) {
            items.add(simulateDeployment(adminAddress, artifactStore.onchainIdArtifact("Identity"), new Address(adminAddress), new Bool(true)));
            items.add(estimateFromBytecodeSize(artifactStore.onchainIdArtifact("ImplementationAuthority"), 1));
            items.add(estimateFromBytecodeSize(artifactStore.onchainIdArtifact("IdFactory"), 1));
            items.add(estimateFromBytecodeSize(artifactStore.trexArtifact("TREXFactory"), 2));
            items.add(budget("idFactory.addTokenFactory", ADD_TOKEN_FACTORY_GAS));
            items.add(estimateFromBytecodeSize(artifactStore.trexArtifact("TREXGateway"), 2));
            items.add(budget("factory.transferOwnership", TRANSFER_OWNERSHIP_GAS));
            items.add(budget("gateway.addDeployer", ADD_DEPLOYER_GAS));
        }
        // Step 5: supply limit module
        if (platform.supplyLimitModule == null) {
            items.add(simulateDeployment(adminAddress, artifactStore.trexArtifact("SupplyLimitModule")));
            items.add(estimateFromBytecodeSize(artifactStore.trexArtifact("ModuleProxy"), 4));
        }
        // Step 6: cash token and DVD manager
        if (platform.cashToken == null) {
            items.add(simulateDeployment(adminAddress, artifactStore.trexArtifact("MockCashToken"), new Address(adminAddress)));
        }
        if (platform.dvdManager == null) {
            items.add(simulateDeployment(adminAddress, artifactStore.trexArtifact("DVDTransferManager")));
        }

        // Step 7: the deal - simulated exactly when the gateway and the supply limit module already exist
        if (platform.gateway != null && tokenDetails != null) {
            items.add(simulateCall(adminAddress, platform.gateway,
                    TREXGateway.encodeDeployTREXSuite(tokenDetails, TREXGateway.ClaimDetails.none()), "gateway.deployTREXSuite"));
        } else {
            items.add(budget("gateway.deployTREXSuite", DEPLOY_TREX_SUITE_GAS));
        }
        // Step 8: the identity registry is created by step 7, so this call cannot be simulated yet
        items.add(budget("identityRegistry.batchRegisterIdentity (" + whitelistSize + " wallets)",
                REGISTER_IDENTITIES_BASE_GAS + REGISTER_IDENTITY_PER_WALLET_GAS * whitelistSize));
        // cash token funding
        for (String investor : investors) {
            String label = "cashToken.mint(" + investor + ")";
            if (platform.cashToken != null) {
                String mint = contracts.load(MockCashToken::load, platform.cashToken)
                        .mint(investor, fundingPerWallet).encodeFunctionCall();
                items.add(simulateCall(adminAddress, platform.cashToken, mint, label));
            } else {
                items.add(budget(label, CASH_MINT_GAS));
            }
        }

        BigInteger totalGas = items.stream().map(GasLineItem::gas).reduce(BigInteger.ZERO, BigInteger::add);
        FeeQuote fees = gasProvider.feeQuote(); // the fees the transactions will actually be sent with
        return new GasEstimate(items, totalGas, fees.baseFeePerGas(), fees.priorityFeePerGas(), fees.maxFeePerGas(),
                totalGas.multiply(fees.expectedFeePerGas()), totalGas.multiply(fees.maxFeePerGas()));
    }

    /** Asks the node to simulate a deployment; falls back to the bytecode-size estimate if that fails. */
    private GasLineItem simulateDeployment(String deployer, ArtifactStore.Artifact artifact, Type<?>... constructorArgs) {
        try {
            String creationData = artifact.creationBytecode() + FunctionEncoder.encodeConstructor(Arrays.asList(constructorArgs));
            return new GasLineItem("deploy " + artifact.contractName(), chainClient.estimateGas(deployer, null, creationData), "eth_estimateGas");
        } catch (ChainException e) {
            return estimateFromBytecodeSize(artifact, constructorArgs.length);
        }
    }

    /**
     * Asks the node to simulate a call on an existing contract. All inputs are real, so if the simulation fails the
     * real transaction would fail too: stop the deployment now, before anything is sent.
     */
    private GasLineItem simulateCall(String from, String to, String callData, String label) {
        try {
            return new GasLineItem(label, chainClient.estimateGas(from, to, callData), "eth_estimateGas");
        } catch (ChainException e) {
            throw new ChainException("Pre-flight check failed: " + label + " would fail - " + e.getMessage(), e);
        }
    }

    /**
     * Deployment gas from the contract size: transaction + creation cost, the bytes sent (init code + arguments),
     * 200 gas per byte of code stored on-chain, plus an allowance for the constructor's own work.
     */
    private static GasLineItem estimateFromBytecodeSize(ArtifactStore.Artifact artifact, int constructorArgCount) {
        byte[] initCode = Numeric.hexStringToByteArray(artifact.creationBytecode());
        long argumentBytes = 32L * constructorArgCount; // every ABI-encoded argument is one 32-byte word

        long calldataGas = argumentBytes * GAS_PER_NONZERO_CALLDATA_BYTE;
        for (byte b : initCode) {
            calldataGas += (b == 0) ? GAS_PER_ZERO_CALLDATA_BYTE : GAS_PER_NONZERO_CALLDATA_BYTE;
        }
        long initCodeWords = (initCode.length + argumentBytes + 31) / 32;

        long gas = TRANSACTION_BASE_GAS + CONTRACT_CREATION_GAS + calldataGas
                + GAS_PER_INITCODE_WORD * initCodeWords
                + GAS_PER_STORED_CODE_BYTE * artifact.deployedCodeSize()
                + CONSTRUCTOR_ALLOWANCE_GAS;
        return new GasLineItem("deploy " + artifact.contractName(), BigInteger.valueOf(gas), "bytecode size");
    }

    private static GasLineItem budget(String label, long gas) {
        return new GasLineItem(label, BigInteger.valueOf(gas), "budget");
    }
}
