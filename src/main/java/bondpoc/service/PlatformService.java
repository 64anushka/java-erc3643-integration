package bondpoc.service;

import static bondpoc.chain.Contracts.ZERO_ADDRESS;

import bondpoc.chain.ArtifactStore;
import bondpoc.chain.ChainClient;
import bondpoc.chain.Contracts;
import bondpoc.chain.TxResult;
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
import bondpoc.model.PlatformContracts;
import java.math.BigInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.web3j.utils.Numeric;

/**
 * Steps 1-6: the shared platform that every deal uses.
 *
 * <p>The platform is deployed only once per chain and saved in implementations-state.json. Every later deployment
 * works in two phases:
 * <ol>
 *   <li>{@link #loadReusablePlatform} loads the saved addresses and sets to {@code null} every contract that
 *       cannot be reused (so {@code null} = "must be deployed").</li>
 *   <li>{@link #deployMissingContracts} deploys only the {@code null} ones and saves after each step.</li>
 * </ol>
 */
@Service
public class PlatformService {
    private static final Logger log = LoggerFactory.getLogger(PlatformService.class);

    private final Contracts contracts;
    private final ChainClient chainClient;
    private final ArtifactStore artifactStore;
    private final PlatformStore platformStore;
    private final StateStore stateStore;

    public PlatformService(Contracts contracts, ChainClient chainClient, ArtifactStore artifactStore,
                           PlatformStore platformStore, StateStore stateStore) {
        this.contracts = contracts;
        this.chainClient = chainClient;
        this.artifactStore = artifactStore;
        this.platformStore = platformStore;
        this.stateStore = stateStore;
    }

    // ================================================================== phase 1: what can be reused?

    /**
     * Returns the saved platform with every contract that cannot be reused set to null.
     * A contract is reused only if it still exists on-chain, belongs to this admin and everything it depends on is
     * reused too. Sends no transactions.
     */
    public PlatformContracts loadReusablePlatform(String adminAddress) {
        PlatformContracts platform = platformStore.load(chainClient.chainId());
        if (platform.admin == null) {
            copyFromLatestDeployment(platform, adminAddress);
        }
        boolean sameAdmin = adminAddress.equalsIgnoreCase(platform.admin);
        if (platform.admin != null && !sameAdmin) {
            log.warn("Saved platform belongs to admin {}, not {}: steps 2-6 will be deployed again", platform.admin, adminAddress);
        }

        // Step 1 - implementation contracts (not owned by anyone, so any admin can reuse them)
        if (!platform.hasImplementations() || !allExist(platform.tokenImplementation, platform.claimTopicsRegistryImplementation,
                platform.trustedIssuersRegistryImplementation, platform.identityRegistryStorageImplementation,
                platform.identityRegistryImplementation, platform.modularComplianceImplementation)) {
            platform.clearImplementations();
        }

        // Step 2 - the authority points at the step 1 contracts, so new implementations need a new authority
        if (!sameAdmin || !platform.hasImplementations() || !allExist(platform.implementationAuthority)) {
            platform.implementationAuthority = null;
        }

        // Steps 3 + 4 - factories and gateway are wired to the authority and to each other
        if (platform.implementationAuthority == null
                || !platform.hasFactoriesAndGateway()
                || !allExist(platform.idFactory, platform.trexFactory, platform.gateway)
                || !isFactoryAndGatewayWired(platform, adminAddress)) {
            platform.clearFactoriesAndGateway();
        }

        // Steps 5 + 6 - independent contracts, owned by the admin
        if (!sameAdmin || !allExist(platform.supplyLimitModule)) {
            platform.supplyLimitModule = null;
        }
        if (!sameAdmin || !allExist(platform.cashToken) || !isOwnedBy(platform.cashToken, adminAddress)) {
            platform.cashToken = null; // only the owner can mint test cash
        }
        if (!sameAdmin || !allExist(platform.dvdManager)) {
            platform.dvdManager = null;
        }
        return platform;
    }

    // ================================================================== phase 2: deploy what is missing

    /** Deploys every platform contract that is null, step by step, saving the platform after each step. */
    public void deployMissingContracts(PlatformContracts platform, String adminAddress, StepRecorder steps) {
        if (platform.hasImplementations()) {
            reused(steps, "Step 1: implementation contracts");
        } else {
            steps.run("Step 1: deploy implementation contracts", () -> {
                platform.tokenImplementation = deployed(steps, contracts.deploy("Token", Token::deploy));
                platform.claimTopicsRegistryImplementation = deployed(steps, contracts.deploy("ClaimTopicsRegistry", ClaimTopicsRegistry::deploy));
                platform.trustedIssuersRegistryImplementation = deployed(steps, contracts.deploy("TrustedIssuersRegistry", TrustedIssuersRegistry::deploy));
                platform.identityRegistryStorageImplementation = deployed(steps, contracts.deploy("IdentityRegistryStorage", IdentityRegistryStorage::deploy));
                platform.identityRegistryImplementation = deployed(steps, contracts.deploy("IdentityRegistry", IdentityRegistry::deploy));
                platform.modularComplianceImplementation = deployed(steps, contracts.deploy("ModularCompliance", ModularCompliance::deploy));
            });
            save(platform, adminAddress);
        }

        if (platform.implementationAuthority != null) {
            reused(steps, "Step 2: TREXImplementationAuthority");
        } else {
            steps.run("Step 2: deploy TREXImplementationAuthority + register version 1.0.0", () -> {
                // the reference authority: no factory / authority-factory yet
                String authority = deployed(steps, contracts.deploy("TREXImplementationAuthority",
                        (w, tm, gas) -> TREXImplementationAuthority.deploy(w, tm, gas, true, ZERO_ADDRESS, ZERO_ADDRESS)));
                var version = new TREXImplementationAuthority.Version(BigInteger.ONE, BigInteger.ZERO, BigInteger.ZERO);
                var implementations = new TREXImplementationAuthority.TREXContracts(
                        platform.tokenImplementation,
                        platform.claimTopicsRegistryImplementation,
                        platform.identityRegistryImplementation,
                        platform.identityRegistryStorageImplementation,
                        platform.trustedIssuersRegistryImplementation,
                        platform.modularComplianceImplementation);
                steps.tx(contracts.send("implementationAuthority.addAndUseTREXVersion",
                        contracts.load(TREXImplementationAuthority::load, authority).addAndUseTREXVersion(version, implementations)));
                platform.implementationAuthority = authority;
            });
            save(platform, adminAddress);
        }

        if (platform.hasFactoriesAndGateway()) {
            reused(steps, "Step 3: ONCHAINID IdFactory + TREXFactory");
            reused(steps, "Step 4: TREXGateway");
        } else {
            steps.run("Step 3: deploy ONCHAINID IdFactory + TREXFactory", () -> {
                // ONCHAINID Identity: the master copy of every identity proxy, behind its ImplementationAuthority
                String identityImplementation = deployed(steps, contracts.deploy("Identity",
                        (w, tm, gas) -> Identity.deploy(w, tm, gas, adminAddress, true)));
                String identityAuthority = deployed(steps, contracts.deploy("ImplementationAuthority",
                        (w, tm, gas) -> ImplementationAuthority.deploy(w, tm, gas, identityImplementation)));
                platform.idFactory = deployed(steps, contracts.deploy("IdFactory",
                        (w, tm, gas) -> IdFactory.deploy(w, tm, gas, identityAuthority)));
                TxResult factoryTx = contracts.deploy("TREXFactory",
                        (w, tm, gas) -> TREXFactory.deploy(w, tm, gas, artifactStore.trex("TREXFactory"),
                                platform.implementationAuthority, platform.idFactory));
                platform.trexFactory = deployed(steps, factoryTx);
                platform.factoryBlock = blockOf(factoryTx);
                // lets the TREXFactory create token identities
                steps.tx(contracts.send("idFactory.addTokenFactory",
                        contracts.load(IdFactory::load, platform.idFactory).addTokenFactory(platform.trexFactory)));
            });
            steps.run("Step 4: deploy TREXGateway (owns the factory)", () -> {
                // public deployments disabled: only approved deployers
                TxResult gatewayTx = contracts.deploy("TREXGateway",
                        (w, tm, gas) -> TREXGateway.deploy(w, tm, gas, artifactStore.trex("TREXGateway"), platform.trexFactory, false));
                platform.gateway = deployed(steps, gatewayTx);
                platform.gatewayBlock = blockOf(gatewayTx);
                steps.tx(contracts.send("factory.transferOwnership",
                        contracts.load(Ownable::load, platform.trexFactory).transferOwnership(platform.gateway)));
                steps.tx(contracts.send("gateway.addDeployer",
                        contracts.load(TREXGateway::load, platform.gateway).addDeployer(adminAddress)));
            });
            save(platform, adminAddress); // saved only when both steps are done: they are reused as a pair
        }

        if (platform.supplyLimitModule != null) {
            reused(steps, "Step 5: SupplyLimitModule");
        } else {
            steps.run("Step 5: deploy SupplyLimitModule + ModuleProxy", () -> {
                String moduleImplementation = deployed(steps, contracts.deploy("SupplyLimitModule", SupplyLimitModule::deploy));
                // the proxy calls initialize() on the module while it is deployed
                byte[] initialize = Numeric.hexStringToByteArray(
                        contracts.load(SupplyLimitModule::load, moduleImplementation).initialize().encodeFunctionCall());
                platform.supplyLimitModule = deployed(steps, contracts.deploy("ModuleProxy",
                        (w, tm, gas) -> ModuleProxy.deploy(w, tm, gas, moduleImplementation, initialize)));
            });
            save(platform, adminAddress);
        }

        if (platform.cashToken != null) {
            reused(steps, "Step 6a: MockCashToken (test cash)");
        } else {
            // test stablecoin (its decimals() are read from the contract later); only the admin can mint
            steps.run("Step 6a: deploy MockCashToken (test cash)", () -> platform.cashToken = deployed(steps,
                    contracts.deploy("MockCashToken", (w, tm, gas) -> MockCashToken.deploy(w, tm, gas, adminAddress))));
            save(platform, adminAddress);
        }

        if (platform.dvdManager != null) {
            reused(steps, "Step 6b: DVDTransferManager");
        } else {
            steps.run("Step 6b: deploy DVDTransferManager",
                    () -> platform.dvdManager = deployed(steps, contracts.deploy("DVDTransferManager", DVDTransferManager::deploy)));
        }

        // Always save once at the end, so the file holds the complete platform even when everything was reused
        // (e.g. right after copying it from an older deployment-state.json).
        save(platform, adminAddress);
    }

    // ================================================================== helpers

    /**
     * One-time migration: older versions saved steps 2-6 only in deployment-state.json. Copy them from the latest
     * deployment if it was made by the same admin (the checks in loadReusablePlatform still apply).
     */
    private void copyFromLatestDeployment(PlatformContracts platform, String adminAddress) {
        DeploymentState latest = stateStore.current();
        if (latest == null || !adminAddress.equalsIgnoreCase(latest.adminRegistrarBnd())) {
            return;
        }
        log.info("Reusing the platform contracts of the latest deployment ({})", latest.token());
        platform.implementationAuthority = latest.implementationAuthority();
        platform.idFactory = latest.idFactory();
        platform.trexFactory = latest.factory();
        platform.gateway = latest.gateway();
        platform.supplyLimitModule = latest.supplyLimitModule();
        platform.cashToken = latest.cashToken();
        platform.dvdManager = latest.dvd();
        platform.admin = adminAddress;
    }

    /**
     * A deployment that failed half-way through step 3 or 4 can leave the factory and gateway partly set up.
     * Reuse them only if: the factory uses our authority and IdFactory, the gateway points at the factory and owns
     * it, and the admin may deploy deals through the gateway.
     */
    private boolean isFactoryAndGatewayWired(PlatformContracts platform, String adminAddress) {
        TREXFactory factory = contracts.load(TREXFactory::load, platform.trexFactory);
        TREXGateway gateway = contracts.load(TREXGateway::load, platform.gateway);
        boolean wired = contracts.call(factory.getImplementationAuthority()).equalsIgnoreCase(platform.implementationAuthority)
                && contracts.call(factory.getIdFactory()).equalsIgnoreCase(platform.idFactory)
                && contracts.call(gateway.getFactory()).equalsIgnoreCase(platform.trexFactory)
                && isOwnedBy(platform.trexFactory, platform.gateway)
                && contracts.call(gateway.isDeployer(adminAddress));
        if (!wired) {
            log.warn("Saved factory {} / gateway {} are not fully set up: steps 3-4 will be deployed again",
                    platform.trexFactory, platform.gateway);
        }
        return wired;
    }

    private boolean isOwnedBy(String contractAddress, String expectedOwner) {
        return contracts.call(contracts.load(Ownable::load, contractAddress).owner()).equalsIgnoreCase(expectedOwner);
    }

    /** True if every address is set and has contract code on-chain. */
    private boolean allExist(String... addresses) {
        for (String address : addresses) {
            if (address == null) {
                return false;
            }
            if (!chainClient.hasCode(address)) {
                log.warn("Saved contract {} has no code on-chain: it will be deployed again", address);
                return false;
            }
        }
        return true;
    }

    private void save(PlatformContracts platform, String adminAddress) {
        platform.admin = adminAddress;
        platformStore.save(chainClient.chainId(), platform);
    }

    private static void reused(StepRecorder steps, String stepName) {
        steps.run(stepName + " (reused, already deployed)", () -> {});
    }

    /** Records a deployment transaction on the current step and returns the new contract's address. */
    /** The block a deployment was mined in (where the reconciliation job starts scanning). */
    private static Long blockOf(TxResult deployment) {
        return deployment.blockNumber() == null ? null : deployment.blockNumber().longValue();
    }

    private static String deployed(StepRecorder steps, TxResult deployment) {
        return steps.tx(deployment).contractAddress();
    }
}
