package bondpoc.reconcile;

import bondpoc.chain.ChainException;
import bondpoc.chain.contracts.IdentityRegistry;
import bondpoc.events.RpcLogFetcher;
import bondpoc.model.PlatformContracts;
import bondpoc.config.ReconcileProperties;
import bondpoc.reconcile.ReconcileStore.ChainDeal;
import bondpoc.service.DeploymentState;
import java.math.BigInteger;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.web3j.abi.EventEncoder;
import org.web3j.protocol.core.DefaultBlockParameter;
import org.web3j.protocol.core.methods.request.EthFilter;
import org.web3j.protocol.core.methods.response.Log;

/**
 * Builds the backend's record of a deal that exists on-chain but is not saved. What the chain tells is filled in: the
 * addresses, the token's name and symbol, the supply limit and the whitelisted wallets. What exists only in the backend
 * cannot be rebuilt: the price per bond stays {@code null} (settlement and cash approval refuse the deal until
 * someone sets it) and the list of funded wallets is empty.
 */
@Component
public class DealImporter {
    private static final Logger log = LoggerFactory.getLogger(DealImporter.class);
    private static final String REGISTERED = EventEncoder.encode(IdentityRegistry.IDENTITYREGISTERED_EVENT);
    private static final String REMOVED = EventEncoder.encode(IdentityRegistry.IDENTITYREMOVED_EVENT);

    /** What the importer could not read, for the finding that reports the import. */
    public record Imported(DeploymentState deal, String note) {}

    private final ChainReads reads;
    private final RpcLogFetcher fetcher;
    private final ReconcileProperties properties;

    public DealImporter(ChainReads reads, RpcLogFetcher fetcher, ReconcileProperties properties) {
        this.reads = reads;
        this.fetcher = fetcher;
        this.properties = properties;
    }

    public Imported importDeal(PlatformContracts platform, ChainDeal deal, long head) {
        String name = reads.text(deal.token(), "name");
        String symbol = reads.text(deal.token(), "symbol");
        StringBuilder note = new StringBuilder();

        BigInteger supplyLimit = BigInteger.ZERO;
        if (platform.supplyLimitModule != null) {
            try {
                supplyLimit = reads.uint(platform.supplyLimitModule, "getSupplyLimit", deal.compliance());
            } catch (ChainException e) {
                note.append(" Supply limit unknown (").append(e.getMessage()).append(").");
            }
        }

        List<String> whitelisted = List.of();
        if (deal.blockNumber() != null) {
            try {
                whitelisted = whitelistedWallets(deal.identityRegistry(), deal.blockNumber(), head);
            } catch (ChainException e) {
                note.append(" Whitelist unknown (").append(e.getMessage()).append(").");
            }
        } else {
            note.append(" Whitelist unknown (the deployment block is not known).");
        }

        DeploymentState state = new DeploymentState(platform.admin, platform.implementationAuthority, platform.idFactory,
                platform.trexFactory, platform.gateway, platform.supplyLimitModule, platform.cashToken, platform.dvdManager,
                deal.token(), deal.identityRegistry(), deal.compliance(), name, symbol, supplyLimit.longValue(), null,
                whitelisted, List.of(), Instant.now());
        log.info("Imported deal {} ({}) from the chain", name, deal.token());
        return new Imported(state, note.toString().trim());
    }

    /** The wallets registered in the identity registry (IdentityRegistered minus IdentityRemoved, in order). */
    private List<String> whitelistedWallets(String registry, long fromBlock, long head) {
        Set<String> wallets = new LinkedHashSet<>();
        long batch = Math.max(properties.batchSize(), 1);
        for (long start = fromBlock; start <= head; start += batch) {
            EthFilter filter = new EthFilter(DefaultBlockParameter.valueOf(BigInteger.valueOf(start)),
                    DefaultBlockParameter.valueOf(BigInteger.valueOf(Math.min(start + batch - 1, head))), registry);
            filter.addOptionalTopics(REGISTERED, REMOVED);
            for (Log event : fetcher.fetchLogs(filter)) {
                String wallet = FactoryEventHandlers.address(event.getTopics().get(1));
                if (REGISTERED.equalsIgnoreCase(event.getTopics().get(0))) {
                    wallets.add(wallet);
                } else {
                    wallets.remove(wallet);
                }
            }
        }
        return List.copyOf(wallets);
    }
}
