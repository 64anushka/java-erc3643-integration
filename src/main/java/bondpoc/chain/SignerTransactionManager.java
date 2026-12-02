package bondpoc.chain;

import java.io.IOException;
import java.math.BigInteger;
import java.util.function.Supplier;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameter;
import org.web3j.protocol.core.methods.response.EthGetCode;
import org.web3j.protocol.core.methods.response.EthSendTransaction;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.tx.TransactionManager;
import org.web3j.tx.response.TransactionReceiptProcessor;

/**
 * The web3j {@link TransactionManager} behind every contract wrapper (bondpoc.chain.contracts): the wrappers encode
 * the calls, this class hands them to {@link ChainClient}.
 *
 * <p>web3j's own RawTransactionManager only signs with a local private key, so this one signs through a
 * {@link TxSigner} (AWS KMS or a private key) and keeps ChainClient's handling of public nodes: mined-count nonces,
 * retries on transient node errors, and reads at a block that includes our own transactions. The gas the wrapper
 * asks for is completed by {@link ChainAwareGasProvider#forTransaction} (e.g. the estimated gas limit).
 */
public class SignerTransactionManager extends TransactionManager {
    private final ChainClient chain;
    private final Web3j web3j;
    private final Supplier<TxSigner> signer;
    private final ChainAwareGasProvider gasProvider;

    /** @param signer the sender; only asked for when the first transaction is sent */
    public SignerTransactionManager(ChainClient chain, Web3j web3j, Supplier<TxSigner> signer,
                                    ChainAwareGasProvider gasProvider) {
        super(new ReceiptProcessor(web3j, chain), null);
        this.chain = chain;
        this.web3j = web3j;
        this.signer = signer;
        this.gasProvider = gasProvider;
    }

    @Override
    public String getFromAddress() {
        return signer.get().address();
    }

    /** Legacy (gasPrice) path: every transaction here is EIP-1559, so the gas price becomes the max fee. */
    @Override
    public EthSendTransaction sendTransaction(BigInteger gasPrice, BigInteger gasLimit, String to, String data,
                                              BigInteger value, boolean constructor) {
        return submit(to, data, value, constructor, new GasSettings(gasLimit, null, gasPrice));
    }

    /** The gas the wrapper got from the gas provider; whatever it left null is decided by the gas provider here. */
    @Override
    public EthSendTransaction sendEIP1559Transaction(long chainId, BigInteger maxPriorityFeePerGas, BigInteger maxFeePerGas,
                                                     BigInteger gasLimit, String to, String data, BigInteger value,
                                                     boolean constructor) {
        return submit(to, data, value, constructor, new GasSettings(gasLimit, maxPriorityFeePerGas, maxFeePerGas));
    }

    @Override
    public String sendCall(String to, String data, DefaultBlockParameter ignored) {
        return chain.call(to, data);
    }

    @Override
    public EthGetCode getCode(String contractAddress, DefaultBlockParameter block) throws IOException {
        return web3j.ethGetCode(contractAddress, block).send();
    }

    private EthSendTransaction submit(String to, String data, BigInteger value, boolean constructor, GasSettings requested) {
        if (value != null && value.signum() != 0) {
            throw new IllegalArgumentException("Sending ETH with a contract call is not supported");
        }
        TxSigner sender = signer.get();
        String target = constructor ? null : to;
        GasSettings gas = gasProvider.forTransaction(sender.address(), target, data, requested);
        String hash = chain.submit(sender, target, data, target == null ? "contract deployment" : "call to " + target, gas);
        EthSendTransaction response = new EthSendTransaction();
        response.setResult(hash);
        return response;
    }

    /** Waits with ChainClient's timeout, so a mined transaction also moves its nonce and read block forward. */
    private static final class ReceiptProcessor extends TransactionReceiptProcessor {
        private final ChainClient chain;

        ReceiptProcessor(Web3j web3j, ChainClient chain) {
            super(web3j);
            this.chain = chain;
        }

        @Override
        public TransactionReceipt waitForTransactionReceipt(String transactionHash) {
            return chain.awaitReceipt(transactionHash);
        }
    }
}
