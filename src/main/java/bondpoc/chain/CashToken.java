package bondpoc.chain;

import bondpoc.model.Amounts;
import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * The ERC-20 stablecoin a deal settles in (e.g. the EURd test token deployed in step 6), with the symbol and decimals
 * read from the contract ({@link CashTokens}), so any stablecoin works whatever its number of decimals.
 */
public record CashToken(String address, String symbol, int decimals) {

    /** 99.9 -> raw units of this token; rejects more decimals than the token has. */
    public BigInteger toRaw(BigDecimal amount) {
        return Amounts.toRaw(amount, decimals, symbol);
    }

    /** raw units -> e.g. "99.9" */
    public String format(BigInteger raw) {
        return Amounts.format(raw, decimals);
    }

    /** raw units -> e.g. "99.9 EURd" */
    public String formatWithSymbol(BigInteger raw) {
        return format(raw) + " " + symbol;
    }
}
