package bondpoc.model;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Addresses of the shared platform contracts (deployment steps 1-6) on one chain.
 *
 * <p>The platform is deployed once and reused by every deal. A field that is {@code null} means
 * "this contract still has to be deployed".
 *
 * <p>Saved as JSON by {@code PlatformStore}. The {@link JsonAlias} names are the keys used by older versions
 * of the file, so an existing file keeps working.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class PlatformContracts {

    // Step 1: T-REX implementation contracts (master copies that every deal's proxies point to)
    @JsonAlias("token")
    public String tokenImplementation;
    @JsonAlias("claimTopicsRegistry")
    public String claimTopicsRegistryImplementation;
    @JsonAlias("trustedIssuersRegistry")
    public String trustedIssuersRegistryImplementation;
    @JsonAlias("identityRegistryStorage")
    public String identityRegistryStorageImplementation;
    @JsonAlias("identityRegistry")
    public String identityRegistryImplementation;
    @JsonAlias("modularCompliance")
    public String modularComplianceImplementation;

    // Step 2: registry of the implementation contracts
    public String implementationAuthority;

    // Step 3: factories (IdFactory creates identities, TREXFactory creates deals)
    public String idFactory;
    @JsonAlias("factory")
    public String trexFactory;

    // Step 4: access-controlled entry point that owns the TREXFactory
    public String gateway;

    // Step 5: compliance module limiting the number of bonds per deal
    public String supplyLimitModule;

    // Step 6: test cash token (stablecoin, e.g. EURd) and the delivery-versus-payment swap contract
    public String cashToken;
    @JsonAlias("dvd")
    public String dvdManager;

    /** Blocks the TREXFactory and the gateway were deployed in (where the reconciliation job starts scanning); null = unknown. */
    public Long factoryBlock;
    public Long gatewayBlock;

    /** The admin wallet that deployed (and owns) the platform contracts. */
    public String admin;

    @JsonIgnore
    public boolean hasImplementations() {
        return tokenImplementation != null && claimTopicsRegistryImplementation != null
                && trustedIssuersRegistryImplementation != null && identityRegistryStorageImplementation != null
                && identityRegistryImplementation != null && modularComplianceImplementation != null;
    }

    public void clearImplementations() {
        tokenImplementation = null;
        claimTopicsRegistryImplementation = null;
        trustedIssuersRegistryImplementation = null;
        identityRegistryStorageImplementation = null;
        identityRegistryImplementation = null;
        modularComplianceImplementation = null;
    }

    /** The factories and the gateway are always deployed (and reused) together, because the gateway owns the factory. */
    @JsonIgnore
    public boolean hasFactoriesAndGateway() {
        return idFactory != null && trexFactory != null && gateway != null;
    }

    public void clearFactoriesAndGateway() {
        idFactory = null;
        trexFactory = null;
        gateway = null;
        factoryBlock = null;
        gatewayBlock = null;
    }
}
