package bondpoc.service;

import bondpoc.chain.ContractClient;
import bondpoc.chain.TxResult;
import bondpoc.chain.TxSigner;
import bondpoc.model.PlatformContracts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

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

    private final ContractClient contractClient;
    private final PlatformStore platformStore;
    private final StateStore stateStore;

    public PlatformService(ContractClient contractClient, PlatformStore platformStore, StateStore stateStore) {
        this.contractClient = contractClient;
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
        PlatformContracts platform = platformStore.load(contractClient.chainId());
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
            platform.cashToken = null; // only the owner can mint EURd
        }
        if (!sameAdmin || !allExist(platform.dvdManager)) {
            platform.dvdManager = null;
        }
        return platform;
    }

    // ================================================================== phase 2: deploy what is missing

    /** Deploys every platform contract that is null, step by step, saving the platform after each step. */
    public void deployMissingContracts(PlatformContracts platform, TxSigner admin, StepRecorder steps) {
        String adminAddress = admin.address();

        if (platform.hasImplementations()) {
            reused(steps, "Step 1: implementation contracts");
        } else {
            steps.run("Step 1: deploy implementation contracts", () -> {
                platform.tokenImplementation = deployed(steps, contractClient.deployTrexImplementation(admin, "Token"));
                platform.claimTopicsRegistryImplementation = deployed(steps, contractClient.deployTrexImplementation(admin, "ClaimTopicsRegistry"));
                platform.trustedIssuersRegistryImplementation = deployed(steps, contractClient.deployTrexImplementation(admin, "TrustedIssuersRegistry"));
                platform.identityRegistryStorageImplementation = deployed(steps, contractClient.deployTrexImplementation(admin, "IdentityRegistryStorage"));
                platform.identityRegistryImplementation = deployed(steps, contractClient.deployTrexImplementation(admin, "IdentityRegistry"));
                platform.modularComplianceImplementation = deployed(steps, contractClient.deployTrexImplementation(admin, "ModularCompliance"));
            });
            save(platform, adminAddress);
        }

        if (platform.implementationAuthority != null) {
            reused(steps, "Step 2: TREXImplementationAuthority");
        } else {
            steps.run("Step 2: deploy TREXImplementationAuthority + register version 1.0.0", () -> {
                String authority = deployed(steps, contractClient.deployTrexImplementationAuthority(admin));
                steps.tx(contractClient.addAndUseTrexVersion(admin, authority, platform));
                platform.implementationAuthority = authority;
            });
            save(platform, adminAddress);
        }

        if (platform.hasFactoriesAndGateway()) {
            reused(steps, "Step 3: ONCHAINID IdFactory + TREXFactory");
            reused(steps, "Step 4: TREXGateway");
        } else {
            steps.run("Step 3: deploy ONCHAINID IdFactory + TREXFactory", () -> {
                String identityImplementation = deployed(steps, contractClient.deployIdentityImplementation(admin, adminAddress));
                String identityAuthority = deployed(steps, contractClient.deployIdentityImplementationAuthority(admin, identityImplementation));
                platform.idFactory = deployed(steps, contractClient.deployIdFactory(admin, identityAuthority));
                platform.trexFactory = deployed(steps, contractClient.deployTrexFactory(admin, platform.implementationAuthority, platform.idFactory));
                steps.tx(contractClient.addTokenFactory(admin, platform.idFactory, platform.trexFactory));
            });
            steps.run("Step 4: deploy TREXGateway (owns the factory)", () -> {
                platform.gateway = deployed(steps, contractClient.deployTrexGateway(admin, platform.trexFactory));
                steps.tx(contractClient.transferOwnership(admin, platform.trexFactory, platform.gateway));
                steps.tx(contractClient.addDeployer(admin, platform.gateway, adminAddress));
            });
            save(platform, adminAddress); // saved only when both steps are done: they are reused as a pair
        }

        if (platform.supplyLimitModule != null) {
            reused(steps, "Step 5: SupplyLimitModule");
        } else {
            steps.run("Step 5: deploy SupplyLimitModule + ModuleProxy", () -> {
                String moduleImplementation = deployed(steps, contractClient.deploySupplyLimitModuleImplementation(admin));
                platform.supplyLimitModule = deployed(steps, contractClient.deployModuleProxy(admin, moduleImplementation));
            });
            save(platform, adminAddress);
        }

        if (platform.cashToken != null) {
            reused(steps, "Step 6a: MockCashToken (EURd)");
        } else {
            steps.run("Step 6a: deploy MockCashToken (EURd)",
                    () -> platform.cashToken = deployed(steps, contractClient.deployMockCashToken(admin, adminAddress)));
            save(platform, adminAddress);
        }

        if (platform.dvdManager != null) {
            reused(steps, "Step 6b: DVDTransferManager");
        } else {
            steps.run("Step 6b: deploy DVDTransferManager",
                    () -> platform.dvdManager = deployed(steps, contractClient.deployDvdTransferManager(admin)));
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
        boolean wired = contractClient.getFactoryImplementationAuthority(platform.trexFactory).equalsIgnoreCase(platform.implementationAuthority)
                && contractClient.getFactoryIdFactory(platform.trexFactory).equalsIgnoreCase(platform.idFactory)
                && contractClient.getGatewayFactory(platform.gateway).equalsIgnoreCase(platform.trexFactory)
                && contractClient.getOwner(platform.trexFactory).equalsIgnoreCase(platform.gateway)
                && contractClient.isGatewayDeployer(platform.gateway, adminAddress);
        if (!wired) {
            log.warn("Saved factory {} / gateway {} are not fully set up: steps 3-4 will be deployed again",
                    platform.trexFactory, platform.gateway);
        }
        return wired;
    }

    private boolean isOwnedBy(String contractAddress, String expectedOwner) {
        return contractClient.getOwner(contractAddress).equalsIgnoreCase(expectedOwner);
    }

    /** True if every address is set and has contract code on-chain. */
    private boolean allExist(String... addresses) {
        for (String address : addresses) {
            if (address == null) {
                return false;
            }
            if (!contractClient.hasContractCode(address)) {
                log.warn("Saved contract {} has no code on-chain: it will be deployed again", address);
                return false;
            }
        }
        return true;
    }

    private void save(PlatformContracts platform, String adminAddress) {
        platform.admin = adminAddress;
        platformStore.save(contractClient.chainId(), platform);
    }

    private static void reused(StepRecorder steps, String stepName) {
        steps.run(stepName + " (reused, already deployed)", () -> {});
    }

    /** Records a deployment transaction on the current step and returns the new contract's address. */
    private static String deployed(StepRecorder steps, TxResult deployment) {
        return steps.tx(deployment).contractAddress();
    }
}
