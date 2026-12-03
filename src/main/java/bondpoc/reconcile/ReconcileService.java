package bondpoc.reconcile;

import bondpoc.api.ApiException;
import bondpoc.chain.CashTokens;
import bondpoc.chain.ChainClient;
import bondpoc.config.ReconcileProperties;
import bondpoc.events.RpcLogFetcher;
import bondpoc.events.HeadNotReachedException;
import bondpoc.events.SyncCheckpointService;
import bondpoc.model.PlatformContracts;
import bondpoc.reconcile.FactoryEventHandler.DeployedEvent;
import bondpoc.reconcile.FactoryEventHandler.PermissionEvent;
import bondpoc.reconcile.FactoryEventHandler.ScanContext;
import bondpoc.reconcile.ReconcileStore.ChainDeal;
import bondpoc.service.DeploymentState;
import bondpoc.service.OperationGuard;
import bondpoc.service.PlatformStore;
import bondpoc.service.StateStore;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.web3j.protocol.core.DefaultBlockParameter;
import org.web3j.protocol.core.methods.request.EthFilter;
import org.web3j.protocol.core.methods.response.Log;

/**
 * Checks that what the backend believes about the platform and its deals matches the chain, and repairs what the policies
 * (app.reconcile.*) allow. Read-only on-chain: it never sends a transaction.
 *
 * <p>Each run:
 * <ol>
 *   <li><b>Factory scan</b> (A, E): the factory's and the gateway's events since the last run (own checkpoint), batched.
 *       The handlers ({@link FactoryEventHandlers}) pick out new deals, who asked for them, and permission changes.</li>
 *   <li><b>Platform</b> (D, E): the factory is still owned by the gateway, the gateway still points at it, the admin is
 *       still a deployer, public deployment is off. Read after the scan, so the current state wins over a past event.</li>
 *   <li><b>Deals</b> (A, B, C): every deal our admin created is compared with the saved one - no RPC, the event has the
 *       data - and missing ones are imported. A saved deal the events do not know (it predates the scan, or does not
 *       exist) is looked at once on-chain, and then counts as confirmed.</li>
 * </ol>
 * The live listener should deliver every update; this is the safety net for when something slipped.
 */
@Service
public class ReconcileService {
    private static final Logger log = LoggerFactory.getLogger(ReconcileService.class);
    static final String CHECKPOINT_KEY = "factory-reconcile";

    /** Outcome of one run. {@code SKIPPED} = another operation was running, nothing was done. */
    public record Result(long runId, String status, Long fromBlock, Long toBlock, int chainDeals, int localDeals,
                         int repaired, String message) {}

    private static final class Progress {
        final long runId;
        int repaired;
        Long from;
        Long to;

        Progress(long runId) {
            this.runId = runId;
        }
    }

    private final ReconcileProperties properties;
    private final ChainClient chain;
    private final ChainReads reads;
    private final RpcLogFetcher fetcher;
    private final PlatformStore platforms;
    private final StateStore stateStore;
    private final SyncCheckpointService checkpoints;
    private final ReconcileStore store;
    private final DealImporter importer;
    private final OperationGuard guard;
    private final CashTokens cashTokens;
    private final List<FactoryEventHandler> handlers = FactoryEventHandlers.all();

    public ReconcileService(ReconcileProperties properties, ChainClient chain, ChainReads reads, RpcLogFetcher fetcher,
                            PlatformStore platforms, StateStore stateStore, SyncCheckpointService checkpoints,
                            ReconcileStore store, DealImporter importer, OperationGuard guard, CashTokens cashTokens) {
        this.properties = properties;
        this.chain = chain;
        this.reads = reads;
        this.fetcher = fetcher;
        this.platforms = platforms;
        this.stateStore = stateStore;
        this.checkpoints = checkpoints;
        this.store = store;
        this.importer = importer;
        this.guard = guard;
        this.cashTokens = cashTokens;
    }

    /** One run. Skipped (not an error) while a deployment / mint / settlement is running: they share the admin wallet. */
    public Result run(String trigger) {
        if (!guard.tryAcquire()) {
            return new Result(0, "SKIPPED", null, null, 0, 0, 0, "Another deployment / mint / settlement is running");
        }
        try {
            return runLocked(trigger);
        } finally {
            guard.release();
        }
    }

    private Result runLocked(String trigger) {
        Progress progress = new Progress(store.startRun(trigger));
        try {
            long chainId = chain.chainId();
            PlatformContracts platform = platforms.load(chainId);
            if (platform.trexFactory == null || platform.gateway == null || platform.admin == null) {
                return finish(progress, "OK", "No factory and gateway are saved for chain " + chainId + ": nothing to reconcile");
            }
            long head = fetcher.latestBlockNumber();
            scanFactory(progress, platform, head);
            checkPlatform(progress, platform); // after the scan: what the chain says now has the last word on a past event
            reconcileDeals(progress, platform, head);
            return finish(progress, "OK", null);
        } catch (HeadNotReachedException e) {
            log.debug("Reconciliation deferred: {}", e.getMessage());
            return finish(progress, "DEFERRED", e.getMessage());
        } catch (RuntimeException e) {
            log.warn("Reconciliation failed: {}", e.getMessage());
            return finish(progress, "FAILED", e.getMessage());
        }
    }

    private Result finish(Progress progress, String status, String message) {
        int chainDeals = store.deals().size();
        int localDeals = stateStore.all().size();
        store.finishRun(progress.runId, status, progress.from, progress.to, chainDeals, localDeals, progress.repaired, message);
        return new Result(progress.runId, status, progress.from, progress.to, chainDeals, localDeals, progress.repaired, message);
    }

    // ================================================================== D: the platform

    private void checkPlatform(Progress progress, PlatformContracts platform) {
        String factory = platform.trexFactory;
        String gateway = platform.gateway;
        expect(progress, "WIRING", "factory.owner", same(reads.address(factory, "owner"), gateway),
                "The factory " + factory + " is no longer owned by the gateway " + gateway + ": nobody can deploy deals through it");
        expect(progress, "WIRING", "gateway.getFactory", same(reads.address(gateway, "getFactory"), factory),
                "The gateway " + gateway + " no longer points at the factory " + factory);
        if (platform.implementationAuthority != null) {
            expect(progress, "WIRING", "factory.getImplementationAuthority",
                    same(reads.address(factory, "getImplementationAuthority"), platform.implementationAuthority),
                    "The factory uses another implementation authority than the saved " + platform.implementationAuthority);
        }
        if (platform.idFactory != null) {
            expect(progress, "WIRING", "factory.getIdFactory", same(reads.address(factory, "getIdFactory"), platform.idFactory),
                    "The factory uses another ID factory than the saved " + platform.idFactory);
        }
        expect(progress, "PERMISSION", "admin-is-deployer", reads.bool(gateway, "isDeployer", platform.admin),
                "Our admin " + platform.admin + " is no longer a deployer on the gateway: deployments will be refused");
        expect(progress, "PERMISSION", "public-deployment", !reads.bool(gateway, "getPublicDeploymentStatus"),
                "Public deployment is switched on: anyone can deploy deals through the gateway");
    }

    /** Raises the finding if the condition does not hold, resolves it if it does. */
    private void expect(Progress progress, String type, String subject, boolean ok, String detail) {
        if (ok) {
            store.resolve(progress.runId, type, subject);
        } else {
            store.raise(progress.runId, type, subject, "WARN", detail);
        }
    }

    // ================================================================== A, E: the factory's events

    private void scanFactory(Progress progress, PlatformContracts platform, long head) {
        Long checkpoint = checkpoints.lastProcessedBlock(CHECKPOINT_KEY).orElse(null);
        long from;
        if (checkpoint != null) {
            from = checkpoint + 1;
        } else if (properties.startBlock() != null) {
            from = properties.startBlock();
        } else if (platform.factoryBlock != null || platform.gatewayBlock != null) {
            from = Math.min(platform.factoryBlock != null ? platform.factoryBlock : Long.MAX_VALUE,
                    platform.gatewayBlock != null ? platform.gatewayBlock : Long.MAX_VALUE);
        } else {
            store.raise(progress.runId, "NO_START_BLOCK", "factory", "INFO", "The block the factory was deployed in is not known, so "
                    + "deals created before block " + head + " were not searched. Set RECONCILE_START_BLOCK to the factory's deployment "
                    + "block (and clear the checkpoint) to search from there; deals created from now on are found.");
            checkpoints.advance(CHECKPOINT_KEY, head);
            return;
        }
        progress.from = from;
        progress.to = head;
        List<String> addresses = List.of(platform.trexFactory.toLowerCase(), platform.gateway.toLowerCase());
        long batch = Math.max(properties.batchSize(), 1);
        for (long start = from; start <= head; start += batch) {
            long end = Math.min(start + batch - 1, head);
            EthFilter filter = new EthFilter(DefaultBlockParameter.valueOf(BigInteger.valueOf(start)),
                    DefaultBlockParameter.valueOf(BigInteger.valueOf(end)), addresses);
            ScanContext context = new ScanContext();
            for (Log event : fetcher.fetchLogs(filter)) {
                if (event.getTopics().isEmpty()) {
                    continue;
                }
                for (FactoryEventHandler handler : handlers) {
                    if (handler.topic().equalsIgnoreCase(event.getTopics().get(0))) {
                        handler.handle(event, context);
                    }
                }
            }
            applyBatch(progress, platform, context);
            checkpoints.advance(CHECKPOINT_KEY, end);
        }
    }

    private void applyBatch(Progress progress, PlatformContracts platform, ScanContext context) {
        for (PermissionEvent event : context.permissions) {
            switch (event.kind()) {
                case DEPLOYER_ADDED -> {
                    if (!event.subject().equalsIgnoreCase(platform.admin)) {
                        store.raise(progress.runId, "PERMISSION", "deployer:" + event.subject(), "WARN",
                                "The address " + event.subject() + " was added as a deployer on the gateway (block " + event.block()
                                        + "): it can create deals through the factory");
                    }
                }
                case DEPLOYER_REMOVED -> {
                    if (event.subject().equalsIgnoreCase(platform.admin)) {
                        store.raise(progress.runId, "PERMISSION", "admin-is-deployer", "WARN",
                                "Our admin " + platform.admin + " was removed as a deployer on the gateway (block " + event.block() + ")");
                    } else {
                        store.resolve(progress.runId, "PERMISSION", "deployer:" + event.subject());
                    }
                }
                case PUBLIC_DEPLOYMENT -> expect(progress, "PERMISSION", "public-deployment", !event.flag(),
                        "Public deployment was switched on (block " + event.block() + "): anyone can deploy deals through the gateway");
            }
        }
        for (DeployedEvent deployed : context.deployed) {
            String requester = context.requesterByTransaction.get(deployed.transactionHash());
            store.upsertDeal(new ChainDeal(deployed.token(), deployed.identityRegistry(), deployed.compliance(), requester,
                    deployed.block(), deployed.transactionHash()));
            if (requester == null) {
                store.raise(progress.runId, "FOREIGN_DEAL", deployed.token(), "INFO",
                        "Deal " + deployed.token() + " has no gateway event, so who deployed it is unknown: not imported");
            } else if (!requester.equalsIgnoreCase(platform.admin)) {
                store.raise(progress.runId, "FOREIGN_DEAL", deployed.token(), "WARN", "Deal " + deployed.token()
                        + " was deployed through the gateway by " + requester + ", not by our admin: not imported");
            }
        }
    }

    // ================================================================== A, B, C: the deals

    private void reconcileDeals(Progress progress, PlatformContracts platform, long head) {
        Map<String, ChainDeal> ours = new LinkedHashMap<>();
        for (ChainDeal deal : store.deals()) {
            if (platform.admin.equalsIgnoreCase(deal.requester())) {
                ours.put(deal.token().toLowerCase(), deal);
            }
        }
        for (ChainDeal onChain : ours.values()) {
            DeploymentState local = find(onChain.token());
            if (local == null) {
                missingLocally(progress, platform, onChain, head);
            } else {
                compare(progress, local, onChain.identityRegistry(), onChain.compliance(), null, null, "the factory's event");
            }
        }
        for (DeploymentState local : stateStore.all()) {
            if (!ours.containsKey(local.token().toLowerCase())) {
                lookUp(progress, platform, local);
            }
        }
    }

    /** A deal on-chain (by our admin) that is not saved. */
    private void missingLocally(Progress progress, PlatformContracts platform, ChainDeal onChain, long head) {
        if (!properties.missing().equals("import")) {
            store.raise(progress.runId, "MISSING_LOCALLY", onChain.token(), "WARN", "The deal " + onChain.token()
                    + " was created through the factory by our admin but is not saved in the backend (policy report-only)");
            return;
        }
        DealImporter.Imported imported = importer.importDeal(platform, onChain, head);
        stateStore.save(imported.deal());
        progress.repaired++;
        store.recordRepair(progress.runId, "MISSING_LOCALLY", onChain.token(), "Imported the deal " + imported.deal().tokenName()
                + " (" + onChain.token() + ") from the chain. Its price per bond is not known: set it with POST "
                + "/api/reconciliation/deals/" + onChain.token() + "/price before it can be settled. " + imported.note());
    }

    /**
     * A saved deal the factory events do not know: it has code on-chain or it does not (B), and its details match or
     * not (C). A deal that checks out is remembered as confirmed, so it is not read again.
     */
    private void lookUp(Progress progress, PlatformContracts platform, DeploymentState local) {
        String token = local.token();
        if (!chain.hasCode(token)) {
            switch (properties.orphan()) {
                case "remove" -> {
                    stateStore.remove(token);
                    progress.repaired++;
                    store.recordRepair(progress.runId, "ORPHAN", token, "Removed the saved deal " + local.tokenName() + " (" + token
                            + "): it has no contract code on this chain (policy remove)");
                }
                case "ignore" -> { }
                default -> store.raise(progress.runId, "ORPHAN", token, "WARN", "The saved deal " + local.tokenName() + " (" + token
                        + ") has no contract code on this chain: it was never deployed here, or the chain was reset");
            }
            return;
        }
        store.resolve(progress.runId, "ORPHAN", token);
        String identityRegistry = reads.address(token, "identityRegistry");
        String compliance = reads.address(token, "compliance");
        String name = reads.text(token, "name");
        String symbol = reads.text(token, "symbol");
        if (compare(progress, local, identityRegistry, compliance, name, symbol, "the token on-chain")) {
            store.upsertDeal(new ChainDeal(token, identityRegistry, compliance, platform.admin, null, null));
        }
    }

    /**
     * The on-chain fields of a saved deal against the chain's. With the chain-wins policy the saved deal takes the chain's
     * values (the price and the other off-chain fields stay).
     *
     * @param name, symbol null = not read, not compared
     * @return true if the saved deal now matches the chain
     */
    private boolean compare(Progress progress, DeploymentState local, String identityRegistry, String compliance, String name,
                            String symbol, String source) {
        List<String> differences = new ArrayList<>();
        if (!same(local.identityRegistry(), identityRegistry)) {
            differences.add("identity registry " + local.identityRegistry() + " -> " + identityRegistry);
        }
        if (!same(local.compliance(), compliance)) {
            differences.add("compliance " + local.compliance() + " -> " + compliance);
        }
        if (name != null && !name.equals(local.tokenName())) {
            differences.add("name '" + local.tokenName() + "' -> '" + name + "'");
        }
        if (symbol != null && !symbol.equals(local.tokenSymbol())) {
            differences.add("symbol '" + local.tokenSymbol() + "' -> '" + symbol + "'");
        }
        if (differences.isEmpty()) {
            store.resolve(progress.runId, "DETAILS_MISMATCH", local.token());
            return true;
        }
        String detail = "The saved deal " + local.tokenName() + " (" + local.token() + ") differs from " + source + ": "
                + String.join("; ", differences);
        if (properties.details().equals("chain-wins")) {
            stateStore.update(local.withChainFields(identityRegistry, compliance, name != null ? name : local.tokenName(),
                    symbol != null ? symbol : local.tokenSymbol()));
            progress.repaired++;
            store.recordRepair(progress.runId, "DETAILS_MISMATCH", local.token(), detail + " - the saved deal now has the chain's values");
            return true;
        }
        store.raise(progress.runId, "DETAILS_MISMATCH", local.token(), "WARN", detail + " (policy report-only)");
        return false;
    }

    // ================================================================== price of an imported deal

    /** Sets the price per bond of a deal (an imported one has none), in whole cash tokens. */
    public DeploymentState setPrice(String tokenAddress, BigDecimal pricePerBond) {
        DeploymentState deal = stateStore.require(tokenAddress);
        BigInteger raw = cashTokens.get(deal.cashToken()).toRaw(pricePerBond);
        if (raw.signum() <= 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "The price per bond must be positive");
        }
        DeploymentState updated = deal.withPrice(raw);
        stateStore.update(updated);
        return updated;
    }

    // ================================================================== helpers

    private DeploymentState find(String token) {
        return stateStore.all().stream().filter(deal -> deal.token().equalsIgnoreCase(token)).findFirst().orElse(null);
    }

    private static boolean same(String a, String b) {
        return a != null && a.equalsIgnoreCase(b);
    }
}
