package bondpoc.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The ERC-20 Approval event listener (bondpoc.events.ApprovalListener).
 *
 * @param enabled        false = not listening (the GET / backfill APIs still work)
 * @param startBlock     first run only (nothing stored yet): the block to start at; null = the current block
 * @param pollIntervalMs how often web3j polls the event filter, and how often the watched contracts are re-checked
 * @param batchSize      blocks per eth_getLogs call of the backfill API (providers cap the range)
 * @param extraContracts more ERC-20 contracts to watch, besides the cash and bond tokens of every deployed deal
 */
@ConfigurationProperties(prefix = "app.approval-listener")
public record ApprovalListenerProperties(
        boolean enabled,
        Long startBlock,
        long pollIntervalMs,
        int batchSize,
        List<String> extraContracts) {}
