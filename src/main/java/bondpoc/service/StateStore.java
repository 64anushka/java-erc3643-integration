package bondpoc.service;

import bondpoc.api.ApiException;
import bondpoc.chain.ChainClient;
import bondpoc.config.AppProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Saves every deployed deal in a JSON file (deployment-state.json), per chain id and oldest first, so mint and
 * settlement can work on any of them, also after a restart. Every method works on the deals of the chain the backend is
 * connected to (EVM_RPC_URL): pointed at another chain, it sees none of them, and the reconciliation cannot take them
 * for orphans.
 *
 * <p>Older files (a list of deals, or a single deal) have no chain id. Their deals are kept as "unassigned" and taken
 * over by the first chain on which their token has contract code.
 */
@Component
public class StateStore {
    private static final Logger log = LoggerFactory.getLogger(StateStore.class);
    /** Deals from an older file whose chain is not known yet. */
    static final String UNASSIGNED = "unassigned";

    private final Path file;
    private final ChainClient chain;
    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(SerializationFeature.INDENT_OUTPUT);
    private Map<String, List<DeploymentState>> dealsByChain; // chain id -> deals; loaded from the file on first use
    private final Set<Long> adoptionChecked = new HashSet<>();

    public StateStore(AppProperties appProperties, ChainClient chain) {
        this.file = Path.of(appProperties.stateFile()).toAbsolutePath();
        this.chain = chain;
    }

    /** Adds a new deal, or replaces the saved one with the same token address (a deployment saves twice). */
    public synchronized void save(DeploymentState deal) {
        List<DeploymentState> updated = new ArrayList<>(all());
        updated.removeIf(saved -> saved.token().equalsIgnoreCase(deal.token()));
        updated.add(deal);
        write(updated);
    }

    /** Replaces the saved deal with the same token address in place (its position, i.e. whether it is the latest, stays). */
    public synchronized void update(DeploymentState deal) {
        List<DeploymentState> updated = new ArrayList<>(all());
        for (int i = 0; i < updated.size(); i++) {
            if (updated.get(i).token().equalsIgnoreCase(deal.token())) {
                updated.set(i, deal);
                write(updated);
                return;
            }
        }
        save(deal);
    }

    /** Removes a saved deal of this chain (reconciliation policy "remove" only). */
    public synchronized void remove(String tokenAddress) {
        List<DeploymentState> updated = new ArrayList<>(all());
        if (updated.removeIf(saved -> saved.token().equalsIgnoreCase(tokenAddress))) {
            write(updated);
        }
    }

    /** All deals deployed on the connected chain, oldest first. */
    public synchronized List<DeploymentState> all() {
        String key = chainKey(); // first: taking over unassigned deals replaces the loaded map
        return List.copyOf(load().getOrDefault(key, List.of()));
    }

    /** The latest deal on the connected chain, or null if nothing was deployed there yet. */
    public synchronized DeploymentState current() {
        List<DeploymentState> all = all();
        return all.isEmpty() ? null : all.get(all.size() - 1);
    }

    /** The latest deal, or HTTP 409 if nothing was deployed yet. */
    public DeploymentState require() {
        return require(null);
    }

    /**
     * The deal whose bond token is {@code tokenAddress}, or the latest deal when {@code tokenAddress} is empty.
     * HTTP 404 if no saved deal of the connected chain has that token.
     */
    public synchronized DeploymentState require(String tokenAddress) {
        if (tokenAddress == null || tokenAddress.isBlank()) {
            DeploymentState latest = current();
            if (latest == null) {
                throw new ApiException(HttpStatus.CONFLICT, "Nothing deployed on chain " + chain.chainId()
                        + " yet - call POST /api/deployments first");
            }
            return latest;
        }
        return all().stream()
                .filter(deal -> deal.token().equalsIgnoreCase(tokenAddress))
                .findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "No deployed deal with token " + tokenAddress
                        + " on chain " + chain.chainId() + " - GET /api/deployments lists the deployed deals"));
    }

    // ================================================================== helpers

    /** The connected chain's key in the file; takes over the unassigned deals that exist on it (once per chain). */
    private String chainKey() {
        long chainId = chain.chainId();
        adoptUnassigned(chainId);
        return Long.toString(chainId);
    }

    /** Moves the deals of an older file whose token has contract code on this chain to this chain (oldest first). */
    private void adoptUnassigned(long chainId) {
        if (adoptionChecked.contains(chainId)) {
            return;
        }
        List<DeploymentState> unassigned = load().getOrDefault(UNASSIGNED, List.of());
        List<DeploymentState> adopted = new ArrayList<>();
        List<DeploymentState> rest = new ArrayList<>();
        for (DeploymentState deal : unassigned) {
            (chain.hasCode(deal.token()) ? adopted : rest).add(deal);
        }
        if (!adopted.isEmpty()) {
            String key = Long.toString(chainId);
            Map<String, List<DeploymentState>> updated = new TreeMap<>(load());
            List<DeploymentState> deals = new ArrayList<>(adopted);
            updated.getOrDefault(key, List.of()).stream()
                    .filter(saved -> adopted.stream().noneMatch(a -> a.token().equalsIgnoreCase(saved.token())))
                    .forEach(deals::add);
            updated.put(key, deals);
            if (rest.isEmpty()) {
                updated.remove(UNASSIGNED);
            } else {
                updated.put(UNASSIGNED, rest);
            }
            writeFile(updated);
            log.info("Assigned {} deal(s) of an older {} to chain {} (their tokens exist there); {} still unassigned",
                    adopted.size(), file.getFileName(), chainId, rest.size());
        }
        adoptionChecked.add(chainId);
    }

    /** Replaces the deals of the connected chain; the other chains' deals stay as they are. */
    private void write(List<DeploymentState> dealsOfThisChain) {
        String key = chainKey();
        Map<String, List<DeploymentState>> updated = new TreeMap<>(load());
        updated.put(key, List.copyOf(dealsOfThisChain));
        writeFile(updated);
    }

    private void writeFile(Map<String, List<DeploymentState>> updated) {
        try {
            mapper.writeValue(file.toFile(), updated);
            dealsByChain = updated;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write " + file, e);
        }
    }

    private Map<String, List<DeploymentState>> load() {
        if (dealsByChain == null) {
            dealsByChain = readFile();
        }
        return dealsByChain;
    }

    private Map<String, List<DeploymentState>> readFile() {
        Map<String, List<DeploymentState>> loaded = new TreeMap<>();
        if (!Files.exists(file)) {
            return loaded;
        }
        try {
            JsonNode json = mapper.readTree(file.toFile());
            if (json.isArray()) {
                // older file: the deals without a chain id
                loaded.put(UNASSIGNED, mapper.convertValue(json, new TypeReference<List<DeploymentState>>() {}));
            } else if (json.isObject() && json.has("token")) {
                // even older file: just the latest deal
                loaded.put(UNASSIGNED, List.of(mapper.treeToValue(json, DeploymentState.class)));
            } else if (json.isObject()) {
                loaded.putAll(mapper.convertValue(json, new TypeReference<Map<String, List<DeploymentState>>>() {}));
            }
            return loaded;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + file, e);
        }
    }
}
