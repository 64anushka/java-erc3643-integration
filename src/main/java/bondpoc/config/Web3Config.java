package bondpoc.config;

import bondpoc.chain.ChainClient;
import bondpoc.chain.SignerProvider;
import bondpoc.chain.SignerTransactionManager;
import java.math.BigInteger;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.http.HttpService;
import org.web3j.tx.TransactionManager;
import org.web3j.tx.gas.ContractGasProvider;
import org.web3j.tx.gas.StaticGasProvider;

/**
 * The web3j objects every contract wrapper needs ({@code Token.load(address, web3j, transactionManager, gasProvider)}),
 * created once as Spring beans.
 */
@Configuration
public class Web3Config {

    /** JSON-RPC transport. If SEPOLIA_RPC_URL is missing the app still starts; ChainClient rejects every call. */
    @Bean
    public HttpService httpService(AppProperties props) {
        String url = props.chain().rpcUrl();
        return new HttpService(url == null || url.isBlank() ? "http://rpc-url-not-configured" : url);
    }

    @Bean(destroyMethod = "shutdown")
    public Web3j web3j(HttpService httpService) {
        return Web3j.build(httpService);
    }

    /**
     * Every transaction is sent by the Platform Admin / Registrar / B&D account, signed with AWS KMS or a private key
     * (see {@link SignerTransactionManager}). The signer is created on first use, so the app starts without AWS access.
     */
    @Bean
    public TransactionManager adminTransactionManager(ChainClient chainClient, Web3j web3j, SignerProvider signerProvider) {
        return new SignerTransactionManager(chainClient, web3j, signerProvider::admin);
    }

    /**
     * The wrappers require a gas provider, but its values are never used: {@link SignerTransactionManager} estimates
     * gas (+25%) and reads EIP-1559 fees from the node for every transaction.
     */
    @Bean
    public ContractGasProvider gasProvider() {
        return new StaticGasProvider(BigInteger.ZERO, BigInteger.ZERO);
    }
}
