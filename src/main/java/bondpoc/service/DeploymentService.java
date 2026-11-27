package bondpoc.service;

import static bondpoc.model.Amounts.eurdToRaw;
import static bondpoc.model.Amounts.formatEth;
import static bondpoc.model.Amounts.formatGwei;

import bondpoc.api.ApiException;
import bondpoc.chain.ContractClient;
import bondpoc.chain.ContractClient.TrexSuiteRequest;
import bondpoc.chain.GasEstimator;
import bondpoc.chain.GasEstimator.GasEstimate;
import bondpoc.chain.SignerProvider;
import bondpoc.chain.TxSigner;
import bondpoc.config.AppProperties;
import bondpoc.dto.DeployRequest;
import bondpoc.model.PlatformContracts;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Deploys a new deal (POST /api/deployments):
 * <pre>
 *   pre-flight  check the request, the token name and the admin's ETH balance (Step 0) - nothing is sent yet
 *   steps 1-6   the shared platform - deployed once, reused afterwards (see {@link PlatformService})
 *   step 7      the deal: token, identity registry and compliance, through the gateway
 *   step 8      whitelist the wallets
 *   funding     mint EURd test cash to the investors
 * </pre>
 * Minting bonds and settlement are separate calls ({@link BondService}, {@link SettlementService}).
 */
@Service
public class DeploymentService {
    private static final Logger log = LoggerFactory.getLogger(DeploymentService.class);

    private final ContractClient contractClient;
    private final GasEstimator gasEstimator;
    private final PlatformService platformService;
    private final SignerProvider signerProvider;
    private final StateStore stateStore;
    private final AppProperties appProperties;

    public DeploymentService(ContractClient contractClient, GasEstimator gasEstimator, PlatformService platformService,
                             SignerProvider signerProvider, StateStore stateStore, AppProperties appProperties) {
        this.contractClient = contractClient;
        this.gasEstimator = gasEstimator;
        this.platformService = platformService;
        this.signerProvider = signerProvider;
        this.stateStore = stateStore;
        this.appProperties = appProperties;
    }

    /** The deal settings: values from the request, or the defaults from application.yml (app.deal.*). */
    private record DealSettings(String tokenName, String tokenSymbol, int decimals, long supplyLimit,
                                BigInteger pricePerBondRaw, BigInteger fundingPerWalletRaw) {}

    /** Wallets to whitelist (admin first) and the investors among them (everyone except the admin). */
    private record Whitelist(List<String> allWallets, List<String> investors) {}

    public DeploymentState deploy(DeployRequest request, StepRecorder steps) {
        TxSigner admin = signerProvider.admin();
        String adminAddress = admin.address();
        DealSettings deal = dealSettings(request);
        Whitelist whitelist = whitelist(adminAddress, request.whitelistAddresses());

        // ---- pre-flight: decide what to deploy and check everything before the first transaction
        PlatformContracts platform = platformService.loadReusablePlatform(adminAddress);
        checkTokenNameIsFree(platform, adminAddress, deal.tokenName());
        steps.run("Step 0: estimate gas and check the admin ETH balance",
                () -> checkAdminCanPayForGas(steps, platform, adminAddress, deal, whitelist));

        // ---- steps 1-6: the shared platform
        platformService.deployMissingContracts(platform, admin, steps);

        // ---- step 7: the deal
        TrexSuiteRequest suite = new TrexSuiteRequest(adminAddress, deal.tokenName(), deal.tokenSymbol(), deal.decimals(),
                platform.supplyLimitModule, deal.supplyLimit());
        String tokenAddress = steps.run("Step 7: deploy the deal (gateway.deployTREXSuite)", () -> {
            steps.tx(contractClient.deployTrexSuite(admin, platform.gateway, suite));
            String newToken = contractClient.getDeployedToken(platform.trexFactory, adminAddress, deal.tokenName());
            if (newToken.equalsIgnoreCase(ContractClient.ZERO_ADDRESS)) {
                throw new ApiException(HttpStatus.BAD_GATEWAY, "Factory returned no token for deal '" + deal.tokenName() + "'");
            }
            return newToken;
        });
        String identityRegistry = contractClient.getIdentityRegistry(tokenAddress);
        String compliance = contractClient.getCompliance(tokenAddress);

        // ---- step 8: whitelist (each wallet is registered as its own identity)
        steps.run("Step 8: whitelist wallets (batchRegisterIdentity)",
                () -> steps.tx(contractClient.batchRegisterIdentity(admin, identityRegistry, whitelist.allWallets())));

        // The deal is usable from here on: save it now, so a failure while funding does not lose it.
        Instant deployedAt = Instant.now();
        stateStore.save(deploymentState(platform, adminAddress, deal, tokenAddress, identityRegistry, compliance,
                whitelist.allWallets(), List.of(), deployedAt));

        // ---- funding: EURd test cash for every investor
        List<String> funded = new ArrayList<>();
        steps.run("Fund whitelisted wallets with EURd", () -> {
            for (String investor : whitelist.investors()) {
                steps.tx(contractClient.mint(admin, platform.cashToken, investor, deal.fundingPerWalletRaw()));
                funded.add(investor);
            }
        });

        DeploymentState state = deploymentState(platform, adminAddress, deal, tokenAddress, identityRegistry, compliance,
                whitelist.allWallets(), funded, deployedAt);
        stateStore.save(state);
        return state;
    }

    // ================================================================== pre-flight checks

    private DealSettings dealSettings(DeployRequest request) {
        AppProperties.Deal defaults = appProperties.deal();
        return new DealSettings(
                isBlank(request.tokenName()) ? defaults.tokenName() : request.tokenName(),
                isBlank(request.tokenSymbol()) ? defaults.tokenSymbol() : request.tokenSymbol(),
                defaults.decimals(),
                request.supplyLimit() != null ? request.supplyLimit() : defaults.supplyLimit(),
                eurdToRaw(request.pricePerBondEurd() != null ? request.pricePerBondEurd() : defaults.pricePerBondEurd()),
                eurdToRaw(request.fundPerWalletEurd() != null ? request.fundPerWalletEurd() : defaults.fundPerWalletEurd()));
    }

    /** Admin first, then the requested wallets without duplicates (an identity can be registered only once). */
    private Whitelist whitelist(String adminAddress, List<String> requestedAddresses) {
        Map<String, String> walletsByLowercase = new LinkedHashMap<>();
        walletsByLowercase.put(adminAddress.toLowerCase(), adminAddress);
        List<String> investors = new ArrayList<>();
        for (String requested : requestedAddresses) {
            String wallet = ContractClient.toChecksumAddress(requested);
            if (walletsByLowercase.putIfAbsent(wallet.toLowerCase(), wallet) == null) {
                investors.add(wallet);
            }
        }
        if (investors.isEmpty()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "whitelistAddresses must contain at least one address other than the admin wallet");
        }
        return new Whitelist(new ArrayList<>(walletsByLowercase.values()), investors);
    }

    /** A reused factory already holds earlier deals, and a token name can be used only once per admin. */
    private void checkTokenNameIsFree(PlatformContracts platform, String adminAddress, String tokenName) {
        if (platform.trexFactory == null) {
            return; // a new factory is deployed in this run, so every name is free
        }
        String existingToken = contractClient.getDeployedToken(platform.trexFactory, adminAddress, tokenName);
        if (!existingToken.equalsIgnoreCase(ContractClient.ZERO_ADDRESS)) {
            throw new ApiException(HttpStatus.CONFLICT, "A deal named '" + tokenName + "' was already deployed by this admin (token "
                    + existingToken + "). Pass a different tokenName.");
        }
    }

    /**
     * Step 0: estimates the gas of every transaction below, shows the estimate in the job progress and stops the
     * deployment (before anything is sent) if the admin's ETH balance is too low.
     */
    private void checkAdminCanPayForGas(StepRecorder steps, PlatformContracts platform, String adminAddress,
                                        DealSettings deal, Whitelist whitelist) {
        TrexSuiteRequest suite = new TrexSuiteRequest(adminAddress, deal.tokenName(), deal.tokenSymbol(), deal.decimals(),
                platform.supplyLimitModule, deal.supplyLimit());
        GasEstimate estimate = gasEstimator.estimateDeployment(platform, adminAddress, suite,
                whitelist.allWallets().size(), whitelist.investors(), deal.fundingPerWalletRaw());
        BigInteger balance = contractClient.ethBalance(adminAddress);

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("adminAddress", adminAddress);
        details.put("adminBalanceEth", formatEth(balance));
        details.put("totalGas", estimate.totalGas());
        details.put("baseFeeGwei", formatGwei(estimate.baseFeePerGas()));
        details.put("priorityFeeGwei", formatGwei(estimate.priorityFeePerGas()));
        details.put("maxFeeGwei", formatGwei(estimate.maxFeePerGas()));
        details.put("expectedCostEth", formatEth(estimate.expectedCostWei()));
        details.put("requiredBalanceEth", formatEth(estimate.requiredBalanceWei()));
        details.put("transactions", estimate.transactions());
        steps.details(details);
        log.info("Deployment needs ~{} gas: expected cost {} ETH, required balance {} ETH, admin has {} ETH",
                estimate.totalGas(), formatEth(estimate.expectedCostWei()), formatEth(estimate.requiredBalanceWei()), formatEth(balance));

        if (balance.compareTo(estimate.requiredBalanceWei()) < 0) {
            BigInteger missing = estimate.requiredBalanceWei().subtract(balance);
            throw new ApiException(HttpStatus.BAD_REQUEST, "The admin/registrar/B&D address " + adminAddress + " has "
                    + formatEth(balance) + " ETH, but this deployment needs up to " + formatEth(estimate.requiredBalanceWei())
                    + " ETH (" + estimate.totalGas() + " gas at up to " + formatGwei(estimate.maxFeePerGas())
                    + " gwei; expected cost at current fees " + formatEth(estimate.expectedCostWei())
                    + " ETH). Fund it with at least " + formatEth(missing) + " more ETH.");
        }
    }

    // ================================================================== helpers

    private static DeploymentState deploymentState(PlatformContracts platform, String adminAddress, DealSettings deal,
                                                   String token, String identityRegistry, String compliance,
                                                   List<String> whitelisted, List<String> funded, Instant deployedAt) {
        return new DeploymentState(
                adminAddress, platform.implementationAuthority, platform.idFactory, platform.trexFactory, platform.gateway,
                platform.supplyLimitModule, platform.cashToken, platform.dvdManager,
                token, identityRegistry, compliance, deal.tokenName(), deal.tokenSymbol(), deal.supplyLimit(),
                deal.pricePerBondRaw(), whitelisted, funded, deployedAt);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
