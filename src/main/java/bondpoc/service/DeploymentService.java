package bondpoc.service;

import static bondpoc.model.Amounts.formatEth;
import static bondpoc.model.Amounts.formatGwei;

import static bondpoc.chain.Contracts.ZERO_ADDRESS;

import bondpoc.api.ApiException;
import bondpoc.chain.CashToken;
import bondpoc.chain.CashTokens;
import bondpoc.chain.ChainClient;
import bondpoc.chain.Contracts;
import bondpoc.chain.GasEstimator;
import bondpoc.chain.GasEstimator.GasEstimate;
import bondpoc.chain.SignerProvider;
import bondpoc.chain.contracts.IdentityRegistry;
import bondpoc.chain.contracts.MockCashToken;
import bondpoc.chain.contracts.SupplyLimitModule;
import bondpoc.chain.contracts.TREXFactory;
import bondpoc.chain.contracts.TREXGateway;
import bondpoc.chain.contracts.TREXGateway.ClaimDetails;
import bondpoc.chain.contracts.TREXGateway.TokenDetails;
import bondpoc.chain.contracts.Token;
import bondpoc.config.AppProperties;
import bondpoc.dto.DeployRequest;
import bondpoc.model.PlatformContracts;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.web3j.crypto.Keys;
import org.web3j.utils.Numeric;

/**
 * Deploys a new deal (POST /api/deployments):
 * <pre>
 *   pre-flight  check the request, the token name and the admin's ETH balance (Step 0) - nothing is sent yet
 *   steps 1-6   the shared platform - deployed once, reused afterwards (see {@link PlatformService})
 *   step 7      the deal: token, identity registry and compliance, through the gateway
 *   step 8      whitelist the wallets
 *   funding     mint test cash (the step 6 stablecoin) to the investors
 * </pre>
 * Minting bonds and settlement are separate calls ({@link BondService}, {@link SettlementService}).
 */
@Service
public class DeploymentService {
    private static final Logger log = LoggerFactory.getLogger(DeploymentService.class);

    private final Contracts contracts;
    private final ChainClient chainClient;
    private final GasEstimator gasEstimator;
    private final CashTokens cashTokens;
    private final PlatformService platformService;
    private final SignerProvider signerProvider;
    private final StateStore stateStore;
    private final AppProperties appProperties;

    public DeploymentService(Contracts contracts, ChainClient chainClient, GasEstimator gasEstimator, CashTokens cashTokens,
                             PlatformService platformService, SignerProvider signerProvider, StateStore stateStore,
                             AppProperties appProperties) {
        this.cashTokens = cashTokens;
        this.contracts = contracts;
        this.chainClient = chainClient;
        this.gasEstimator = gasEstimator;
        this.platformService = platformService;
        this.signerProvider = signerProvider;
        this.stateStore = stateStore;
        this.appProperties = appProperties;
    }

    /**
     * The deal settings: values from the request, or the defaults from application.yml (app.deal.*). The cash amounts
     * are in whole cash tokens; {@link #inCashToken} converts them once the cash token (and its decimals) is known.
     */
    private record DealSettings(String tokenName, String tokenSymbol, int decimals, long supplyLimit,
                                BigDecimal pricePerBond, BigDecimal cashPerWallet) {}

    /** The deal's cash amounts in raw units of the cash token. */
    private record CashAmounts(CashToken token, BigInteger pricePerBondRaw, BigInteger cashPerWalletRaw) {}

    /** Wallets to whitelist (admin first) and the investors among them (everyone except the admin). */
    private record Whitelist(List<String> allWallets, List<String> investors) {}

    public DeploymentState deploy(DeployRequest request, StepRecorder steps) {
        String adminAddress = signerProvider.admin().address();
        DealSettings deal = dealSettings(request);
        Whitelist whitelist = whitelist(adminAddress, request.whitelistAddresses());

        // ---- pre-flight: decide what to deploy and check everything before the first transaction
        PlatformContracts platform = platformService.loadReusablePlatform(adminAddress);
        checkTokenNameIsFree(platform, adminAddress, deal.tokenName());
        steps.run("Step 0: estimate gas and check the admin ETH balance",
                () -> checkAdminCanPayForGas(steps, platform, adminAddress, deal, whitelist));

        // ---- steps 1-6: the shared platform
        platformService.deployMissingContracts(platform, adminAddress, steps);

        // The cash token exists now: convert the deal's cash amounts with its decimals() (checked in Step 0 already
        // when the cash token was reused)
        CashAmounts cash = inCashToken(platform.cashToken, deal);

        // ---- step 7: the deal (token, identity registry + storage, compliance and the token's identity)
        String tokenAddress = steps.run("Step 7: deploy the deal (gateway.deployTREXSuite)", () -> {
            TREXGateway gateway = contracts.load(TREXGateway::load, platform.gateway);
            steps.tx(contracts.send("gateway.deployTREXSuite",
                    gateway.deployTREXSuite(tokenDetails(adminAddress, deal, platform.supplyLimitModule), ClaimDetails.none())));
            String newToken = deployedToken(platform, adminAddress, deal.tokenName());
            if (newToken.equalsIgnoreCase(ZERO_ADDRESS)) {
                throw new ApiException(HttpStatus.BAD_GATEWAY, "Factory returned no token for deal '" + deal.tokenName() + "'");
            }
            return newToken;
        });
        Token token = contracts.load(Token::load, tokenAddress);
        String identityRegistry = contracts.call(token.identityRegistry());
        String compliance = contracts.call(token.compliance());

        // ---- step 8: whitelist (each wallet is registered as its own identity, country 0)
        List<String> wallets = whitelist.allWallets();
        steps.run("Step 8: whitelist wallets (batchRegisterIdentity)", () -> steps.tx(contracts.send(
                "identityRegistry.batchRegisterIdentity", contracts.load(IdentityRegistry::load, identityRegistry)
                        .batchRegisterIdentity(wallets, wallets, Collections.nCopies(wallets.size(), BigInteger.ZERO)))));

        // The deal is usable from here on: save it now, so a failure while funding does not lose it.
        Instant deployedAt = Instant.now();
        stateStore.save(deploymentState(platform, adminAddress, deal, cash, tokenAddress, identityRegistry, compliance,
                whitelist.allWallets(), List.of(), deployedAt));

        // ---- funding: test cash for every investor
        List<String> funded = new ArrayList<>();
        steps.run("Fund whitelisted wallets with " + cash.token().symbol(), () -> {
            MockCashToken cashToken = contracts.load(MockCashToken::load, platform.cashToken);
            for (String investor : whitelist.investors()) {
                steps.tx(contracts.send("mint(" + investor + ")", cashToken.mint(investor, cash.cashPerWalletRaw())));
                funded.add(investor);
            }
        });

        DeploymentState state = deploymentState(platform, adminAddress, deal, cash, tokenAddress, identityRegistry,
                compliance, whitelist.allWallets(), funded, deployedAt);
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
                request.pricePerBond() != null ? request.pricePerBond() : defaults.pricePerBond(),
                request.cashPerWallet() != null ? request.cashPerWallet() : defaults.cashPerWallet());
    }

    /** The deal's cash amounts in raw units, using the cash token's decimals() (rejects too many decimals). */
    private CashAmounts inCashToken(String cashTokenAddress, DealSettings deal) {
        CashToken token = cashTokens.get(cashTokenAddress);
        return new CashAmounts(token, token.toRaw(deal.pricePerBond()), token.toRaw(deal.cashPerWallet()));
    }

    /** Admin first, then the requested wallets without duplicates (an identity can be registered only once). */
    private Whitelist whitelist(String adminAddress, List<String> requestedAddresses) {
        Map<String, String> walletsByLowercase = new LinkedHashMap<>();
        walletsByLowercase.put(adminAddress.toLowerCase(), adminAddress);
        List<String> investors = new ArrayList<>();
        for (String requested : requestedAddresses) {
            String wallet = Keys.toChecksumAddress(requested);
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
        String existingToken = deployedToken(platform, adminAddress, tokenName);
        if (!existingToken.equalsIgnoreCase(ZERO_ADDRESS)) {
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
        // deployTREXSuite can only be simulated when the supply limit module it attaches already exists
        TokenDetails tokenDetails = platform.supplyLimitModule == null
                ? null : tokenDetails(adminAddress, deal, platform.supplyLimitModule);
        // A reused cash token: check the deal's amounts against its decimals now, before anything is sent. A new one is
        // deployed in step 6; its mints are then budgeted instead of simulated.
        BigInteger cashPerWalletRaw = platform.cashToken == null ? null : inCashToken(platform.cashToken, deal).cashPerWalletRaw();
        GasEstimate estimate = gasEstimator.estimateDeployment(platform, adminAddress, tokenDetails,
                whitelist.allWallets().size(), whitelist.investors(), cashPerWalletRaw);
        BigInteger balance = chainClient.balance(adminAddress);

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

    /**
     * The deal's token settings for deployTREXSuite: the admin is owner, registry agent and token agent, and the supply
     * limit module is attached with {@code setSupplyLimit}. The factory deploys a new identity registry storage and
     * creates the token's identity (both zero addresses).
     */
    private TokenDetails tokenDetails(String adminAddress, DealSettings deal, String supplyLimitModule) {
        String setSupplyLimit = contracts.load(SupplyLimitModule::load, supplyLimitModule)
                .setSupplyLimit(BigInteger.valueOf(deal.supplyLimit())).encodeFunctionCall();
        return new TokenDetails(adminAddress, deal.tokenName(), deal.tokenSymbol(), deal.decimals(),
                ZERO_ADDRESS, ZERO_ADDRESS,
                List.of(adminAddress), List.of(adminAddress),
                List.of(supplyLimitModule), List.of(Numeric.hexStringToByteArray(setSupplyLimit)));
    }

    /**
     * The token the factory created for a deal, or the zero address. The gateway uses salt = owner address
     * (lowercase hex) + token name, so a name can be used only once per owner.
     */
    private String deployedToken(PlatformContracts platform, String adminAddress, String tokenName) {
        return contracts.call(contracts.load(TREXFactory::load, platform.trexFactory)
                .getToken(adminAddress.toLowerCase() + tokenName));
    }

    private static DeploymentState deploymentState(PlatformContracts platform, String adminAddress, DealSettings deal,
                                                   CashAmounts cash, String token, String identityRegistry,
                                                   String compliance, List<String> whitelisted, List<String> funded,
                                                   Instant deployedAt) {
        return new DeploymentState(
                adminAddress, platform.implementationAuthority, platform.idFactory, platform.trexFactory, platform.gateway,
                platform.supplyLimitModule, platform.cashToken, platform.dvdManager,
                token, identityRegistry, compliance, deal.tokenName(), deal.tokenSymbol(), deal.supplyLimit(),
                cash.pricePerBondRaw(), whitelisted, funded, deployedAt);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
