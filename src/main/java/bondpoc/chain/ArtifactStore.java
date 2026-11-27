package bondpoc.chain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Reads contract bytecode from the compiled artifacts bundled with this backend
 * (src/main/resources/artifacts/trex and /onchainid), so the backend needs no hardhat project or node_modules.
 * To update them after changing a contract, recompile in T-REX and copy the changed {Name}.json files over.
 */
@Component
public class ArtifactStore {
    private static final String TREX_DIR = "artifacts/trex/";
    private static final String ONCHAINID_DIR = "artifacts/onchainid/";

    /**
     * @param creationBytecode the bytecode sent when deploying (runs the constructor)
     * @param deployedBytecode the runtime code stored on-chain afterwards (its size drives the deployment gas)
     */
    public record Artifact(String contractName, String creationBytecode, String deployedBytecode) {
        /** Size in bytes of the code stored on-chain. */
        public int deployedCodeSize() {
            return hexByteLength(deployedBytecode);
        }

        private static int hexByteLength(String hex) {
            String clean = hex.startsWith("0x") ? hex.substring(2) : hex;
            return clean.length() / 2;
        }
    }

    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, Artifact> cache = new ConcurrentHashMap<>();

    /** Creation bytecode of a T-REX contract. */
    public String trex(String contractName) {
        return trexArtifact(contractName).creationBytecode();
    }

    /** Creation bytecode of an ONCHAINID contract. */
    public String onchainId(String contractName) {
        return onchainIdArtifact(contractName).creationBytecode();
    }

    public Artifact trexArtifact(String contractName) {
        return load(TREX_DIR, contractName);
    }

    public Artifact onchainIdArtifact(String contractName) {
        return load(ONCHAINID_DIR, contractName);
    }

    private Artifact load(String dir, String contractName) {
        return cache.computeIfAbsent(dir + contractName, cacheKey -> {
            String resource = dir + contractName + ".json";
            try (InputStream in = getClass().getClassLoader().getResourceAsStream(resource)) {
                if (in == null) {
                    throw new ChainException("Bundled artifact not found on classpath: " + resource);
                }
                JsonNode json = mapper.readTree(in);
                String creationBytecode = json.path("bytecode").asText();
                if (creationBytecode.isBlank() || creationBytecode.equals("0x")) {
                    throw new ChainException("Artifact " + contractName + " has no bytecode (abstract contract or interface?)");
                }
                return new Artifact(contractName, creationBytecode, json.path("deployedBytecode").asText("0x"));
            } catch (IOException e) {
                throw new ChainException("Could not read artifact " + contractName, e);
            }
        });
    }
}
