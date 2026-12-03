package bondpoc.service;

import bondpoc.api.ApiException;
import bondpoc.config.AppProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Saves every deployed deal in a JSON file (deployment-state.json, oldest first), so mint and settlement can work
 * on any of them, also after a restart. An older file that holds a single deal (a JSON object) is still read.
 */
@Component
public class StateStore {
    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .enable(SerializationFeature.INDENT_OUTPUT);
    private List<DeploymentState> deals; // loaded from the file on first use

    public StateStore(AppProperties appProperties) {
        this.file = Path.of(appProperties.stateFile()).toAbsolutePath();
    }

    /** Adds a new deal, or replaces the saved one with the same token address (a deployment saves twice). */
    public synchronized void save(DeploymentState deal) {
        List<DeploymentState> updated = new ArrayList<>(all());
        updated.removeIf(saved -> saved.token().equalsIgnoreCase(deal.token()));
        updated.add(deal);
        try {
            mapper.writeValue(file.toFile(), updated);
            deals = updated;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write " + file, e);
        }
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

    /** Removes a saved deal (reconciliation policy "remove" only). */
    public synchronized void remove(String tokenAddress) {
        List<DeploymentState> updated = new ArrayList<>(all());
        if (updated.removeIf(saved -> saved.token().equalsIgnoreCase(tokenAddress))) {
            write(updated);
        }
    }

    private void write(List<DeploymentState> updated) {
        try {
            mapper.writeValue(file.toFile(), updated);
            deals = updated;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write " + file, e);
        }
    }

    /** All deployed deals, oldest first. */
    public synchronized List<DeploymentState> all() {
        if (deals == null) {
            deals = readFile();
        }
        return List.copyOf(deals);
    }

    /** The latest deal, or null if nothing was deployed yet. */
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
     * HTTP 404 if no saved deal has that token.
     */
    public synchronized DeploymentState require(String tokenAddress) {
        if (tokenAddress == null || tokenAddress.isBlank()) {
            DeploymentState latest = current();
            if (latest == null) {
                throw new ApiException(HttpStatus.CONFLICT, "Nothing deployed yet - call POST /api/deployments first");
            }
            return latest;
        }
        return all().stream()
                .filter(deal -> deal.token().equalsIgnoreCase(tokenAddress))
                .findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "No deployed deal with token " + tokenAddress
                        + " - GET /api/deployments lists the deployed deals"));
    }

    private List<DeploymentState> readFile() {
        if (!Files.exists(file)) {
            return new ArrayList<>();
        }
        try {
            JsonNode json = mapper.readTree(file.toFile());
            List<DeploymentState> loaded = new ArrayList<>();
            if (json.isArray()) {
                for (JsonNode deal : json) {
                    loaded.add(mapper.treeToValue(deal, DeploymentState.class));
                }
            } else if (json.isObject()) {
                loaded.add(mapper.treeToValue(json, DeploymentState.class)); // older file: just the latest deal
            }
            return loaded;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + file, e);
        }
    }
}
