package bondpoc.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import bondpoc.chain.FakeEthNode;
import java.net.URI;
import okhttp3.Credentials;
import org.junit.jupiter.api.Test;
import org.web3j.protocol.Web3j;

/** The RPC connection goes through the configured HTTP proxy (app.chain.proxy). */
class Web3ConfigTest {
    /** Not resolvable: the request can only succeed if it really goes through the proxy. */
    private static final String RPC_URL = "http://rpc.example.invalid:8545";

    @Test
    void rpcRequestsGoThroughTheProxy() throws Exception {
        try (FakeEthNode proxy = new FakeEthNode()) {
            proxy.chainId = 31337;
            Web3j web3j = web3j(new AppProperties.Proxy("127.0.0.1", port(proxy), null, null));

            assertThat(web3j.ethChainId().send().getChainId()).isEqualTo(31337);
            assertThat(proxy.requestTargets).allMatch(target -> target.startsWith(RPC_URL));
            web3j.shutdown();
        }
    }

    @Test
    void proxyCredentialsAreSentWhenTheProxyAsksForThem() throws Exception {
        try (FakeEthNode proxy = new FakeEthNode()) {
            proxy.requiredProxyAuthorization = Credentials.basic("alice", "s3cret");
            Web3j web3j = web3j(new AppProperties.Proxy("127.0.0.1", port(proxy), "alice", "s3cret"));

            assertThat(web3j.ethChainId().send().getChainId()).isEqualTo(FakeEthNode.PUBLIC_CHAIN_ID);
            assertThat(proxy.requestTargets).hasSize(2); // 407, then the retry with credentials
            web3j.shutdown();
        }
    }

    @Test
    void wrongProxyCredentialsFailInsteadOfLooping() throws Exception {
        try (FakeEthNode proxy = new FakeEthNode()) {
            proxy.requiredProxyAuthorization = Credentials.basic("alice", "s3cret");
            Web3j web3j = web3j(new AppProperties.Proxy("127.0.0.1", port(proxy), "alice", "wrong"));

            assertThatThrownBy(() -> web3j.ethChainId().send()).hasMessageContaining("407");
            assertThat(proxy.requestTargets).hasSize(2);
            web3j.shutdown();
        }
    }

    @Test
    void noProxyHostMeansADirectConnection() throws Exception {
        try (FakeEthNode node = new FakeEthNode()) {
            AppProperties props = props(node.url(), new AppProperties.Proxy("", 3128, null, null));
            Web3j web3j = Web3j.build(new Web3Config().httpService(props));

            assertThat(web3j.ethChainId().send().getChainId()).isEqualTo(FakeEthNode.PUBLIC_CHAIN_ID);
            assertThat(node.requestTargets).allMatch(target -> target.equals("/"));
            web3j.shutdown();
        }
    }

    private static Web3j web3j(AppProperties.Proxy proxy) {
        return Web3j.build(new Web3Config().httpService(props(RPC_URL, proxy)));
    }

    private static AppProperties props(String rpcUrl, AppProperties.Proxy proxy) {
        return new AppProperties(new AppProperties.Chain(rpcUrl, 10, proxy, null), null, null, null, null);
    }

    private static int port(FakeEthNode node) {
        return URI.create(node.url()).getPort();
    }
}
