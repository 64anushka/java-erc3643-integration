package bondpoc.api;

import bondpoc.dto.CashApprovalRequest;
import bondpoc.dto.CashApprovalResponse;
import bondpoc.dto.OperationResult;
import bondpoc.dto.SettlementRequest;
import bondpoc.service.CashApprovalService;
import bondpoc.service.OperationGuard;
import bondpoc.service.SettlementService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/settlements")
@Tag(name = "3. Settlement", description = "Steps 10-12: investor approves the cash token (signed by the investor in its wallet), then B&D initiates and executes the swap")
public class SettlementController {
    private final SettlementService settlements;
    private final CashApprovalService cashApprovals;
    private final OperationGuard guard;

    public SettlementController(SettlementService settlements, CashApprovalService cashApprovals, OperationGuard guard) {
        this.settlements = settlements;
        this.cashApprovals = cashApprovals;
        this.guard = guard;
    }

    @PostMapping("/cash-approval")
    @Operation(summary = "Build the investor's cash token approval as an unsigned transaction (investor signs it in its own wallet)",
            description = "Returns an unsigned EIP-1559 transaction: the investor approves the DVD manager to take its cash tokens. "
                    + "Nothing is sent. The investor signs it with its wallet and either lets the wallet send it or posts "
                    + "the signed transaction to POST /api/transactions/broadcast. Give either bonds or cashAmount.")
    public CashApprovalResponse cashApproval(@Valid @RequestBody CashApprovalRequest request) {
        return cashApprovals.buildApproval(request);
    }

    @PostMapping
    @Operation(summary = "Settle bonds against the cash token (stablecoin) with one whitelisted investor",
            description = "B&D initiates the DVD transfer for the deal given by tokenAddress (default: the latest deployment) and "
                    + "executes takeDVDTransfer itself: the bonds go to the investor and the cash to B&D in one transaction. "
                    + "The investor sends nothing here. The backend never approves anything: fails with HTTP 400 unless the "
                    + "investor has approved enough cash (POST /api/settlements/cash-approval) and B&D its bonds "
                    + "(POST /api/bonds/mint).")
    public OperationResult settle(@Valid @RequestBody SettlementRequest request) {
        guard.acquire();
        try {
            return settlements.settle(request);
        } finally {
            guard.release();
        }
    }
}
