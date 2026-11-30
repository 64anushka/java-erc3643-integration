package bondpoc.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import bondpoc.chain.Contracts;
import bondpoc.chain.SignerProvider;
import bondpoc.chain.TxResult;
import bondpoc.chain.TxSigner;
import bondpoc.chain.contracts.Token;
import bondpoc.dto.MintRequest;
import bondpoc.dto.OperationResult;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.web3j.protocol.core.RemoteFunctionCall;
import org.web3j.protocol.core.methods.response.TransactionReceipt;

@ExtendWith(MockitoExtension.class)
class BondServiceTest {
    private static final String BND = "0x1111111111111111111111111111111111111111";
    private static final String TOKEN = "0x2222222222222222222222222222222222222222";
    private static final String DVD = "0x3333333333333333333333333333333333333333";
    private static final BigInteger AMOUNT = BigInteger.valueOf(100);

    @Mock private Contracts contracts;
    @Mock private SignerProvider signerProvider;
    @Mock private StateStore stateStore;
    @Mock private Token token;
    @InjectMocks private BondService bondService;

    private RemoteFunctionCall<TransactionReceipt> mintCall;
    private RemoteFunctionCall<Boolean> pausedCall;
    private RemoteFunctionCall<TransactionReceipt> approveCall;

    @BeforeEach
    void setUp() {
        TxSigner bnd = mock(TxSigner.class);
        when(bnd.address()).thenReturn(BND);
        when(signerProvider.admin()).thenReturn(bnd);
        when(stateStore.require(TOKEN)).thenReturn(deal());
        when(contracts.<Token>load(any(), eq(TOKEN))).thenReturn(token);

        mintCall = call();
        when(token.mint(BND, AMOUNT)).thenReturn(mintCall);
        when(contracts.send(anyString(), eq(mintCall))).thenReturn(tx("mint"));

        pausedCall = call();
        when(token.paused()).thenReturn(pausedCall);

        RemoteFunctionCall<BigInteger> balanceCall = call();
        when(token.balanceOf(BND)).thenReturn(balanceCall);
        when(contracts.call(balanceCall)).thenReturn(AMOUNT);

        approveCall = call();
        when(token.approve(DVD, AMOUNT)).thenReturn(approveCall);
        when(contracts.send(anyString(), eq(approveCall))).thenReturn(tx("approve"));
    }

    @Test
    void mintsAndApprovesTheDvdManagerWithoutUnpausingAnUnpausedToken() {
        when(contracts.call(pausedCall)).thenReturn(false);

        OperationResult result = bondService.mintToBnd(new MintRequest(TOKEN, AMOUNT.longValue()));

        verify(contracts).send(anyString(), eq(mintCall));
        verify(contracts).send(anyString(), eq(approveCall));
        verify(contracts, never()).send(eq("token.unpause"), any());
        assertThat(result.steps()).extracting(s -> s.status).containsOnly("DONE");
        assertThat(result.details()).containsEntry("dvdAllowance", AMOUNT);
    }

    @Test
    void unpausesAPausedToken() {
        when(contracts.call(pausedCall)).thenReturn(true);
        RemoteFunctionCall<TransactionReceipt> unpauseCall = call();
        when(token.unpause()).thenReturn(unpauseCall);
        when(contracts.send("token.unpause", unpauseCall)).thenReturn(tx("token.unpause"));

        OperationResult result = bondService.mintToBnd(new MintRequest(TOKEN, AMOUNT.longValue()));

        verify(contracts).send("token.unpause", unpauseCall);
        assertThat(result.steps().get(1).transactions).extracting(TxResult::label).containsExactly("token.unpause");
    }

    @SuppressWarnings("unchecked")
    private static <T> RemoteFunctionCall<T> call() {
        return mock(RemoteFunctionCall.class);
    }

    private static TxResult tx(String label) {
        return new TxResult(label, "0xabc", null, BigInteger.ONE, BigInteger.TEN);
    }

    private static DeploymentState deal() {
        return new DeploymentState(BND, null, null, null, null, null, null, DVD, TOKEN, null, null, "Bond", "BND",
                5000, BigInteger.ONE, List.of(BND), List.of(), Instant.now());
    }
}
