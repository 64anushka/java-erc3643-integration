package bondpoc.chain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.security.SignatureException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.web3j.crypto.ContractUtils;
import org.web3j.crypto.Hash;
import org.web3j.crypto.SignedRawTransaction;
import org.web3j.crypto.TransactionDecoder;

/**
 * A minimal in-process JSON-RPC "node" for tests: it accepts signed raw transactions (checking the sender's nonce),
 * mines each one immediately into a new block and returns a receipt. Reads ({@code eth_call}) are answered by a
 * function of the calldata that the test provides.
 */
public class FakeEthNode implements AutoCloseable {
    /** Chain id the node reports by default: a public chain, so dynamic gas applies. */
    public static final long PUBLIC_CHAIN_ID = 11155111;
    static final long GAS_ESTIMATE = 100_000;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpServer server;
    private final Map<String, Long> txCount = new HashMap<>();
    private final Map<String, ObjectNode> receipts = new HashMap<>();
    private long block = 100;

    /** The chain id the node reports. */
    public long chainId = PUBLIC_CHAIN_ID;
    /** Number of eth_estimateGas requests received. */
    int estimateGasCalls;
    /** The request target of every HTTP request (an absolute URL when it came through a proxy). */
    public final List<String> requestTargets = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** Every transaction the node accepted, in order. */
    final List<SignedRawTransaction> sent = new ArrayList<>();
    /** Answers eth_call: calldata -> 0x-hex result. */
    public Function<String, String> calls = data -> "0x";
    /** Addresses (lowercase) that have no contract code: eth_getCode answers 0x for them. */
    public final java.util.Set<String> noCode = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Logs to put into the receipt of a transaction (calldata -> logs). */
    Function<SignedRawTransaction, List<ObjectNode>> logs = tx -> List.of();
    /** When set, the next mined transaction reverts (status 0x0). */
    boolean revertNext;
    /** Logs already on the chain, answered by eth_getLogs (filtered by block range, address and topic0). */
    public final List<ObjectNode> chainLogs = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Number of eth_getLogs requests received. */
    public int getLogsCalls;
    /** If set, eth_getLogs answers with this JSON-RPC error message. */
    public volatile String getLogsError;
    /** Number of eth_newFilter requests received. */
    public int newFilterCalls;

    /** An eth_newFilter filter and the logs it already returned. */
    private record InstalledFilter(JsonNode filter, java.util.Set<String> delivered) {}
    private final Map<String, InstalledFilter> filters = new java.util.concurrent.ConcurrentHashMap<>();
    private long lastFilterId;

    /** Forgets every installed filter, like a public node does after a while ("filter not found"). */
    public void dropFilters() {
        filters.clear();
    }

    /** The fromBlock of every filter installed so far, in order. */
    public final List<Long> filterFromBlocks = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Gas estimates for calls to this address fail as if the call reverted. */
    String revertingAddress;

    /**
     * When set, the node acts like an HTTP proxy that requires this Proxy-Authorization header: requests without it
     * get 407 Proxy Authentication Required.
     */
    public String requiredProxyAuthorization;

    public FakeEthNode() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requestTargets.add(exchange.getRequestURI().toString());
            if (requiredProxyAuthorization != null
                    && !requiredProxyAuthorization.equals(exchange.getRequestHeaders().getFirst("Proxy-Authorization"))) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Proxy-Authenticate", "Basic realm=\"proxy\"");
                exchange.sendResponseHeaders(407, -1);
                exchange.close();
                return;
            }
            JsonNode request = json.readTree(exchange.getRequestBody());
            ObjectNode response = json.createObjectNode().put("jsonrpc", "2.0");
            response.set("id", request.get("id"));
            try {
                response.set("result", handle(request.get("method").asText(), request.get("params")));
            } catch (RuntimeException | SignatureException e) {
                response.putObject("error").put("code", -32000).put("message", e.getMessage());
            }
            byte[] body = json.writeValueAsBytes(response);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    static String word(String hexNoPrefix) {
        return "0".repeat(64 - hexNoPrefix.length()) + hexNoPrefix;
    }

    private static String hex(long value) {
        return "0x" + Long.toHexString(value);
    }

    private JsonNode handle(String method, JsonNode params) throws SignatureException {
        return switch (method) {
            case "eth_chainId" -> json.valueToTree(hex(chainId));
            case "eth_blockNumber" -> json.valueToTree(hex(block));
            case "eth_maxPriorityFeePerGas" -> json.valueToTree(hex(1_000_000_000L));
            case "eth_getCode" -> json.valueToTree(noCode.contains(params.get(0).asText().toLowerCase()) ? "0x" : "0x6080");
            case "eth_getTransactionCount" -> json.valueToTree(hex(txCount.getOrDefault(params.get(0).asText().toLowerCase(), 0L)));
            case "eth_getBlockByNumber" -> latestBlock();
            case "eth_estimateGas" -> {
                estimateGasCalls++;
                if (params.get(0).path("to").asText("").equalsIgnoreCase(revertingAddress)) {
                    throw new IllegalStateException("execution reverted: not allowed");
                }
                yield json.valueToTree(hex(GAS_ESTIMATE));
            }
            case "eth_call" -> json.valueToTree(calls.apply(params.get(0).get("data").asText()));
            case "eth_sendRawTransaction" -> json.valueToTree(mine(params.get(0).asText()));
            case "eth_getTransactionReceipt" -> receipts.get(params.get(0).asText().toLowerCase());
            case "eth_getLogs" -> {
                getLogsCalls++;
                if (getLogsError != null) {
                    throw new IllegalStateException(getLogsError);
                }
                yield getLogs(params.get(0));
            }
            case "eth_newFilter" -> {
                newFilterCalls++;
                filterFromBlocks.add(blockNumber(params.get(0).get("fromBlock")));
                String id = hex(++lastFilterId);
                filters.put(id, new InstalledFilter(params.get(0), new java.util.HashSet<>()));
                yield json.valueToTree(id);
            }
            case "eth_getFilterLogs", "eth_getFilterChanges" -> {
                InstalledFilter installed = filters.get(params.get(0).asText());
                if (installed == null) {
                    throw new IllegalStateException("filter not found"); // what a node says after dropping it
                }
                ArrayNode fresh = json.createArrayNode();
                for (JsonNode log : getLogs(installed.filter())) {
                    if (installed.delivered().add(log.get("transactionHash").asText() + "#" + log.get("logIndex").asText())) {
                        fresh.add(log);
                    }
                }
                yield fresh;
            }
            case "eth_uninstallFilter" -> json.valueToTree(filters.remove(params.get(0).asText()) != null);
            default -> throw new IllegalStateException("method not supported by the fake node: " + method);
        };
    }

    private String mine(String raw) throws SignatureException {
        SignedRawTransaction tx = (SignedRawTransaction) TransactionDecoder.decode(raw);
        String from = tx.getFrom().toLowerCase();
        long expectedNonce = txCount.getOrDefault(from, 0L);
        if (tx.getNonce().longValueExact() != expectedNonce) {
            throw new IllegalStateException("nonce too low/high: got " + tx.getNonce() + ", expected " + expectedNonce);
        }
        sent.add(tx);
        txCount.put(from, expectedNonce + 1);
        block++;

        String hash = Hash.sha3(raw);
        boolean creation = tx.getTo() == null || tx.getTo().isEmpty() || tx.getTo().equals("0x");
        ObjectNode receipt = json.createObjectNode()
                .put("transactionHash", hash).put("transactionIndex", "0x0").put("blockHash", "0x" + "22".repeat(32))
                .put("blockNumber", hex(block)).put("from", tx.getFrom()).put("cumulativeGasUsed", hex(90_000))
                .put("gasUsed", hex(90_000)).put("logsBloom", "0x" + "00".repeat(256)).put("type", "0x2")
                .put("effectiveGasPrice", hex(3_000_000_000L)).put("status", revertNext ? "0x0" : "0x1");
        revertNext = false;
        if (creation) {
            receipt.putNull("to");
            receipt.put("contractAddress", ContractUtils.generateContractAddress(tx.getFrom(), tx.getNonce()));
        } else {
            receipt.put("to", tx.getTo());
            receipt.putNull("contractAddress");
        }
        ArrayNode receiptLogs = receipt.putArray("logs");
        for (ObjectNode log : logs.apply(tx)) {
            log.put("blockNumber", hex(block)).put("transactionHash", hash).put("transactionIndex", "0x0")
                    .put("blockHash", "0x" + "22".repeat(32)).put("logIndex", "0x0").put("removed", false);
            receiptLogs.add(log);
        }
        receipts.put(hash.toLowerCase(), receipt);
        return hash;
    }

    private ObjectNode latestBlock() {
        String zero32 = "0x" + "00".repeat(32);
        ObjectNode b = json.createObjectNode()
                .put("number", hex(block)).put("hash", "0x" + "11".repeat(32)).put("parentHash", zero32)
                .put("gasLimit", hex(30_000_000)).put("gasUsed", "0x0").put("baseFeePerGas", hex(2_000_000_000L))
                .put("timestamp", "0x1").put("miner", "0x" + "00".repeat(20)).put("difficulty", "0x0")
                .put("totalDifficulty", "0x0").put("size", "0x0").put("extraData", "0x").put("nonce", "0x0000000000000000")
                .put("sha3Uncles", zero32).put("logsBloom", "0x" + "00".repeat(256)).put("transactionsRoot", zero32)
                .put("stateRoot", zero32).put("receiptsRoot", zero32).put("mixHash", zero32);
        b.putArray("transactions");
        b.putArray("uncles");
        return b;
    }

    public ObjectNode log(String address, List<String> topics, String data) {
        ObjectNode log = json.createObjectNode().put("address", address).put("data", data);
        topics.forEach(log.putArray("topics")::add);
        return log;
    }

    /** The chain head: eth_blockNumber answers this. */
    public void setLatestBlock(long latestBlock) {
        this.block = latestBlock;
    }

    /** Puts a log on the chain at {@code blockNumber} (found by eth_getLogs). */
    public ObjectNode addChainLog(String address, List<String> topics, String data, long blockNumber, String txHash, int logIndex) {
        ObjectNode log = log(address, topics, data);
        log.put("blockNumber", hex(blockNumber)).put("blockHash", "0x" + "33".repeat(32)).put("transactionHash", txHash)
                .put("transactionIndex", "0x0").put("logIndex", hex(logIndex)).put("removed", false);
        chainLogs.add(log);
        return log;
    }

    private long blockNumber(JsonNode tag) {
        String value = tag == null ? "latest" : tag.asText();
        return value.equals("latest") || value.equals("pending") ? block : Long.decode(value);
    }

    private ArrayNode getLogs(JsonNode filter) {
        long from = blockNumber(filter.get("fromBlock"));
        long to = blockNumber(filter.get("toBlock"));
        List<String> addresses = new ArrayList<>();
        JsonNode address = filter.get("address");
        if (address != null && address.isArray()) {
            address.forEach(a -> addresses.add(a.asText().toLowerCase()));
        } else if (address != null && address.isTextual()) {
            addresses.add(address.asText().toLowerCase());
        }
        JsonNode topics = filter.get("topics");
        String topic0 = topics != null && topics.size() > 0 && topics.get(0).isTextual() ? topics.get(0).asText() : null;
        ArrayNode result = json.createArrayNode();
        for (ObjectNode log : chainLogs) {
            long number = Long.decode(log.get("blockNumber").asText());
            boolean inRange = number >= from && number <= to;
            boolean addressMatches = addresses.isEmpty() || addresses.contains(log.get("address").asText().toLowerCase());
            boolean topicMatches = topic0 == null || log.get("topics").get(0).asText().equalsIgnoreCase(topic0);
            if (inRange && addressMatches && topicMatches) {
                result.add(log);
            }
        }
        return result;
    }
}
