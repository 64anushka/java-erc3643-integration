package bondpoc.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record BroadcastRequest(
        @Schema(description = "The signed raw transaction (0x-hex), e.g. the output of ethers wallet.signTransaction(tx).",
                example = "0x02f8b1...")
        @NotBlank
        @Pattern(regexp = "^0x[0-9a-fA-F]+$", message = "must be 0x-prefixed hex")
        String signedTransaction) {}
