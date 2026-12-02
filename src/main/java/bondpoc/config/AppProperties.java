package bondpoc.config;

import java.math.BigDecimal;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Chain chain,
        Signer signer,
        String stateFile,
        String implementationsFile,
        Deal deal) {

    public record Chain(String rpcUrl, long receiptTimeoutSeconds, Proxy proxy, Gas gas) {}

    /** Optional HTTP proxy for the JSON-RPC connection (e.g. a corporate network). Empty host = no proxy. */
    public record Proxy(String host, Integer port, String username, String password) {
        public boolean enabled() {
            return host != null && !host.isBlank();
        }

        public boolean hasCredentials() {
            return username != null && !username.isBlank();
        }
    }

    /**
     * How transactions are priced (see bondpoc.chain.ChainAwareGasProvider).
     *
     * @param strategy              auto (by chain id), static or dynamic
     * @param localChainIds         chain ids treated as a local test chain (static gas) when strategy = auto
     * @param priorityFeeGwei       static: priority fee (tip) per gas (dynamic: web3j uses the node's eth_maxPriorityFeePerGas)
     * @param dynamicMaxFeeGwei     dynamic: cap on the max fee and the tip per gas, whatever the network asks (spike protection)
     * @param gasLimitBufferPercent dynamic: gas limit = eth_estimateGas + this many percent
     * @param staticGasLimit        static: gas limit of every transaction
     * @param staticMaxFeeGwei      static: max fee per gas
     */
    public record Gas(String strategy, List<Long> localChainIds, BigDecimal priorityFeeGwei,
                      BigDecimal dynamicMaxFeeGwei, int gasLimitBufferPercent, long staticGasLimit, BigDecimal staticMaxFeeGwei) {}

    public record Signer(String type, String kmsKeyId, String awsRegion, String adminPrivateKey) {}

    /**
     * Deal defaults. {@code decimals} is the bond token's; {@code pricePerBond} and {@code cashPerWallet} are amounts of
     * the cash token (stablecoin) in whole tokens, converted with the cash token's own decimals().
     */
    public record Deal(
            String tokenName,
            String tokenSymbol,
            int decimals,
            long supplyLimit,
            BigDecimal pricePerBond,
            BigDecimal cashPerWallet) {}
}
