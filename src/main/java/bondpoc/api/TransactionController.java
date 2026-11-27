package bondpoc.api;

import bondpoc.chain.TxResult;
import bondpoc.dto.BroadcastRequest;
import bondpoc.service.CashApprovalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/transactions")
@Tag(name = "4. Transactions", description = "Send transactions that were signed outside the backend (e.g. by an investor)")
public class TransactionController {
    private final CashApprovalService cashApprovals;

    public TransactionController(CashApprovalService cashApprovals) {
        this.cashApprovals = cashApprovals;
    }

    @PostMapping("/broadcast")
    @Operation(summary = "Send a signed transaction and wait until it is mined",
            description = "For a transaction built by the backend (e.g. POST /api/settlements/cash-approval) and signed by the "
                    + "investor outside the backend. Not needed if the investor's wallet already sent it.")
    public TxResult broadcast(@Valid @RequestBody BroadcastRequest request) {
        return cashApprovals.broadcast(request.signedTransaction());
    }
}
