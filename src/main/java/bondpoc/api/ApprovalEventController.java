package bondpoc.api;

import bondpoc.events.ApprovalEvent;
import bondpoc.events.ApprovalEventRepository;
import bondpoc.events.ApprovalListener;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.List;
import org.springframework.data.domain.Example;
import org.springframework.data.domain.ExampleMatcher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PagedModel;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/approvals")
@Tag(name = "5. Approval events", description = "ERC-20 Approval events on the cash and bond tokens of every deal, "
        + "stored by the approval listener (e.g. an investor's cash approval to the DVD manager)")
public class ApprovalEventController {
    static final int MAX_PAGE_SIZE = 200;
    static final long MAX_BACKFILL_BLOCKS = 100_000;

    private final ApprovalEventRepository repository;
    private final ApprovalListener listener;

    public ApprovalEventController(ApprovalEventRepository repository, ApprovalListener listener) {
        this.repository = repository;
        this.listener = listener;
    }

    @GetMapping
    @Operation(summary = "Stored approval events, newest first",
            description = "Filters are optional; amounts are raw token units. Events removed by a chain reorganisation "
                    + "are left out unless includeRemoved=true.")
    public PagedModel<ApprovalEvent> list(@RequestParam(required = false) String contractAddress,
                                    @RequestParam(required = false) String owner,
                                    @RequestParam(required = false) String spender,
                                    @RequestParam(defaultValue = "false") boolean includeRemoved,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "20") int size) {
        ExampleMatcher matcher = ExampleMatcher.matching().withIgnoreNullValues();
        if (includeRemoved) {
            matcher = matcher.withIgnorePaths("removed");
        }
        Sort newestFirst = Sort.by(Sort.Order.desc("blockNumber"), Sort.Order.desc("logIndex"));
        Page<ApprovalEvent> result = repository.findAll(Example.of(ApprovalEvent.probe(contractAddress, owner, spender), matcher),
                PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE), newestFirst));
        return new PagedModel<>(result); // stable JSON: content + page {size, number, totalElements, totalPages}
    }

    public record BackfillRequest(
            @NotNull @PositiveOrZero Long fromBlock,
            @NotNull @PositiveOrZero Long toBlock,
            List<@Pattern(regexp = "^0x[0-9a-fA-F]{40}$", message = "must be a 0x-prefixed 40-hex-char address") String> contracts) {}

    @PostMapping("/backfill")
    @Operation(summary = "Store the approval events of a past block range",
            description = "For approvals from before the listener first started. contracts is optional (default: every "
                    + "deal's cash and bond token). Already stored events are not duplicated. At most "
                    + MAX_BACKFILL_BLOCKS + " blocks per call.")
    public ApprovalListener.BackfillResult backfill(@Valid @RequestBody BackfillRequest request) {
        if (request.toBlock() < request.fromBlock() || request.toBlock() - request.fromBlock() >= MAX_BACKFILL_BLOCKS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Give fromBlock <= toBlock, at most " + MAX_BACKFILL_BLOCKS + " blocks apart");
        }
        return listener.backfill(request.fromBlock(), request.toBlock(), request.contracts());
    }

    @GetMapping("/listener")
    @Operation(summary = "State of the approval listener: watched contracts, start block of the subscription")
    public ApprovalListener.Status listener() {
        return listener.status();
    }
}
