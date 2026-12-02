package bondpoc.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import bondpoc.api.ApiException;
import bondpoc.chain.CashToken;
import bondpoc.chain.CashTokens;
import bondpoc.chain.ChainAwareGasProvider;
import bondpoc.chain.ChainClient;
import bondpoc.chain.Contracts;
import bondpoc.chain.contracts.IdentityRegistry;
import bondpoc.chain.contracts.MockCashToken;
import bondpoc.chain.contracts.Token;
import bondpoc.dto.CashApprovalRequest;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.web3j.crypto.Keys;
import org.web3j.protocol.core.RemoteFunctionCall;

/** The cash approval is refused before anything is built when B&D does not hold the bonds the investor wants to buy. */
@ExtendWith(MockitoExtension.class)
class CashApprovalServiceTest {
    private static final String BND = "0x1111111111111111111111111111111111111111";
    private static final String TOKEN = "0x2222222222222222222222222222222222222222";
    private static final String DVD = "0x3333333333333333333333333333333333333333";
    private static final String CASH = "0x4444444444444444444444444444444444444444";
    private static final String REGISTRY = "0x5555555555555555555555555555555555555555";
    private static final String INVESTOR = Keys.toChecksumAddress("0x70997970c51812dc3a010c7d01b50e0d17dc79c8");

    @Mock private Contracts contracts;
    @Mock private ChainClient chainClient;
    @Mock private ChainAwareGasProvider gasProvider;
    @Mock private CashTokens cashTokens;
    @Mock private StateStore stateStore;
    @Mock private CashApprovalStore cashApprovals;
    @Mock private Token bondToken;
    @Mock private MockCashToken cashToken;
    @Mock private IdentityRegistry registry;
    @InjectMocks private CashApprovalService service;

    @BeforeEach
    void setUp() {
        when(stateStore.require(TOKEN)).thenReturn(new DeploymentState(BND, null, null, null, null, null, CASH, DVD, TOKEN,
                REGISTRY, null, "Bond", "BND", 5000, BigInteger.valueOf(99_900_000), List.of(BND, INVESTOR), List.of(INVESTOR),
                Instant.now()));
        when(cashTokens.get(CASH)).thenReturn(new CashToken(CASH, "EURd", 6));
        when(contracts.<Token>load(any(), eq(TOKEN))).thenReturn(bondToken);
    }

    @Test
    void refusesToApproveCashForMoreBondsThanB_AndDHolds() {
        returns(() -> bondToken.balanceOf(BND), BigInteger.valueOf(5000));

        assertThatThrownBy(() -> service.buildApproval(new CashApprovalRequest(TOKEN, INVESTOR, 6000L, null)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("Cannot approve cash for 6000 bonds")
                .hasMessageContaining("holds only 5000")
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.BAD_REQUEST));
        verify(chainClient, never()).buildUnsignedTransaction(any(), any(), any(), any(), any());
    }

    @Test
    void tellsToMintFirstWhenNothingWasMinted() {
        returns(() -> bondToken.balanceOf(BND), BigInteger.ZERO);

        assertThatThrownBy(() -> service.buildApproval(new CashApprovalRequest(TOKEN, INVESTOR, 1L, null)))
                .isInstanceOf(ApiException.class).hasMessageContaining("mint them first");
    }

    @Test
    void anAmountThatIsWithinWhatB_AndDHoldsGoesOn() {
        returns(() -> bondToken.balanceOf(BND), BigInteger.valueOf(5000));
        when(contracts.<MockCashToken>load(any(), eq(CASH))).thenReturn(cashToken);
        when(contracts.<IdentityRegistry>load(any(), eq(REGISTRY))).thenReturn(registry);
        returns(() -> registry.contains(INVESTOR), false); // stops at the next check, i.e. the bonds check passed

        assertThatThrownBy(() -> service.buildApproval(new CashApprovalRequest(TOKEN, INVESTOR, 5000L, null)))
                .isInstanceOf(ApiException.class).hasMessageContaining("is not whitelisted");
    }

    @SuppressWarnings("unchecked")
    private <T> void returns(Supplier<RemoteFunctionCall<T>> wrapperMethod, T value) {
        RemoteFunctionCall<T> read = mock(RemoteFunctionCall.class);
        when(wrapperMethod.get()).thenReturn(read);
        when(contracts.call(read)).thenReturn(value);
    }
}
