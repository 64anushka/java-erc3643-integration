package bondpoc.model;

import bondpoc.api.ApiException;
import java.math.BigDecimal;
import java.math.BigInteger;
import org.springframework.http.HttpStatus;

/**
 * Converts between the whole-number amounts stored on-chain and human-readable amounts.
 * EURd has 6 decimals (1 EURd = 1,000,000 raw units); ETH has 18 decimals (1 ETH = 10^18 wei); 1 gwei = 10^9 wei.
 */
public final class Amounts {
    private static final int EURD_DECIMALS = 6;
    private static final int ETH_DECIMALS = 18;
    private static final int GWEI_DECIMALS = 9;

    private Amounts() {}

    /** 99.9 EURd -> 99900000 raw units. Rejects amounts with more than 6 decimals. */
    public static BigInteger eurdToRaw(BigDecimal eurd) {
        try {
            return eurd.movePointRight(EURD_DECIMALS).toBigIntegerExact();
        } catch (ArithmeticException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "EURd amounts can have at most 6 decimals, got " + eurd.toPlainString());
        }
    }

    /** 99900000 raw units -> "99.9" */
    public static String formatEurd(BigInteger raw) {
        return format(raw, EURD_DECIMALS);
    }

    /** wei -> ETH, e.g. "0.0312" */
    public static String formatEth(BigInteger wei) {
        return format(wei, ETH_DECIMALS);
    }

    /** wei -> gwei, e.g. "1.5" */
    public static String formatGwei(BigInteger wei) {
        return format(wei, GWEI_DECIMALS);
    }

    private static String format(BigInteger raw, int decimals) {
        return new BigDecimal(raw).movePointLeft(decimals).stripTrailingZeros().toPlainString();
    }
}
