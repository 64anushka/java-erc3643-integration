package bondpoc.chain;

import java.math.BigInteger;
import org.web3j.tx.gas.ContractEIP1559GasProvider;

/**
 * Gas for a public chain: EIP-1559 fees that follow the network, a configured priority fee (tip), and no fixed gas
 * limit ({@code null}: {@link ChainAwareGasProvider#forTransaction} estimates each transaction).
 * <pre>
 *   maxPriorityFeePerGas = priority fee                   (app.chain.gas.priority-fee-gwei / GAS_PRIORITY_FEE_GWEI)
 *   maxFeePerGas         = base fee x multiplier + tip    (app.chain.gas.base-fee-multiplier, default 2: the
 *                                                          transaction stays valid even if the base fee doubles)
 * </pre>
 */
public class DynamicGasProvider implements ContractEIP1559GasProvider {
    private final ChainClient chainClient;
    private final BigInteger priorityFeePerGas;
    private final BigInteger baseFeeMultiplier;

    public DynamicGasProvider(ChainClient chainClient, BigInteger priorityFeePerGas, int baseFeeMultiplier) {
        if (baseFeeMultiplier < 1) {
            throw new IllegalArgumentException("app.chain.gas.base-fee-multiplier must be at least 1, got " + baseFeeMultiplier);
        }
        this.chainClient = chainClient;
        this.priorityFeePerGas = priorityFeePerGas;
        this.baseFeeMultiplier = BigInteger.valueOf(baseFeeMultiplier);
    }

    @Override
    public boolean isEIP1559Enabled() {
        return true;
    }

    @Override
    public long getChainId() {
        return chainClient.chainId();
    }

    @Override
    public BigInteger getMaxPriorityFeePerGas(String contractFunc) {
        return priorityFeePerGas;
    }

    @Override
    public BigInteger getMaxFeePerGas(String contractFunc) {
        return chainClient.latestBlock().baseFeePerGas().multiply(baseFeeMultiplier).add(priorityFeePerGas);
    }

    /** null = estimate this transaction. */
    @Override
    public BigInteger getGasLimit(String contractFunc) {
        return null;
    }

    @Override
    public BigInteger getGasPrice(String contractFunc) {
        return getMaxFeePerGas(contractFunc);
    }

    @Override
    @Deprecated
    public BigInteger getGasPrice() {
        return getGasPrice(null);
    }

    @Override
    @Deprecated
    public BigInteger getGasLimit() {
        return getGasLimit(null);
    }
}
