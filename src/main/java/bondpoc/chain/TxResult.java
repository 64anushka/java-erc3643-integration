package bondpoc.chain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.math.BigInteger;
import java.util.List;
import org.web3j.protocol.core.methods.response.Log;

/**
 * A mined transaction. {@code contractAddress} is only set for deployments. {@code logs} are the events of the
 * receipt (kept so events can be read without fetching the receipt again; not shown in API responses).
 */
public record TxResult(String label, String hash, String contractAddress, BigInteger gasUsed, BigInteger blockNumber,
                       @JsonIgnore List<Log> logs) {}
