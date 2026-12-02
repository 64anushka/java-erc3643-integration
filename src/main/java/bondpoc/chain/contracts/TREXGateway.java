package bondpoc.chain.contracts;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Bool;
import org.web3j.abi.datatypes.DynamicArray;
import org.web3j.abi.datatypes.DynamicBytes;
import org.web3j.abi.datatypes.DynamicStruct;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.abi.datatypes.generated.Uint8;
import org.web3j.crypto.Hash;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.RemoteCall;
import org.web3j.protocol.core.RemoteFunctionCall;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.protocol.exceptions.TransactionException;
import org.web3j.tx.Contract;
import org.web3j.tx.TransactionManager;
import org.web3j.tx.gas.ContractEIP1559GasProvider;
import org.web3j.tx.gas.ContractGasProvider;
import org.web3j.utils.Numeric;

/**
 * T-REX TREXGateway. Written by hand in the style of the generated wrappers next to it, because web3j's code
 * generator (every version up to 6.1.0) crashes on {@code deployTREXSuite}: its {@link ClaimDetails} struct has a
 * {@code uint256[][]} field. Only the functions the backend uses are wrapped.
 */
public class TREXGateway extends Contract {
    public static final String FUNC_DEPLOYTREXSUITE = "deployTREXSuite";

    /**
     * Full signature of deployTREXSuite. Its selector is computed from this string instead of from the argument
     * types, because web3j cannot name the type of an empty {@code uint256[][]} (no claim details in this backend).
     */
    private static final String DEPLOY_TREX_SUITE_SIGNATURE = "deployTREXSuite("
            + "(address,string,string,uint8,address,address,address[],address[],address[],bytes[]),"
            + "(uint256[],address[],uint256[][]))";

    protected TREXGateway(String contractAddress, Web3j web3j, TransactionManager transactionManager,
                          ContractGasProvider gasProvider) {
        super("", contractAddress, web3j, transactionManager, gasProvider);
    }

    public static TREXGateway load(String contractAddress, Web3j web3j, TransactionManager transactionManager,
                                   ContractGasProvider gasProvider) {
        return new TREXGateway(contractAddress, web3j, transactionManager, gasProvider);
    }

    /** @param binary creation bytecode from the bundled artifact (artifacts/trex/TREXGateway.json) */
    public static RemoteCall<TREXGateway> deploy(Web3j web3j, TransactionManager transactionManager,
                                                 ContractGasProvider gasProvider, String binary,
                                                 String factory, Boolean publicDeploymentStatus) {
        String encodedConstructor = FunctionEncoder.encodeConstructor(
                List.<Type>of(new Address(160, factory), new Bool(publicDeploymentStatus)));
        return deployRemoteCall(TREXGateway.class, web3j, transactionManager, gasProvider, binary, encodedConstructor);
    }

    public RemoteFunctionCall<String> getFactory() {
        Function function = new Function("getFactory", List.of(), List.of(new TypeReference<Address>() {}));
        return executeRemoteCallSingleValueReturn(function, String.class);
    }

    public RemoteFunctionCall<Boolean> isDeployer(String deployer) {
        Function function = new Function("isDeployer", List.of(new Address(160, deployer)),
                List.of(new TypeReference<Bool>() {}));
        return executeRemoteCallSingleValueReturn(function, Boolean.class);
    }

    public RemoteFunctionCall<TransactionReceipt> addDeployer(String deployer) {
        Function function = new Function("addDeployer", List.of(new Address(160, deployer)), List.of());
        return executeRemoteCallTransaction(function);
    }

    /** Deploys a deal: token, identity registry (+ storage), compliance and the token's identity. */
    public RemoteCall<TransactionReceipt> deployTREXSuite(TokenDetails tokenDetails, ClaimDetails claimDetails) {
        String data = encodeDeployTREXSuite(tokenDetails, claimDetails);
        return new RemoteCall<>(() -> {
            // same gas handling as the generated wrappers (Contract.executeTransaction): EIP-1559 when the provider is
            TransactionReceipt receipt = gasProvider instanceof ContractEIP1559GasProvider eip1559 && eip1559.isEIP1559Enabled()
                    ? sendEIP1559(eip1559.getChainId(), getContractAddress(), data, BigInteger.ZERO,
                            eip1559.getGasLimit(FUNC_DEPLOYTREXSUITE), eip1559.getMaxPriorityFeePerGas(FUNC_DEPLOYTREXSUITE),
                            eip1559.getMaxFeePerGas(FUNC_DEPLOYTREXSUITE))
                    : send(getContractAddress(), data, BigInteger.ZERO,
                            gasProvider.getGasPrice(FUNC_DEPLOYTREXSUITE), gasProvider.getGasLimit(FUNC_DEPLOYTREXSUITE));
            if (!receipt.isStatusOK()) {
                throw new TransactionException("Transaction " + receipt.getTransactionHash()
                        + " has failed with status: " + receipt.getStatus(), receipt);
            }
            return receipt;
        });
    }

    /** Calldata of {@link #deployTREXSuite}, e.g. for a gas estimate. */
    public static String encodeDeployTREXSuite(TokenDetails tokenDetails, ClaimDetails claimDetails) {
        String selector = Numeric.toHexString(Hash.sha3(DEPLOY_TREX_SUITE_SIGNATURE.getBytes(StandardCharsets.UTF_8)))
                .substring(0, 10);
        return selector + FunctionEncoder.encodeConstructor(List.<Type>of(tokenDetails, claimDetails));
    }

    /** ITREXFactory.TokenDetails */
    public static class TokenDetails extends DynamicStruct {
        public TokenDetails(String owner, String name, String symbol, int decimals, String irs, String onchainId,
                            List<String> irAgents, List<String> tokenAgents, List<String> complianceModules,
                            List<byte[]> complianceSettings) {
            super(new Address(160, owner),
                    new Utf8String(name),
                    new Utf8String(symbol),
                    new Uint8(BigInteger.valueOf(decimals)),
                    new Address(160, irs),
                    new Address(160, onchainId),
                    addresses(irAgents),
                    addresses(tokenAgents),
                    addresses(complianceModules),
                    new DynamicArray<>(DynamicBytes.class, complianceSettings.stream().map(DynamicBytes::new).toList()));
        }
    }

    /** ITREXFactory.ClaimDetails: claim topics, trusted issuers and the topics each issuer may sign. */
    public static class ClaimDetails extends DynamicStruct {
        @SuppressWarnings({"rawtypes", "unchecked"})
        public ClaimDetails(List<BigInteger> claimTopics, List<String> issuers, List<List<BigInteger>> issuerClaims) {
            super(new DynamicArray<>(Uint256.class, claimTopics.stream().map(Uint256::new).toList()),
                    addresses(issuers),
                    new DynamicArray(DynamicArray.class, issuerClaims.stream()
                            .map(topics -> new DynamicArray<>(Uint256.class, topics.stream().map(Uint256::new).toList()))
                            .toList()));
        }

        /** No claim topics and no trusted issuers: a plain wallet whitelist. */
        public static ClaimDetails none() {
            return new ClaimDetails(List.of(), List.of(), List.of());
        }
    }

    private static DynamicArray<Address> addresses(List<String> addresses) {
        return new DynamicArray<>(Address.class, addresses.stream().map(a -> new Address(160, a)).toList());
    }
}
