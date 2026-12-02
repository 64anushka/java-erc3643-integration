package bondpoc.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The ERC-20 Approval event listener (bondpoc.events.ApprovalListener).
 *
 * @param enabled                 false = not listening (the GET / backfill APIs still work)
 * @param startBlock              first run only (nothing processed yet): the block to start at; null = the current block
 * @param pollIntervalMs          polling: how often eth_getLogs runs; always: how often the watched contracts are re-checked
 * @param batchSize               blocks per eth_getLogs call (catch-up and backfill; providers cap the range)
 * @param extraContracts          more ERC-20 contracts to watch, besides the cash token of every deployed deal
 * @param strategy                websocket (eth_subscribe push, needs wsUrl) or polling (eth_getLogs every pollIntervalMs)
 * @param wsUrl                   WebSocket endpoint of the node; empty = polling even if strategy is websocket
 * @param reconnectInitialDelayMs WebSocket: first wait before reconnecting
 * @param reconnectMaxDelayMs     WebSocket: longest wait before reconnecting
 * @param reconnectMultiplier     WebSocket: the wait grows by this factor with every failed attempt
 * @param newContractLookbackBlocks a new deal's contracts are scanned from this many blocks before the checkpoint
 * @param maxAddressesPerRequest  contracts per eth_getLogs call (public nodes cap this, e.g. publicnode at 10)
 */
@ConfigurationProperties(prefix = "app.approval-listener")
public record ApprovalListenerProperties(
        boolean enabled,
        Long startBlock,
        long pollIntervalMs,
        int batchSize,
        List<String> extraContracts,
        String strategy,
        String wsUrl,
        long reconnectInitialDelayMs,
        long reconnectMaxDelayMs,
        double reconnectMultiplier,
        long newContractLookbackBlocks,
        int maxAddressesPerRequest) {

    /** True if the WebSocket push subscription is used (strategy websocket and a WebSocket URL configured). */
    public boolean useWebSocket() {
        return "websocket".equalsIgnoreCase(strategy == null ? "" : strategy.trim()) && wsUrl != null && !wsUrl.isBlank();
    }
}
