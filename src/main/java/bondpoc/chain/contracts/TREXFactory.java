package bondpoc.chain.contracts;

import java.util.List;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.RemoteCall;
import org.web3j.protocol.core.RemoteFunctionCall;
import org.web3j.tx.Contract;
import org.web3j.tx.TransactionManager;
import org.web3j.tx.gas.ContractGasProvider;

/**
 * T-REX TREXFactory. Written by hand like {@link TREXGateway}: its ABI has the same deployTREXSuite structs that
 * web3j's code generator cannot handle. Only the functions the backend uses are wrapped (ownership: {@link Ownable}).
 */
public class TREXFactory extends Contract {

    protected TREXFactory(String contractAddress, Web3j web3j, TransactionManager transactionManager,
                          ContractGasProvider gasProvider) {
        super("", contractAddress, web3j, transactionManager, gasProvider);
    }

    public static TREXFactory load(String contractAddress, Web3j web3j, TransactionManager transactionManager,
                                   ContractGasProvider gasProvider) {
        return new TREXFactory(contractAddress, web3j, transactionManager, gasProvider);
    }

    /** @param binary creation bytecode from the bundled artifact (artifacts/trex/TREXFactory.json) */
    public static RemoteCall<TREXFactory> deploy(Web3j web3j, TransactionManager transactionManager,
                                                 ContractGasProvider gasProvider, String binary,
                                                 String implementationAuthority, String idFactory) {
        String encodedConstructor = FunctionEncoder.encodeConstructor(
                List.<Type>of(new Address(160, implementationAuthority), new Address(160, idFactory)));
        return deployRemoteCall(TREXFactory.class, web3j, transactionManager, gasProvider, binary, encodedConstructor);
    }

    /** The token deployed with this salt, or the zero address. */
    public RemoteFunctionCall<String> getToken(String salt) {
        Function function = new Function("getToken", List.of(new Utf8String(salt)),
                List.of(new TypeReference<Address>() {}));
        return executeRemoteCallSingleValueReturn(function, String.class);
    }

    public RemoteFunctionCall<String> getImplementationAuthority() {
        Function function = new Function("getImplementationAuthority", List.of(),
                List.of(new TypeReference<Address>() {}));
        return executeRemoteCallSingleValueReturn(function, String.class);
    }

    public RemoteFunctionCall<String> getIdFactory() {
        Function function = new Function("getIdFactory", List.of(), List.of(new TypeReference<Address>() {}));
        return executeRemoteCallSingleValueReturn(function, String.class);
    }
}
