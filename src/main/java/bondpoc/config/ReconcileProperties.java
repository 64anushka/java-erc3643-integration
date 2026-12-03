package bondpoc.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The factory reconciliation job (bondpoc.reconcile): compares the deals the TREXFactory created with the deals the
 * backend knows, and what to do when they differ.
 *
 * @param enabled        false = no scheduled runs (POST /api/reconciliation/run still works)
 * @param intervalMs     time between scheduled runs
 * @param initialDelayMs wait before the first run after startup
 * @param startBlock     where the very first scan starts (e.g. the factory's deployment block); null = the block the
 *                       platform record holds, else only deals created from now on are found
 * @param batchSize      blocks per eth_getLogs call (providers cap the range)
 * @param orphanPolicy   a saved deal that does not exist on-chain: flag (report it), ignore, or remove (delete it)
 * @param detailsPolicy  a deal whose details differ: chain-wins (the chain's values replace the on-chain fields of the
 *                       saved deal; off-chain fields such as the price are kept) or report-only
 * @param missingPolicy  a deal on-chain (deployed by our admin) that is not saved: import it, or report-only
 */
@ConfigurationProperties(prefix = "app.reconcile")
public record ReconcileProperties(
        boolean enabled,
        long intervalMs,
        long initialDelayMs,
        Long startBlock,
        int batchSize,
        String orphanPolicy,
        String detailsPolicy,
        String missingPolicy) {

    public String orphan() {
        return normalized(orphanPolicy, "flag", "flag", "ignore", "remove");
    }

    public String details() {
        return normalized(detailsPolicy, "chain-wins", "chain-wins", "report-only");
    }

    public String missing() {
        return normalized(missingPolicy, "import", "import", "report-only");
    }

    private static String normalized(String value, String fallback, String... allowed) {
        String v = value == null || value.isBlank() ? fallback : value.trim().toLowerCase();
        for (String option : allowed) {
            if (option.equals(v)) {
                return v;
            }
        }
        throw new IllegalStateException("app.reconcile policy must be one of " + String.join(", ", allowed) + ", got: " + value);
    }
}
