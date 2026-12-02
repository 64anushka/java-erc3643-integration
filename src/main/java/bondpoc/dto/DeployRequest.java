package bondpoc.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.util.List;

public record DeployRequest(
        @Schema(description = "Wallets to register in the identity registry (whitelist) and fund with the cash token. "
                + "The admin / registrar / B&D wallet is always whitelisted as well.",
                example = "[\"0x70997970C51812dc3A010C7d01b50e0d17dc79C8\", \"0x3C44CdDdB6a900fa2b585dd299e03d12FA4293BC\"]")
        @NotEmpty
        List<@Pattern(regexp = "^0x[0-9a-fA-F]{40}$", message = "must be a 0x-prefixed 40-hex-char address") String> whitelistAddresses,

        @Schema(description = "Cash tokens (test stablecoin, in whole tokens) minted to each whitelisted wallet; converted "
                + "with the cash token's decimals(). Default: app.deal.cash-per-wallet", example = "1000000")
        @PositiveOrZero
        BigDecimal cashPerWallet,

        @Schema(description = "Optional. Default: app.deal.token-name. The deal is created with CREATE2 salt owner+name, so a name can only be deployed once per factory.")
        String tokenName,

        @Schema(description = "Optional. Default: app.deal.token-symbol")
        String tokenSymbol,

        @Schema(description = "Optional supply limit (max bonds that can ever be minted). Default: app.deal.supply-limit", example = "5000")
        Long supplyLimit,

        @Schema(description = "Optional price of one bond in cash tokens (e.g. 99.9); converted with the cash token's "
                + "decimals(). Default: app.deal.price-per-bond", example = "99.9")
        @Positive
        BigDecimal pricePerBond) {}
