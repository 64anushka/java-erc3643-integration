package bondpoc.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

public record SettlementRequest(
        @Schema(description = "Bond token of the deal to settle (see GET /api/deployments). Default: the latest deployed deal.",
                example = "0x4BC8579da368cE38f5C36ffdAd8Dae8BabB6684d")
        @Pattern(regexp = "^0x[0-9a-fA-F]{40}$", message = "must be a 0x-prefixed 40-hex-char address")
        String tokenAddress,

        @Schema(description = "Whitelisted investor wallet that buys the bonds. It must have approved the EURd first "
                + "(POST /api/settlements/cash-approval); it sends no transaction during settlement.",
                example = "0x70997970C51812dc3A010C7d01b50e0d17dc79C8")
        @NotBlank
        @Pattern(regexp = "^0x[0-9a-fA-F]{40}$", message = "must be a 0x-prefixed 40-hex-char address")
        String investorAddress,

        @Schema(description = "Number of bonds to sell to the investor; the cash leg is bonds x price per bond.", example = "2000")
        @NotNull
        @Positive
        Long bonds) {}
