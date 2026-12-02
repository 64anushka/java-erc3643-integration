package bondpoc.chain;

import java.math.BigInteger;

/**
 * The fees transactions are sent with right now ({@link ChainAwareGasProvider#feeQuote}).
 *
 * @param baseFeePerGas     base fee of the latest block
 * @param priorityFeePerGas tip per gas
 * @param maxFeePerGas      the cap transactions are signed with: the most one unit of gas can cost
 */
public record FeeQuote(BigInteger baseFeePerGas, BigInteger priorityFeePerGas, BigInteger maxFeePerGas) {

    /** What a unit of gas costs right now (base fee + tip, never more than the max fee). */
    public BigInteger expectedFeePerGas() {
        return baseFeePerGas.add(priorityFeePerGas).min(maxFeePerGas);
    }
}
