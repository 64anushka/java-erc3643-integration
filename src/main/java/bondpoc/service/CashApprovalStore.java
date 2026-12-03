package bondpoc.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import bondpoc.chain.ChainClient;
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
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Which deal an investor's cash approval is for.
 *
 * <p>An ERC-20 allowance only says "this investor lets the DVD manager move this much cash". All deals share one cash
 * token and one DVD manager, so on its own an approval made for one deal's bonds could be used to buy another deal's.
 * Every approval the backend builds is therefore recorded here (investor, bond token, cash amount), and a settlement is
 * only made against an approval recorded for exactly that deal and amount, which it then uses up.
 *
 * <p>An investor has one allowance slot on-chain, so also one record per chain: approving for another deal replaces it.
 * Saved per chain id next to the deployment state file (cash-approvals.json) so it survives a restart. Records of an
 * older file (no chain id) are dropped: the investor approves again.
 */
@Component
public class CashApprovalStore {
    private static final Logger log = LoggerFactory.getLogger(CashApprovalStore.class);

    /** @param bondToken the deal the approval is for; @param amountRaw the approved cash, raw units of the cash token */
    public record Approval(String investor, String bondToken, BigInteger amountRaw, Instant createdAt) {}

    private final Path file;
    private final ChainClient chain;
    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(SerializationFeature.INDENT_OUTPUT);
    /** chain id -> investor (lowercase) -> approval; loaded on first use */
    private Map<String, Map<String, Approval>> approvals;

    public CashApprovalStore(AppProperties appProperties, ChainClient chain) {
        this.file = Path.of(appProperties.stateFile()).toAbsolutePath().resolveSibling("cash-approvals.json");
        this.chain = chain;
    }

    /** Records the approval built for an investor, replacing any earlier one of that investor on this chain. */
    public synchronized void record(String investor, String bondToken, BigInteger amountRaw) {
        Map<String, Approval> updated = new LinkedHashMap<>(ofThisChain());
        updated.put(key(investor), new Approval(investor, bondToken.toLowerCase(), amountRaw, Instant.now()));
        write(updated);
    }

    public synchronized Optional<Approval> find(String investor) {
        return Optional.ofNullable(ofThisChain().get(key(investor)));
    }

    /** The approval was used by a settlement. */
    public synchronized void consume(String investor) {
        Map<String, Approval> updated = new LinkedHashMap<>(ofThisChain());
        if (updated.remove(key(investor)) != null) {
            write(updated);
        }
    }

    private static String key(String investor) {
        return investor.toLowerCase();
    }

    private String chainKey() {
        return Long.toString(chain.chainId());
    }

    private Map<String, Approval> ofThisChain() {
        return load().getOrDefault(chainKey(), Map.of());
    }

    private Map<String, Map<String, Approval>> load() {
        if (approvals == null) {
            approvals = readFile();
        }
        return approvals;
    }

    private Map<String, Map<String, Approval>> readFile() {
        Map<String, Map<String, Approval>> loaded = new TreeMap<>();
        if (!Files.exists(file)) {
            return loaded;
        }
        try {
            JsonNode json = mapper.readTree(file.toFile());
            for (var entry : json.properties()) {
                if (entry.getValue().has("investor")) {
                    // older file: investor -> approval, without a chain id
                    log.warn("Dropped the cash approval of {} from an older {} (no chain id): the investor has to approve again",
                            entry.getKey(), file.getFileName());
                } else {
                    loaded.put(entry.getKey(), mapper.convertValue(entry.getValue(),
                            new TypeReference<LinkedHashMap<String, Approval>>() {}));
                }
            }
            return loaded;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + file, e);
        }
    }

    /** Replaces the approvals of the connected chain; the other chains' stay as they are. */
    private void write(Map<String, Approval> ofThisChain) {
        Map<String, Map<String, Approval>> updated = new TreeMap<>(load());
        updated.put(chainKey(), ofThisChain);
        try {
            mapper.writeValue(file.toFile(), updated);
            approvals = updated;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write " + file, e);
        }
    }
}
