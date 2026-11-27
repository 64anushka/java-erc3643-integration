package bondpoc.config;

import java.math.BigDecimal;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app")
public record AppProperties(
        Chain chain,
        Signer signer,
        String stateFile,
        String implementationsFile,
        Deal deal) {

    public record Chain(String rpcUrl, long receiptTimeoutSeconds) {}

    public record Signer(String type, String kmsKeyId, String awsRegion, String adminPrivateKey) {}

    public record Deal(
            String tokenName,
            String tokenSymbol,
            int decimals,
            long supplyLimit,
            BigDecimal pricePerBondEurd,
            BigDecimal fundPerWalletEurd) {}
}
