package bondpoc.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import bondpoc.config.AppProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Which deal an investor's cash approval is for.
 *
 * <p>An ERC-20 allowance only says "this investor lets the DVD manager move this much cash". All deals share one cash
 * token and one DVD manager, so on its own an approval made for one deal's bonds could be used to buy another deal's.
 * Every approval the backend builds is therefore recorded here (investor, bond token, cash amount), and a settlement is
 * only made against an approval recorded for exactly that deal and amount, which it then uses up.
 *
 * <p>An investor has one allowance slot on-chain, so also one record: approving for another deal replaces it. Saved
 * next to the deployment state file (cash-approvals.json) so it survives a restart.
 */
@Component
public class CashApprovalStore {
    /** @param bondToken the deal the approval is for; @param amountRaw the approved cash, raw units of the cash token */
    public record Approval(String investor, String bondToken, BigInteger amountRaw, Instant createdAt) {}

    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(SerializationFeature.INDENT_OUTPUT);
    private Map<String, Approval> approvals; // investor (lowercase) -> approval; loaded on first use

    public CashApprovalStore(AppProperties appProperties) {
        this.file = Path.of(appProperties.stateFile()).toAbsolutePath().resolveSibling("cash-approvals.json");
    }

    /** Records the approval built for an investor, replacing any earlier one of that investor. */
    public synchronized void record(String investor, String bondToken, BigInteger amountRaw) {
        Map<String, Approval> updated = new LinkedHashMap<>(load());
        updated.put(key(investor), new Approval(investor, bondToken.toLowerCase(), amountRaw, Instant.now()));
        write(updated);
    }

    public synchronized Optional<Approval> find(String investor) {
        return Optional.ofNullable(load().get(key(investor)));
    }

    /** The approval was used by a settlement. */
    public synchronized void consume(String investor) {
        Map<String, Approval> updated = new LinkedHashMap<>(load());
        if (updated.remove(key(investor)) != null) {
            write(updated);
        }
    }

    private static String key(String investor) {
        return investor.toLowerCase();
    }

    private Map<String, Approval> load() {
        if (approvals == null) {
            try {
                approvals = Files.exists(file)
                        ? mapper.readValue(file.toFile(), new TypeReference<LinkedHashMap<String, Approval>>() {})
                        : new LinkedHashMap<>();
            } catch (IOException e) {
                throw new UncheckedIOException("Could not read " + file, e);
            }
        }
        return approvals;
    }

    private void write(Map<String, Approval> updated) {
        try {
            mapper.writeValue(file.toFile(), updated);
            approvals = updated;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write " + file, e);
        }
    }
}
