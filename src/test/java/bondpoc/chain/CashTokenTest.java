package bondpoc.chain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import bondpoc.api.ApiException;
import java.math.BigDecimal;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/** Amounts are converted with the cash token's own decimals, whatever stablecoin it is. */
class CashTokenTest {
    private static final CashToken SIX = new CashToken("0x1", "EURd", 6);
    private static final CashToken EIGHTEEN = new CashToken("0x2", "DAI", 18);
    private static final CashToken ZERO = new CashToken("0x3", "WHOLE", 0);

    @Test
    void convertsWithTheTokensDecimals() {
        assertThat(SIX.toRaw(new BigDecimal("99.9"))).isEqualTo(new BigInteger("99900000"));
        assertThat(EIGHTEEN.toRaw(new BigDecimal("99.9"))).isEqualTo(new BigInteger("99900000000000000000"));
        assertThat(ZERO.toRaw(new BigDecimal("100"))).isEqualTo(BigInteger.valueOf(100));
    }

    @Test
    void formatsWithTheTokensDecimalsAndSymbol() {
        assertThat(SIX.format(new BigInteger("99900000"))).isEqualTo("99.9");
        assertThat(EIGHTEEN.format(new BigInteger("1000000000000000001"))).isEqualTo("1.000000000000000001");
        assertThat(SIX.formatWithSymbol(new BigInteger("1000000"))).isEqualTo("1 EURd");
    }

    @Test
    void rejectsMoreDecimalsThanTheTokenHas() {
        assertThatThrownBy(() -> SIX.toRaw(new BigDecimal("0.0000001")))
                .isInstanceOf(ApiException.class)
                .hasMessage("EURd amounts can have at most 6 decimals, got 0.0000001");
        assertThat(EIGHTEEN.toRaw(new BigDecimal("0.0000001"))).isEqualTo(new BigInteger("100000000000"));
    }
}
