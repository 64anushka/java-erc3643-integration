package bondpoc.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import java.util.List;

public record DeployRequest(
        @Schema(description = "Wallets to register in the identity registry (whitelist) and fund with EURd cash. "
                + "The admin / registrar / B&D wallet is always whitelisted as well.",
                example = "[\"0x70997970C51812dc3A010C7d01b50e0d17dc79C8\", \"0x3C44CdDdB6a900fa2b585dd299e03d12FA4293BC\"]")
        @NotEmpty
        List<@Pattern(regexp = "^0x[0-9a-fA-F]{40}$", message = "must be a 0x-prefixed 40-hex-char address") String> whitelistAddresses,

        @Schema(description = "EURd (test cash, 6 decimals) minted to each whitelisted wallet. Default: app.deal.fund-per-wallet-eurd", example = "1000000")
        BigDecimal fundPerWalletEurd,

        @Schema(description = "Optional. Default: app.deal.token-name. The deal is created with CREATE2 salt owner+name, so a name can only be deployed once per factory.")
        String tokenName,

        @Schema(description = "Optional. Default: app.deal.token-symbol")
        String tokenSymbol,

        @Schema(description = "Optional supply limit (max bonds that can ever be minted). Default: app.deal.supply-limit", example = "5000")
        Long supplyLimit,

        @Schema(description = "Optional price of one bond in EURd. Default: app.deal.price-per-bond-eurd", example = "99.9")
        BigDecimal pricePerBondEurd) {}
