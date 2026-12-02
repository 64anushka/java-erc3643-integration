package bondpoc.events;

import bondpoc.chain.ChainException;
import java.io.IOException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.methods.request.EthFilter;
import org.web3j.protocol.core.methods.response.EthBlockNumber;
import org.web3j.protocol.core.methods.response.EthLog;
import org.web3j.protocol.core.methods.response.Log;

/**
 * eth_getLogs and eth_blockNumber with retries and exponential backoff, for transient RPC failures (network blips,
 * rate limits, node timeouts). Gives up with a {@link ChainException} after the last attempt.
 */
@Component
public class RpcLogFetcher {
    private static final Logger log = LoggerFactory.getLogger(RpcLogFetcher.class);

    private final Web3j web3j;
    private final int maxAttempts;
    private final long initialDelayMs;
    private final long maxDelayMs;

    @Autowired
    public RpcLogFetcher(Web3j web3j) {
        this(web3j, 5, 500, 10_000);
    }

    RpcLogFetcher(Web3j web3j, int maxAttempts, long initialDelayMs, long maxDelayMs) {
        this.web3j = web3j;
        this.maxAttempts = maxAttempts;
        this.initialDelayMs = initialDelayMs;
        this.maxDelayMs = maxDelayMs;
    }

    public List<Log> fetchLogs(EthFilter filter) {
        return withRetry("eth_getLogs", () -> {
            EthLog logs = web3j.ethGetLogs(filter).send();
            if (logs.hasError()) {
                String message = logs.getError().getMessage() == null ? "" : logs.getError().getMessage();
                if (message.contains("beyond current head")) {
                    throw new HeadNotReachedException("eth_getLogs: the node is behind the chain head: " + message);
                }
                if (message.contains("pruned history") || logs.getError().getCode() == 4444) {
                    throw new NonRetryable("eth_getLogs: the node no longer serves logs that old (" + message
                            + "); use an archive node or a more recent start block");
                }
                throw new ChainException("eth_getLogs failed: " + message + " (code " + logs.getError().getCode() + ")");
            }
            return logs.getLogs().stream().map(result -> (Log) result.get()).toList();
        });
    }

    public long latestBlockNumber() {
        return withRetry("eth_blockNumber", () -> {
            EthBlockNumber response = web3j.ethBlockNumber().send();
            if (response.hasError()) {
                throw new ChainException("eth_blockNumber failed: " + response.getError().getMessage());
            }
            return response.getBlockNumber().longValueExact();
        });
    }

    /** An answer that will not change on retry (e.g. history the node has pruned). */
    static class NonRetryable extends ChainException {
        NonRetryable(String message) {
            super(message);
        }
    }

    private interface RpcCall<T> {
        T call() throws IOException;
    }

    private <T> T withRetry(String what, RpcCall<T> call) {
        long delay = initialDelayMs;
        for (int attempt = 1; ; attempt++) {
            try {
                return call.call();
            } catch (HeadNotReachedException | NonRetryable e) {
                throw e; // retrying right away cannot help
            } catch (IOException | ChainException e) {
                if (attempt >= maxAttempts) {
                    throw e instanceof ChainException chain ? chain
                            : new ChainException(what + " failed after " + attempt + " attempts: " + e.getMessage(), e);
                }
                log.warn("{} failed (attempt {}/{}), retrying in {} ms: {}", what, attempt, maxAttempts, delay, e.getMessage());
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new ChainException("Interrupted while waiting to retry " + what);
                }
                delay = Math.min(delay * 2, maxDelayMs);
            }
        }
    }
}
