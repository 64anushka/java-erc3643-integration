package bondpoc.chain.contracts;

import java.util.List;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Function;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.RemoteFunctionCall;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.tx.Contract;
import org.web3j.tx.TransactionManager;
import org.web3j.tx.gas.ContractGasProvider;

/** OpenZeppelin Ownable: lets the backend read or move the owner of any of the platform contracts. */
public class Ownable extends Contract {

    protected Ownable(String contractAddress, Web3j web3j, TransactionManager transactionManager,
                      ContractGasProvider gasProvider) {
        super("", contractAddress, web3j, transactionManager, gasProvider);
    }

    public static Ownable load(String contractAddress, Web3j web3j, TransactionManager transactionManager,
                               ContractGasProvider gasProvider) {
        return new Ownable(contractAddress, web3j, transactionManager, gasProvider);
    }

    public RemoteFunctionCall<String> owner() {
        Function function = new Function("owner", List.of(), List.of(new TypeReference<Address>() {}));
        return executeRemoteCallSingleValueReturn(function, String.class);
    }

    public RemoteFunctionCall<TransactionReceipt> transferOwnership(String newOwner) {
        Function function = new Function("transferOwnership", List.of(new Address(160, newOwner)), List.of());
        return executeRemoteCallTransaction(function);
    }
}
