package bondpoc.chain;

import bondpoc.api.ApiException;
import bondpoc.config.AppProperties;
import java.io.IOException;
import java.security.SignatureException;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.web3j.crypto.Hash;
import org.web3j.crypto.RawTransaction;
import org.web3j.crypto.SignedRawTransaction;
import org.web3j.crypto.Sign;
import org.web3j.crypto.TransactionDecoder;
import org.web3j.crypto.TransactionEncoder;
import org.web3j.crypto.transaction.type.Transaction1559;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameter;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.methods.request.Transaction;
import org.web3j.protocol.core.methods.response.EthBlock;
import org.web3j.protocol.core.methods.response.EthCall;
import org.web3j.protocol.core.methods.response.EthEstimateGas;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.protocol.http.HttpService;
import org.web3j.utils.Numeric;

/**
 * JSON-RPC access plus transaction sending for the bond backend. The contract wrappers send through
 * {@link SignerTransactionManager}, which uses this class: every transaction is signed through a {@link TxSigner}
 * (KMS or private key) and sent as an EIP-1559 transaction, including the retry on the
 * "in-flight transaction limit" / "gapped-nonce" errors some Sepolia nodes return for delegated accounts.
 */
@Component
public class ChainClient {
    private static final Logger log = LoggerFactory.getLogger(ChainClient.class);

    private static final List<String> RETRYABLE =
            List.of("in-flight transaction limit reached", "gapped-nonce tx from delegated accounts");
    private static final int MAX_ATTEMPTS = 6;
    private static final long BASE_DELAY_MS = 3000;
    private static final BigInteger FALLBACK_TIP = BigInteger.valueOf(1_500_000_000L);

    private final AppProperties props;
    private static final int READ_ATTEMPTS = 20;
    private static final long READ_RETRY_DELAY_MS = 1500;

    private final Map<String, Long> nextNonce = new ConcurrentHashMap<>();
    /** Sent but not yet mined: tx hash -> the sender's nonce once it is mined. */
    private final Map<String, PendingNonce> pendingNonces = new ConcurrentHashMap<>();

    private record PendingNonce(String from, long nextNonce) {}
    /** Highest block of a transaction this client mined; reads never look at an older state than this. */
    private volatile BigInteger highestMinedBlock;
    private final Web3j web3j;
    /** Underlying transport; used directly for eth_estimateGas with a block number (web3j has no such method). */
    private final HttpService httpService;
    private Long chainId;

    public ChainClient(AppProperties props, Web3j web3j, HttpService httpService) {
        this.props = props;
        this.web3j = web3j;
        this.httpService = httpService;
    }

    // ---------------------------------------------------------------- reads

    public synchronized long chainId() {
        if (chainId == null) {
            try {
                chainId = web3j().ethChainId().send().getChainId().longValueExact();
            } catch (IOException e) {
                throw new ChainException("Cannot reach the RPC node: " + e.getMessage(), e);
            }
        }
        return chainId;
    }

    public BigInteger balance(String address) {
        try {
            return web3j().ethGetBalance(address, DefaultBlockParameterName.LATEST).send().getBalance();
        } catch (IOException e) {
            throw new ChainException("eth_getBalance failed: " + e.getMessage(), e);
        }
    }

    /** True if there is contract code at the address. */
    public boolean hasCode(String address) {
        try {
            String code = web3j().ethGetCode(address, DefaultBlockParameterName.LATEST).send().getCode();
            return code != null && !code.equals("0x");
        } catch (IOException e) {
            throw new ChainException("eth_getCode failed: " + e.getMessage(), e);
        }
    }

    /**
     * eth_call; returns the raw hex result.
     *
     * <p>Public RPC endpoints (e.g. publicnode) spread requests over several nodes, and some lag a few blocks behind.
     * A read right after one of our transactions could then see the state before it (e.g. the factory returning no
     * token right after deployTREXSuite). So once this client has mined a transaction, calls are made at an explicit
     * block that is at least the highest block it mined; a node that does not have that block yet answers with an
     * error, and the call is retried until a node that is up to date answers.
     */
    public String call(String to, String data) {
        String lastError = null;
        for (int attempt = 1; attempt <= READ_ATTEMPTS; attempt++) {
            try {
                EthCall res = web3j().ethCall(Transaction.createEthCallTransaction(null, to, data), readBlock()).send();
                if (!res.hasError()) {
                    return res.getValue();
                }
                String message = res.getError().getMessage() == null ? "" : res.getError().getMessage();
                if (res.isReverted() || message.toLowerCase().contains("revert")) {
                    throw new ChainException("eth_call to " + to + " reverted: " + message);
                }
                lastError = message; // typically "header not found" / "unknown block" from a lagging node
            } catch (IOException e) {
                lastError = e.getMessage();
            }
            log.debug("eth_call to {} failed (attempt {}/{}): {}", to, attempt, READ_ATTEMPTS, lastError);
            sleep(READ_RETRY_DELAY_MS);
        }
        throw new ChainException("eth_call to " + to + " failed: " + lastError);
    }

    /** "latest", or an explicit block that is at least the highest block of a transaction this client mined. */
    private DefaultBlockParameter readBlock() throws IOException {
        BigInteger minimumBlock = highestMinedBlock;
        if (minimumBlock == null) {
            return DefaultBlockParameterName.LATEST;
        }
        BigInteger nodeLatest = web3j().ethBlockNumber().send().getBlockNumber();
        return DefaultBlockParameter.valueOf(nodeLatest.max(minimumBlock));
    }

    /** Waits (up to ~30s) until the node serves contract code at the address. */
    public void awaitCode(String address) {
        waitForCode(address);
    }

    /**
     * Current EIP-1559 fees. Transactions are sent with maxPriorityFeePerGas = {@code priorityFeePerGas} and
     * maxFeePerGas = 2 * baseFee + tip, so {@link #maxFeePerGas()} is the most one unit of gas can cost.
     */
    public record FeeQuote(BigInteger baseFeePerGas, BigInteger priorityFeePerGas) {
        /** What a unit of gas costs right now (base fee + tip). */
        public BigInteger expectedFeePerGas() {
            return baseFeePerGas.add(priorityFeePerGas);
        }

        /** The cap the transactions are signed with; the base fee can rise up to this before a tx is rejected. */
        public BigInteger maxFeePerGas() {
            return baseFeePerGas.multiply(BigInteger.TWO).add(priorityFeePerGas);
        }
    }

    public FeeQuote feeQuote() {
        try {
            EthBlock.Block latest = web3j().ethGetBlockByNumber(DefaultBlockParameterName.LATEST, false).send().getBlock();
            BigInteger baseFee = latest.getBaseFeePerGas() != null ? latest.getBaseFeePerGas() : BigInteger.ZERO;
            return new FeeQuote(baseFee, priorityFee());
        } catch (IOException e) {
            throw new ChainException("Reading the latest block failed: " + e.getMessage(), e);
        }
    }

    /**
     * eth_estimateGas for a call ({@code to} set) or a contract creation ({@code to} null).
     * Throws {@link ChainException} if the transaction would revert.
     */
    public BigInteger estimateGas(String from, String to, String data) {
        try {
            return estimateGas(from, to, data, "gas estimate");
        } catch (IOException e) {
            throw new ChainException("eth_estimateGas failed: " + e.getMessage(), e);
        }
    }

    // --------------------------------------------------------------- writes

    /**
     * Signs and sends a contract call ({@code to} set) or a contract creation ({@code to} null) from the signer's
     * account, with nonce, gas and fees filled in, and returns the transaction hash ({@link #awaitReceipt} waits for
     * it). The contract wrappers send through here via {@link SignerTransactionManager}.
     */
    String submit(TxSigner signer, String to, String data, String label) {
        return withRetry(label, () -> submitOnce(signer, to, data, label));
    }

    private String submitOnce(TxSigner signer, String to, String data, String label) {
        try {
            String from = signer.address();
            BigInteger nonce = nextNonce(from);
            RawTransaction raw = buildTransaction(from, nonce, to, data, label);

            Sign.SignatureData signature = signer.signDigest(Hash.sha3(TransactionEncoder.encode(raw)));
            String hash = sendRaw(Numeric.toHexString(TransactionEncoder.encode(raw, signature)), label);
            // The local nonce moves on only once the transaction is mined (see awaitReceipt): one that is never mined
            // leaves its nonce free for the next transaction.
            pendingNonces.put(hash.toLowerCase(), new PendingNonce(from.toLowerCase(), nonce.longValueExact() + 1));
            return hash;
        } catch (IOException e) {
            throw new ChainException(label + " failed: " + e.getMessage(), e);
        }
    }

    /**
     * Waits until the transaction is mined and returns its receipt, without checking its status (the caller does).
     * Reads and gas estimates afterwards look at a block that includes it.
     */
    TransactionReceipt awaitReceipt(String hash) {
        long deadline = System.currentTimeMillis() + props.chain().receiptTimeoutSeconds() * 1000;
        try {
            while (System.currentTimeMillis() < deadline) {
                Optional<TransactionReceipt> receipt = web3j().ethGetTransactionReceipt(hash).send().getTransactionReceipt();
                if (receipt.isPresent()) {
                    recordMinedBlock(receipt.get().getBlockNumber());
                    PendingNonce pending = pendingNonces.remove(hash.toLowerCase());
                    if (pending != null) {
                        nextNonce.put(pending.from(), pending.nextNonce());
                    }
                    return receipt.get();
                }
                sleep(1500);
            }
        } catch (IOException e) {
            throw new ChainException("eth_getTransactionReceipt failed for tx " + hash + ": " + e.getMessage(), e);
        }
        throw new ChainException("Transaction " + hash + " was not mined within " + props.chain().receiptTimeoutSeconds() + "s");
    }

    /**
     * An EIP-1559 transaction that its sender still has to sign (e.g. an investor, whose key the backend does not
     * have). All numbers are 0x-hex strings, so the fields can be passed as-is to a wallet (MetaMask
     * eth_sendTransaction, ethers.js). {@code unsignedRawTransaction} is the serialized unsigned transaction and
     * {@code signingHash} the keccak-256 hash a raw signer (HSM, KMS, ...) has to sign.
     */
    public record UnsignedTransaction(
            String from, String to, String data, String value, String chainId, String nonce, String gas,
            String maxFeePerGas, String maxPriorityFeePerGas, String type,
            String unsignedRawTransaction, String signingHash) {}

    /** Builds (but does not sign or send) a contract call from {@code from}, with nonce, gas and fees filled in. */
    public UnsignedTransaction buildUnsignedTransaction(String from, String to, String data, String label) {
        try {
            BigInteger nonce = BigInteger.valueOf(minedCount(from));
            RawTransaction raw = buildTransaction(from, nonce, to, data, label);
            byte[] unsigned = TransactionEncoder.encode(raw);
            Transaction1559 fields = (Transaction1559) raw.getTransaction();
            return new UnsignedTransaction(
                    from, to, data, "0x0",
                    Numeric.toHexStringWithPrefix(BigInteger.valueOf(chainId())),
                    Numeric.toHexStringWithPrefix(nonce),
                    Numeric.toHexStringWithPrefix(raw.getGasLimit()),
                    Numeric.toHexStringWithPrefix(fields.getMaxFeePerGas()),
                    Numeric.toHexStringWithPrefix(fields.getMaxPriorityFeePerGas()),
                    "0x2",
                    Numeric.toHexString(unsigned),
                    Numeric.toHexString(Hash.sha3(unsigned)));
        } catch (IOException e) {
            throw new ChainException(label + " failed: " + e.getMessage(), e);
        }
    }

    /**
     * Sends a transaction that someone else already signed (e.g. an investor in their wallet) and waits until it is
     * mined. The sender is recovered from the signature.
     */
    public TxResult broadcast(String signedRawTransaction) {
        String label;
        try {
            SignedRawTransaction decoded = (SignedRawTransaction) TransactionDecoder.decode(signedRawTransaction);
            label = "signed transaction from " + decoded.getFrom() + " to " + decoded.getTo();
        } catch (SignatureException | RuntimeException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Not a valid signed transaction. Pass the transaction after the "
                    + "investor signed it (0x-hex, e.g. the output of ethers wallet.signTransaction), not the unsigned one.");
        }
        try {
            TransactionReceipt receipt = awaitReceipt(sendRaw(signedRawTransaction, label));
            if (!receipt.isStatusOK()) {
                throw new ChainException(label + " reverted on-chain (tx " + receipt.getTransactionHash() + ")");
            }
            log.info("{} mined: {}", label, receipt.getTransactionHash());
            return TxResult.of(label, receipt);
        } catch (IOException e) {
            throw new ChainException(label + " failed: " + e.getMessage(), e);
        }
    }

    /**
     * Fills in gas (estimate + 25%) and EIP-1559 fees (tip, max fee = 2 x base fee + tip) for a call or deployment.
     */
    private RawTransaction buildTransaction(String from, BigInteger nonce, String to, String data, String label) throws IOException {
        if (to != null) {
            // Every call goes to a contract. If the node serving us has not seen it yet (e.g. a token created by
            // the factory one block ago), eth_estimateGas would price a plain transfer and the tx would run out of gas.
            waitForCode(to);
        }
        EthBlock.Block latest = web3j().ethGetBlockByNumber(DefaultBlockParameterName.LATEST, false).send().getBlock();
        BigInteger gas = estimateGas(from, to, data, label);
        gas = gas.multiply(BigInteger.valueOf(125)).divide(BigInteger.valueOf(100));
        if (latest.getGasLimit() != null && gas.compareTo(latest.getGasLimit()) > 0) {
            gas = latest.getGasLimit();
        }

        BigInteger tip = priorityFee();
        BigInteger baseFee = latest.getBaseFeePerGas() != null ? latest.getBaseFeePerGas() : BigInteger.ZERO;
        BigInteger maxFee = baseFee.multiply(BigInteger.TWO).add(tip);
        return RawTransaction.createTransaction(chainId(), nonce, gas, to == null ? "" : to, BigInteger.ZERO, data, tip, maxFee);
    }

    /** eth_sendRawTransaction; returns the transaction hash. */
    private String sendRaw(String signedHex, String label) throws IOException {
        EthSendTransaction sent = web3j().ethSendRawTransaction(signedHex).send();
        if (sent.hasError()) {
            throw new ChainException(label + " rejected by the node: " + sent.getError().getMessage());
        }
        return sent.getTransactionHash();
    }

    /**
     * Nonce = mined transaction count (never "pending"), bumped by a local counter after each send. Sepolia nodes
     * answer "pending" nonce queries inconsistently for EIP-7702 delegated accounts, and every transaction here is
     * awaited before the next one is sent. If the node lags behind what was already sent, wait for it to catch up.
     */
    private BigInteger nextNonce(String from) throws IOException {
        long local = nextNonce.getOrDefault(from.toLowerCase(), 0L);
        long mined = minedCount(from);
        for (int i = 0; i < 20 && mined < local; i++) {
            sleep(1500);
            mined = minedCount(from);
        }
        return BigInteger.valueOf(Math.max(mined, local));
    }

    private long minedCount(String address) throws IOException {
        return web3j().ethGetTransactionCount(address, DefaultBlockParameterName.LATEST)
                .send().getTransactionCount().longValueExact();
    }

    /**
     * eth_estimateGas at the same block as {@link #call}: at least the highest block this client mined. With "latest",
     * a load-balanced RPC can answer from a node that has not seen our previous transaction yet (e.g. the identity
     * registry created by deployTREXSuite one block ago); the estimate is then far too low and the transaction runs
     * out of gas on-chain. A node that does not have the block yet answers with an error and we ask again.
     */
    private BigInteger estimateGas(String from, String to, String data, String label) throws IOException {
        Transaction tx = to == null
                ? Transaction.createContractTransaction(from, null, null, data)
                : Transaction.createFunctionCallTransaction(from, null, null, null, to, BigInteger.ZERO, data);
        String lastError = null;
        for (int attempt = 1; attempt <= READ_ATTEMPTS; attempt++) {
            EthEstimateGas est = new Request<>("eth_estimateGas", List.of(tx, readBlock().getValue()),
                    httpService(), EthEstimateGas.class).send();
            if (!est.hasError()) {
                return est.getAmountUsed();
            }
            String message = est.getError().getMessage() == null ? "" : est.getError().getMessage();
            if (message.toLowerCase().contains("revert")) {
                throw new ChainException(label + " would fail (gas estimation): " + message);
            }
            lastError = message; // typically "header not found" / "unknown block" from a lagging node
            log.debug("eth_estimateGas for {} failed (attempt {}/{}): {}", label, attempt, READ_ATTEMPTS, lastError);
            sleep(READ_RETRY_DELAY_MS);
        }
        throw new ChainException(label + " would fail (gas estimation): " + lastError);
    }

    private BigInteger priorityFee() {
        try {
            var res = web3j().ethMaxPriorityFeePerGas().send();
            if (!res.hasError() && res.getMaxPriorityFeePerGas() != null && res.getMaxPriorityFeePerGas().signum() > 0) {
                return res.getMaxPriorityFeePerGas();
            }
        } catch (Exception ignored) {
            // fall through to the default tip
        }
        return FALLBACK_TIP;
    }

    /**
     * A load-balanced node may not serve freshly deployed code immediately; wait up to ~30s for it.
     * Checked at the same block as reads and gas estimates, so "code found" holds for the estimate that follows.
     */
    private void waitForCode(String address) {
        try {
            for (int i = 0; i < 20; i++) {
                String code = web3j().ethGetCode(address, readBlock()).send().getCode();
                if (code != null && !code.equals("0x")) {
                    return;
                }
                sleep(1500);
            }
        } catch (IOException e) {
            throw new ChainException("eth_getCode failed: " + e.getMessage(), e);
        }
    }

    private void recordMinedBlock(BigInteger blockNumber) {
        synchronized (this) {
            if (blockNumber != null && (highestMinedBlock == null || blockNumber.compareTo(highestMinedBlock) > 0)) {
                highestMinedBlock = blockNumber;
            }
        }
    }

    // -------------------------------------------------------------- helpers

    private <T> T withRetry(String label, java.util.function.Supplier<T> action) {
        for (int attempt = 1; ; attempt++) {
            try {
                return action.get();
            } catch (ChainException e) {
                String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
                boolean retryable = RETRYABLE.stream().anyMatch(msg::contains);
                if (!retryable || attempt >= MAX_ATTEMPTS) {
                    throw e;
                }
                long delay = BASE_DELAY_MS * (1L << (attempt - 1));
                log.warn("{}: transient node error, retrying in {}s (attempt {}/{})", label, delay / 1000, attempt, MAX_ATTEMPTS);
                sleep(delay);
            }
        }
    }

    private Web3j web3j() {
        requireRpcUrl();
        return web3j;
    }

    private HttpService httpService() {
        requireRpcUrl();
        return httpService;
    }

    private void requireRpcUrl() {
        String url = props.chain().rpcUrl();
        if (url == null || url.isBlank()) {
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "SEPOLIA_RPC_URL is not configured");
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ChainException("Interrupted while waiting for the chain");
        }
    }
}
