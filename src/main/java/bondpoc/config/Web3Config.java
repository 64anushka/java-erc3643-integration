package bondpoc.config;

import bondpoc.chain.ChainAwareGasProvider;
import bondpoc.chain.ChainClient;
import bondpoc.chain.SignerProvider;
import bondpoc.chain.SignerTransactionManager;
import java.net.InetSocketAddress;
import java.net.Proxy;
import okhttp3.Credentials;
import okhttp3.OkHttpClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.http.HttpService;
import org.web3j.tx.TransactionManager;
import org.web3j.utils.Async;

/**
 * The web3j objects every contract wrapper needs ({@code Token.load(address, web3j, transactionManager, gasProvider)}),
 * created once as Spring beans.
 */
@Configuration
public class Web3Config {
    private static final Logger log = LoggerFactory.getLogger(Web3Config.class);

    /**
     * JSON-RPC transport, through an HTTP proxy when app.chain.proxy.host is set (RPC_PROXY_HOST / _PORT / _USERNAME /
     * _PASSWORD). If EVM_RPC_URL is missing the app still starts; ChainClient rejects every call.
     */
    @Bean
    public HttpService httpService(AppProperties props) {
        String url = props.chain().rpcUrl();
        if (url == null || url.isBlank()) {
            url = "http://rpc-url-not-configured";
        }
        AppProperties.Proxy proxy = props.chain().proxy();
        if (proxy == null || !proxy.enabled()) {
            return new HttpService(url);
        }
        return new HttpService(url, proxiedClient(proxy));
    }

    /** web3j's default OkHttp client, sending every request through the proxy (with basic auth if configured). */
    static OkHttpClient proxiedClient(AppProperties.Proxy proxy) {
        int port = proxy.port() != null ? proxy.port() : 3128;
        OkHttpClient.Builder client = HttpService.getOkHttpClientBuilder()
                .proxy(new Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(proxy.host().trim(), port)));
        if (proxy.hasCredentials()) {
            String credential = Credentials.basic(proxy.username(), proxy.password() == null ? "" : proxy.password());
            client.proxyAuthenticator((route, response) -> {
                if (response.request().header("Proxy-Authorization") != null) {
                    return null; // already tried these credentials: give up instead of looping
                }
                return response.request().newBuilder().header("Proxy-Authorization", credential).build();
            });
        }
        log.info("RPC requests go through the HTTP proxy {}:{}{}", proxy.host(), port,
                proxy.hasCredentials() ? " (with credentials)" : "");
        return client.build();
    }

    /** Event filters (e.g. the approval listener's) are polled every app.approval-listener.poll-interval-ms. */
    @Bean(destroyMethod = "shutdown")
    public Web3j web3j(HttpService httpService, ApprovalListenerProperties listener) {
        return Web3j.build(httpService, listener.pollIntervalMs(), Async.defaultExecutorService());
    }

    /**
     * Every transaction is sent by the Platform Admin / Registrar / B&D account, signed with AWS KMS or a private key
     * (see {@link SignerTransactionManager}). The signer is created on first use, so the app starts without AWS access.
     */
    @Bean
    public TransactionManager adminTransactionManager(ChainClient chainClient, Web3j web3j, SignerProvider signerProvider,
                                                      ChainAwareGasProvider gasProvider) {
        return new SignerTransactionManager(chainClient, web3j, signerProvider::admin, gasProvider);
    }

    /**
     * The one place where gas is decided: static gas on a local test chain (Hardhat 31337, Besu / Ganache 1337, ...),
     * dynamic gas on a public chain; chosen from the chain id on first use. See {@link ChainAwareGasProvider}.
     */
    @Bean
    public ChainAwareGasProvider gasProvider(ChainClient chainClient, AppProperties props) {
        return new ChainAwareGasProvider(chainClient, props.chain().gas());
    }
}
