package bondpoc.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import bondpoc.config.AppProperties;
import bondpoc.model.PlatformContracts;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Component;

/**
 * Saves the platform contracts (steps 1-6) per chain in a JSON file (implementations-state.json),
 * so they are deployed only once and reused by every later deployment.
 */
@Component
public class PlatformStore {
    private final Path file;
    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public PlatformStore(AppProperties appProperties) {
        this.file = Path.of(appProperties.implementationsFile()).toAbsolutePath();
    }

    /** The saved platform for this chain, or an empty one (all addresses null) if nothing was saved yet. */
    public synchronized PlatformContracts load(long chainId) {
        PlatformContracts saved = readFile().get(Long.toString(chainId));
        return saved != null ? saved : new PlatformContracts();
    }

    public synchronized void save(long chainId, PlatformContracts platform) {
        Map<String, PlatformContracts> platformsByChain = readFile();
        platformsByChain.put(Long.toString(chainId), platform);
        try {
            mapper.writeValue(file.toFile(), platformsByChain);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not write " + file, e);
        }
    }

    private Map<String, PlatformContracts> readFile() {
        if (!Files.exists(file)) {
            return new TreeMap<>();
        }
        try {
            return new TreeMap<>(mapper.readValue(file.toFile(), new TypeReference<Map<String, PlatformContracts>>() {}));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + file, e);
        }
    }
}
