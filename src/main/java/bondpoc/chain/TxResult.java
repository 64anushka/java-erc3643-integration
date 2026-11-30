package bondpoc.chain;

import java.math.BigInteger;
import org.web3j.protocol.core.methods.response.TransactionReceipt;

/** A mined transaction. {@code contractAddress} is only set for deployments. */
public record TxResult(String label, String hash, String contractAddress, BigInteger gasUsed, BigInteger blockNumber) {

    public static TxResult of(String label, TransactionReceipt receipt) {
        return new TxResult(label, receipt.getTransactionHash(), receipt.getContractAddress(), receipt.getGasUsed(),
                receipt.getBlockNumber());
    }
}
