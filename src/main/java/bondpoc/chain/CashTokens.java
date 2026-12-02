package bondpoc.chain;

import bondpoc.chain.contracts.MockCashToken;
import java.math.BigInteger;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Reads {@code decimals()} and {@code symbol()} of a cash token from the contract, once per address (an ERC-20's
 * decimals and symbol never change). The MockCashToken wrapper is used only for its ERC-20 ABI, so this works for any
 * ERC-20 stablecoin.
 */
@Component
public class CashTokens {
    private static final Logger log = LoggerFactory.getLogger(CashTokens.class);
    /** ERC-20 decimals() returns a uint8. */
    private static final int MAX_DECIMALS = 255;

    private final Contracts contracts;
    private final Map<String, CashToken> cache = new ConcurrentHashMap<>();

    public CashTokens(Contracts contracts) {
        this.contracts = contracts;
    }

    public CashToken get(String address) {
        return cache.computeIfAbsent(address.toLowerCase(), key -> read(address));
    }

    private CashToken read(String address) {
        MockCashToken erc20 = contracts.load(MockCashToken::load, address);
        BigInteger decimals;
        try {
            decimals = contracts.call(erc20.decimals());
        } catch (ChainException e) {
            throw new ChainException("Cash token " + address + " has no ERC-20 decimals(): " + e.getMessage(), e);
        }
        if (decimals.signum() < 0 || decimals.compareTo(BigInteger.valueOf(MAX_DECIMALS)) > 0) {
            throw new ChainException("Cash token " + address + " returned invalid decimals(): " + decimals);
        }
        String symbol;
        try {
            symbol = contracts.call(erc20.symbol());
        } catch (RuntimeException e) {
            symbol = "cash"; // symbol() is optional in ERC-20 (and some old tokens return bytes32)
        }
        CashToken token = new CashToken(address, symbol == null || symbol.isBlank() ? "cash" : symbol, decimals.intValueExact());
        log.info("Cash token {}: {} with {} decimals", address, token.symbol(), token.decimals());
        return token;
    }
}
