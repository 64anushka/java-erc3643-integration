package bondpoc.api;

import bondpoc.reconcile.ReconcileService;
import bondpoc.reconcile.ReconcileStore;
import bondpoc.service.DeploymentState;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/reconciliation")
@Tag(name = "6. Reconciliation", description = "Checks that the deals the TREXFactory created match the deals the backend "
        + "knows, and that the platform wiring and deployer permissions are unchanged. Runs hourly; findings are listed here.")
public class ReconciliationController {
    private static final int MAX_FINDING_PAGE_SIZE = 500;

    private final ReconcileService service;
    private final ReconcileStore store;

    public ReconciliationController(ReconcileService service, ReconcileStore store) {
        this.service = service;
        this.store = store;
    }

    @PostMapping("/run")
    @Operation(summary = "Run the reconciliation now",
            description = "Same as the scheduled run. HTTP 409 if a deployment / mint / settlement is running (they share the admin wallet).")
    public ReconcileService.Result run() {
        ReconcileService.Result result = service.run("MANUAL");
        if ("SKIPPED".equals(result.status())) {
            throw new ApiException(HttpStatus.CONFLICT, result.message());
        }
        return result;
    }

    public record Last(ReconcileStore.Run run, List<ReconcileStore.Finding> openFindings) {}

    @GetMapping("/last")
    @Operation(summary = "The last run and the findings that are still open")
    public Last last() {
        return new Last(store.lastRun().orElse(null), store.findings(ReconcileStore.OPEN));
    }

    @GetMapping("/findings")
    @Operation(summary = "Findings, newest first", description = "status = OPEN or RESOLVED (repairs the job made are RESOLVED rows); "
            + "without it, both. Offset-based pagination, up to 500 findings per request.")
    public List<ReconcileStore.Finding> findings(@RequestParam(required = false) String status,
                                                @RequestParam(defaultValue = "0") long offset,
                                                @RequestParam(defaultValue = "10") int size) {
        int pageSize = Math.clamp(size, 1, MAX_FINDING_PAGE_SIZE);
        return store.findings(status == null || status.isBlank() ? null : status.toUpperCase(), pageSize, Math.max(offset, 0));
    }

    public record PriceRequest(@NotNull @Positive BigDecimal pricePerBond) {}

    public record PriceResponse(String token, String tokenName, BigDecimal pricePerBond, BigInteger pricePerBondRaw) {}

    @PostMapping("/deals/{token}/price")
    @Operation(summary = "Set the price per bond of a deal",
            description = "A deal the reconciliation imported from the chain has no price (it exists only in the backend), "
                    + "and settlement and cash approval refuse it until one is set. In whole cash tokens, e.g. 99.9.")
    public PriceResponse setPrice(@PathVariable @Pattern(regexp = "^0x[0-9a-fA-F]{40}$", message = "must be a 0x-prefixed 40-hex-char address") String token,
                                  @Valid @RequestBody PriceRequest request) {
        DeploymentState deal = service.setPrice(token, request.pricePerBond());
        return new PriceResponse(deal.token(), deal.tokenName(), request.pricePerBond(), deal.pricePerBondRaw());
    }
}
