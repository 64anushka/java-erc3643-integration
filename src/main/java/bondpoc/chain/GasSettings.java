package bondpoc.chain;

import java.math.BigInteger;

/**
 * Gas of one EIP-1559 transaction. {@link ChainAwareGasProvider#forTransaction} fills in whatever is null, so what
 * reaches {@link ChainClient} is always complete.
 */
public record GasSettings(BigInteger gasLimit, BigInteger maxPriorityFeePerGas, BigInteger maxFeePerGas) {

    /** Nothing decided yet: the gas provider decides everything. */
    public static final GasSettings UNSET = new GasSettings(null, null, null);

    public boolean isComplete() {
        return isSet(gasLimit) && isSet(maxPriorityFeePerGas) && isSet(maxFeePerGas);
    }

    static boolean isSet(BigInteger value) {
        return value != null && value.signum() > 0;
    }
}
