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
class FakeEthNode implements AutoCloseable {
    static final long CHAIN_ID = 11155111;
    static final long GAS_ESTIMATE = 100_000;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpServer server;
    private final Map<String, Long> txCount = new HashMap<>();
    private final Map<String, ObjectNode> receipts = new HashMap<>();
    private long block = 100;

    /** Every transaction the node accepted, in order. */
    final List<SignedRawTransaction> sent = new ArrayList<>();
    /** Answers eth_call: calldata -> 0x-hex result. */
    Function<String, String> calls = data -> "0x";
    /** Logs to put into the receipt of a transaction (calldata -> logs). */
    Function<SignedRawTransaction, List<ObjectNode>> logs = tx -> List.of();
    /** When set, the next mined transaction reverts (status 0x0). */
    boolean revertNext;
    /** Gas estimates for calls to this address fail as if the call reverted. */
    String revertingAddress;

    FakeEthNode() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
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

    String url() {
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
            case "eth_chainId" -> json.valueToTree(hex(CHAIN_ID));
            case "eth_blockNumber" -> json.valueToTree(hex(block));
            case "eth_maxPriorityFeePerGas" -> json.valueToTree(hex(1_000_000_000L));
            case "eth_getCode" -> json.valueToTree("0x6080");
            case "eth_getTransactionCount" -> json.valueToTree(hex(txCount.getOrDefault(params.get(0).asText().toLowerCase(), 0L)));
            case "eth_getBlockByNumber" -> latestBlock();
            case "eth_estimateGas" -> {
                if (params.get(0).path("to").asText("").equalsIgnoreCase(revertingAddress)) {
                    throw new IllegalStateException("execution reverted: not allowed");
                }
                yield json.valueToTree(hex(GAS_ESTIMATE));
            }
            case "eth_call" -> json.valueToTree(calls.apply(params.get(0).get("data").asText()));
            case "eth_sendRawTransaction" -> json.valueToTree(mine(params.get(0).asText()));
            case "eth_getTransactionReceipt" -> receipts.get(params.get(0).asText().toLowerCase());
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

    ObjectNode log(String address, List<String> topics, String data) {
        ObjectNode log = json.createObjectNode().put("address", address).put("data", data);
        topics.forEach(log.putArray("topics")::add);
        return log;
    }
}
