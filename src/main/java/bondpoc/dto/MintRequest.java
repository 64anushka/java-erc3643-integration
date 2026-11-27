package bondpoc.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

public record MintRequest(
        @Schema(description = "Bond token of the deal to mint for (see GET /api/deployments). Default: the latest deployed deal.",
                example = "0x4BC8579da368cE38f5C36ffdAd8Dae8BabB6684d")
        @Pattern(regexp = "^0x[0-9a-fA-F]{40}$", message = "must be a 0x-prefixed 40-hex-char address")
        String tokenAddress,

        @Schema(description = "Number of bonds to mint to the B&D wallet. Default: the full supply limit of the deal.", example = "5000")
        @Positive
        Long amount) {}
