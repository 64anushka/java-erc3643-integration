package bondpoc.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;

/** Give either {@code bonds} (the EURd needed to buy them is computed) or {@code amountEurd}, not both. */
public record CashApprovalRequest(
        @Schema(description = "Bond token of the deal (see GET /api/deployments). Default: the latest deployed deal.",
                example = "0x4BC8579da368cE38f5C36ffdAd8Dae8BabB6684d")
        @Pattern(regexp = "^0x[0-9a-fA-F]{40}$", message = "must be a 0x-prefixed 40-hex-char address")
        String tokenAddress,

        @Schema(description = "Investor wallet that approves its EURd to the DVD manager (it signs the transaction itself).",
                example = "0xB5E98aCC0a23cFc4B20Dfa726774f0C3b96b574b")
        @NotBlank
        @Pattern(regexp = "^0x[0-9a-fA-F]{40}$", message = "must be a 0x-prefixed 40-hex-char address")
        String investorAddress,

        @Schema(description = "Number of bonds the investor will buy; approves bonds x price per bond EURd.", example = "10")
        @Positive
        Long bonds,

        @Schema(description = "Or: the EURd amount to approve (at most 6 decimals).", example = "999")
        @Positive
        BigDecimal amountEurd) {}
