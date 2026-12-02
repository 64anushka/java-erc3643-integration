package bondpoc.model;

import bondpoc.api.ApiException;
import java.math.BigDecimal;
import java.math.BigInteger;
import org.springframework.http.HttpStatus;

/**
 * Converts between the whole-number amounts stored on-chain and human-readable amounts. A token amount uses the
 * token's own {@code decimals()} (e.g. 6 for USDC-style stablecoins: 1 token = 1,000,000 raw units; 18 for DAI-style
 * ones); ETH has 18 decimals (1 ETH = 10^18 wei); 1 gwei = 10^9 wei.
 */
public final class Amounts {
    private static final int ETH_DECIMALS = 18;
    private static final int GWEI_DECIMALS = 9;

    private Amounts() {}

    /**
     * 99.9 with 6 decimals -> 99900000 raw units. Rejects an amount with more decimals than the token has.
     *
     * @param unit the token's symbol, for the error message
     */
    public static BigInteger toRaw(BigDecimal amount, int decimals, String unit) {
        try {
            return amount.movePointRight(decimals).toBigIntegerExact();
        } catch (ArithmeticException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, unit + " amounts can have at most " + decimals
                    + " decimals, got " + amount.toPlainString());
        }
    }

    /** 99900000 raw units with 6 decimals -> "99.9" */
    public static String format(BigInteger raw, int decimals) {
        return new BigDecimal(raw).movePointLeft(decimals).stripTrailingZeros().toPlainString();
    }

    /** wei -> ETH, e.g. "0.0312" */
    public static String formatEth(BigInteger wei) {
        return format(wei, ETH_DECIMALS);
    }

    /** wei -> gwei, e.g. "1.5" */
    public static String formatGwei(BigInteger wei) {
        return format(wei, GWEI_DECIMALS);
    }
}
