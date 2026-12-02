package bondpoc.chain;

import bondpoc.config.AppProperties;
import java.math.BigDecimal;
import java.math.BigInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.tx.gas.ContractEIP1559GasProvider;
import org.web3j.tx.gas.CappedDynamicEIP1559GasProvider;
import org.web3j.tx.gas.StaticEIP1559GasProvider;
import org.web3j.utils.Convert;

/**
 * The one place where gas is decided: the gas provider of every contract wrapper, and the source of the gas limit and
 * fees of every transaction the backend sends or builds ({@link #forTransaction}).
 *
 * <p>The real provider is picked from the chain id the first time it is needed (so the app starts without reaching
 * the RPC node):
 * <ul>
 *   <li>a local test chain (app.chain.gas.local-chain-ids, by default 1337 Besu / Ganache dev and 31337 Hardhat /
 *       Anvil) -> web3j's {@link StaticEIP1559GasProvider}: fixed gas limit and max fee, no estimate needed;</li>
 *   <li>any other (public) chain -> web3j's {@link CappedDynamicEIP1559GasProvider} (web3j 6.1+): max fee = 2 x base fee
 *       + the node's eth_maxPriorityFeePerGas, both capped at app.chain.gas.dynamic-max-fee-gwei; the gas limit is not taken from it but estimated per transaction here
 *       (with ChainClient's lagging-node handling) plus app.chain.gas.gas-limit-buffer-percent.</li>
 * </ul>
 * app.chain.gas.strategy = static / dynamic overrides the choice. Only the static provider uses the configured
 * priority fee.
 */
public class ChainAwareGasProvider implements ContractEIP1559GasProvider {
    private static final Logger log = LoggerFactory.getLogger(ChainAwareGasProvider.class);

    private final ChainClient chainClient;
    private final Web3j web3j;
    private final AppProperties.Gas settings;
    private volatile ContractEIP1559GasProvider delegate;
    private volatile boolean staticGas;

    public ChainAwareGasProvider(ChainClient chainClient, Web3j web3j, AppProperties.Gas settings) {
        this.chainClient = chainClient;
        this.web3j = web3j;
        this.settings = settings;
    }

    // ================================================================== gas of one transaction

    /** Gas for a transaction from {@code from} to {@code to} (null = contract creation) with {@code data}. */
    public GasSettings forTransaction(String from, String to, String data) {
        return forTransaction(from, to, data, GasSettings.UNSET);
    }

    /**
     * Completes the gas a wrapper asked for (whatever is null is decided here):
     * <ul>
     *   <li>gas limit: the provider's, or eth_estimateGas + app.chain.gas.gas-limit-buffer-percent; never more than the
     *       block gas limit;</li>
     *   <li>fees: the provider's; the max fee is never below the tip (a node would reject it).</li>
     * </ul>
     */
    public GasSettings forTransaction(String from, String to, String data, GasSettings requested) {
        BigInteger gasLimit = GasSettings.isSet(requested.gasLimit()) ? requested.gasLimit() : fixedGasLimit();
        if (!GasSettings.isSet(gasLimit)) {
            BigInteger estimate = chainClient.estimateGas(from, to, data);
            gasLimit = estimate.multiply(BigInteger.valueOf(100L + settings.gasLimitBufferPercent())).divide(BigInteger.valueOf(100));
        }
        BigInteger blockGasLimit = chainClient.latestBlock().gasLimit();
        if (blockGasLimit != null && blockGasLimit.signum() > 0) {
            gasLimit = gasLimit.min(blockGasLimit);
        }

        BigInteger tip = GasSettings.isSet(requested.maxPriorityFeePerGas())
                ? requested.maxPriorityFeePerGas() : provider().getMaxPriorityFeePerGas();
        BigInteger maxFee = GasSettings.isSet(requested.maxFeePerGas())
                ? requested.maxFeePerGas() : provider().getMaxFeePerGas();
        return new GasSettings(gasLimit, tip, maxFee.max(tip));
    }

    /** The fees transactions are sent with right now, plus the current base fee (for cost estimates). */
    public FeeQuote feeQuote() {
        BigInteger tip = getMaxPriorityFeePerGas();
        return new FeeQuote(chainClient.latestBlock().baseFeePerGas(), tip, getMaxFeePerGas().max(tip));
    }

    // ================================================================== which provider

    /** The provider for the connected chain (resolved once). */
    public ContractEIP1559GasProvider provider() {
        ContractEIP1559GasProvider resolved = delegate;
        if (resolved == null) {
            synchronized (this) {
                if (delegate == null) {
                    delegate = choose(chainClient.chainId());
                }
                resolved = delegate;
            }
        }
        return resolved;
    }

    /** The static gas limit, or null on a dynamic chain (the transaction is estimated). */
    private BigInteger fixedGasLimit() {
        ContractEIP1559GasProvider resolved = provider();
        return staticGas ? resolved.getGasLimit() : null;
    }

    private ContractEIP1559GasProvider choose(long chainId) {
        String strategy = settings.strategy() == null ? "auto" : settings.strategy().trim().toLowerCase();
        boolean useStatic = switch (strategy) {
            case "static" -> true;
            case "dynamic" -> false;
            case "auto" -> settings.localChainIds() != null && settings.localChainIds().contains(chainId);
            default -> throw new IllegalStateException("app.chain.gas.strategy must be auto, static or dynamic, got: " + strategy);
        };
        staticGas = useStatic;
        if (useStatic) {
            log.info("Chain {}: static gas (limit {}, max fee {} gwei, priority fee {} gwei)", chainId,
                    settings.staticGasLimit(), settings.staticMaxFeeGwei(), settings.priorityFeeGwei());
            return new StaticEIP1559GasProvider(chainId, gwei(settings.staticMaxFeeGwei()), gwei(settings.priorityFeeGwei()),
                    BigInteger.valueOf(settings.staticGasLimit()));
        }
        log.info("Chain {}: dynamic gas (limit = estimate + {}%, max fee = 2 x base fee + the node's priority fee, capped at {} gwei)",
                chainId, settings.gasLimitBufferPercent(), settings.dynamicMaxFeeGwei());
        return new CappedDynamicEIP1559GasProvider(web3j, chainId, gwei(settings.dynamicMaxFeeGwei()));
    }

    private static BigInteger gwei(BigDecimal value) {
        return Convert.toWei(value, Convert.Unit.GWEI).toBigIntegerExact();
    }

    // ================================================================== ContractEIP1559GasProvider (for the wrappers)

    @Override
    public long getChainId() {
        return provider().getChainId();
    }

    @Override
    public BigInteger getMaxFeePerGas() {
        return provider().getMaxFeePerGas();
    }

    @Override
    public BigInteger getMaxPriorityFeePerGas() {
        return provider().getMaxPriorityFeePerGas();
    }

    /** Null on a dynamic chain: {@link #forTransaction} then estimates the transaction. */
    @Override
    public BigInteger getGasLimit(Transaction transaction) {
        return fixedGasLimit();
    }

    /** Null on a dynamic chain: {@link #forTransaction} then estimates the transaction. */
    @Override
    public BigInteger getGasLimit() {
        return fixedGasLimit();
    }

    @Override
    public BigInteger getGasPrice() {
        return getMaxFeePerGas();
    }
}
