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
import bondpoc.chain.ChainException;
import bondpoc.chain.Contracts;
import bondpoc.chain.SignerProvider;
import bondpoc.chain.TxOutcomeUnknownException;
import bondpoc.chain.TxSigner;
import bondpoc.chain.contracts.DVDTransferManager;
import bondpoc.chain.contracts.ERC20;
import bondpoc.chain.contracts.IdentityRegistry;
import bondpoc.chain.contracts.Token;
import bondpoc.dto.SettlementRequest;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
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
import org.web3j.crypto.Hash;
import org.web3j.crypto.Keys;
import org.web3j.protocol.core.RemoteFunctionCall;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.utils.Numeric;

/** The settlement checks everything before the first transaction: a failed check must send nothing. */
@ExtendWith(MockitoExtension.class)
class SettlementServiceTest {
    private static final String BND = "0x1111111111111111111111111111111111111111";
    private static final String TOKEN = "0x2222222222222222222222222222222222222222";
    private static final String DVD = "0x3333333333333333333333333333333333333333";
    private static final String CASH = "0x4444444444444444444444444444444444444444";
    private static final String REGISTRY = "0x5555555555555555555555555555555555555555";
    private static final String INVESTOR = Keys.toChecksumAddress("0x70997970c51812dc3a010c7d01b50e0d17dc79c8");
    private static final BigInteger PRICE = BigInteger.valueOf(99_900_000); // 99.9 EURd
    private static final long BONDS = 10;
    private static final String TRANSFER_ID = "0x" + "ab".repeat(32);

    @Mock private Contracts contracts;
    @Mock private SignerProvider signerProvider;
    @Mock private StateStore stateStore;
    @Mock private Token bondToken;
    @Mock private ERC20 cashToken;
    @Mock private IdentityRegistry registry;
    @Mock private DVDTransferManager dvd;
    @Mock private CashTokens cashTokens;
    @Mock private CashApprovalStore cashApprovals;
    @InjectMocks private SettlementService settlementService;

    @BeforeEach
    void setUp() {
        TxSigner bnd = mock(TxSigner.class);
        when(bnd.address()).thenReturn(BND);
        when(signerProvider.admin()).thenReturn(bnd);
        when(stateStore.require(TOKEN)).thenReturn(deal());
        when(contracts.<Token>load(any(), eq(TOKEN))).thenReturn(bondToken);
        when(contracts.<ERC20>load(any(), eq(CASH))).thenReturn(cashToken);
        when(contracts.<IdentityRegistry>load(any(), eq(REGISTRY))).thenReturn(registry);
        when(contracts.<DVDTransferManager>load(any(), eq(DVD))).thenReturn(dvd);
        when(cashTokens.get(CASH)).thenReturn(new CashToken(CASH, "EURd", 6));
    }

    @Test
    void rejectsAnInvestorThatIsNotWhitelisted() {
        returns(() -> registry.contains(INVESTOR), false);

        assertThatThrownBy(this::settle)
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("is not whitelisted")
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.BAD_REQUEST));
        verify(contracts, never()).send(any(), any());
        verify(contracts, never()).receipt(any(), any());
    }

    @Test
    void rejectsAnInvestorThatHasNotApprovedEnoughCash() {
        BigInteger cash = PRICE.multiply(BigInteger.valueOf(BONDS));
        returns(() -> registry.contains(INVESTOR), true);
        returns(() -> bondToken.balanceOf(BND), BigInteger.valueOf(BONDS));
        returns(() -> bondToken.allowance(BND, DVD), BigInteger.valueOf(BONDS));
        returns(() -> cashToken.balanceOf(INVESTOR), cash);
        returns(() -> cashToken.allowance(INVESTOR, DVD), cash.subtract(BigInteger.ONE));

        assertThatThrownBy(this::settle)
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("approved only 998.999999 EURd") // formatted with the token's decimals and symbol
                .hasMessageContaining("the investor must approve first");
        verify(contracts, never()).send(any(), any());
        verify(contracts, never()).receipt(any(), any());
    }

    @Test
    void rejectsAnApprovalThatIsLargerThanTheSettlement() {
        BigInteger cash = PRICE.multiply(BigInteger.valueOf(BONDS));
        returns(() -> registry.contains(INVESTOR), true);
        returns(() -> bondToken.balanceOf(BND), BigInteger.valueOf(BONDS));
        returns(() -> bondToken.allowance(BND, DVD), BigInteger.valueOf(BONDS));
        returns(() -> cashToken.balanceOf(INVESTOR), cash.multiply(BigInteger.TWO));
        returns(() -> cashToken.allowance(INVESTOR, DVD), cash.multiply(BigInteger.TWO)); // approved for 20 bonds, settling 10

        assertThatThrownBy(this::settle)
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("(20 bonds)")
                .hasMessageContaining("must match the settlement exactly")
                .hasMessageContaining("bonds = " + BONDS);
        verify(contracts, never()).send(any(), any());
        verify(contracts, never()).receipt(any(), any());
    }

    @Test
    void rejectsAnApprovalThatWasMadeForAnotherDeal() {
        BigInteger cash = readyWithExactAllowance();
        when(cashApprovals.find(INVESTOR)).thenReturn(java.util.Optional.of(
                new CashApprovalStore.Approval(INVESTOR, "0x9999999999999999999999999999999999999999", cash, Instant.now())));

        assertThatThrownBy(this::settle)
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("is for another deal")
                .hasMessageContaining("tokenAddress = " + TOKEN);
        verify(contracts, never()).send(any(), any());
        verify(contracts, never()).receipt(any(), any());
    }

    @Test
    void rejectsAnAllowanceThatNeverWentThroughTheCashApprovalApi() {
        readyWithExactAllowance();
        when(cashApprovals.find(INVESTOR)).thenReturn(java.util.Optional.empty());

        assertThatThrownBy(this::settle)
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("No cash approval for Bond")
                .hasMessageContaining("is on record");
        verify(contracts, never()).receipt(any(), any());
    }

    // ------------------------------------------------------------------ the swap fails

    @Test
    void aSwapThatIsNotConfirmedIsNotCancelledAndKeepsTheApproval() {
        readyToSwap();
        when(contracts.send(eq("dvd.takeDVDTransfer"), any())).thenThrow(new TxOutcomeUnknownException("0xabc",
                "dvd.takeDVDTransfer: Transaction 0xabc was not mined within 300s (it was sent and may still be mined)"));

        assertThatThrownBy(this::settle)
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("0xabc")
                .hasMessageContaining("was NOT cancelled")
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT));
        verify(contracts, never()).send(eq("dvd.cancelDVDTransfer"), any()); // it would race the swap
        verify(cashApprovals, never()).consume(any());
    }

    @Test
    void aRevertedSwapCancelsTheOffer() {
        readyToSwap();
        when(contracts.send(eq("dvd.takeDVDTransfer"), any())).thenThrow(new ChainException("dvd.takeDVDTransfer reverted"));

        assertThatThrownBy(this::settle)
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("nothing was exchanged and the offer " + TRANSFER_ID + " was cancelled")
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.BAD_GATEWAY));
        verify(contracts).send(eq("dvd.cancelDVDTransfer"), any());
        verify(cashApprovals, never()).consume(any());
    }

    @Test
    void aRevertedSwapWhoseCancelFailsDoesNotClaimTheOfferWasCancelled() {
        readyToSwap();
        when(contracts.send(eq("dvd.takeDVDTransfer"), any())).thenThrow(new ChainException("dvd.takeDVDTransfer reverted"));
        when(contracts.send(eq("dvd.cancelDVDTransfer"), any())).thenThrow(new ChainException("node unreachable"));

        assertThatThrownBy(this::settle)
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("cancelling the offer " + TRANSFER_ID + " failed, so it may still be open")
                .hasMessageContaining("node unreachable")
                .hasMessageNotContaining("was cancelled");
    }

    /** Every check passes and the offer is made (step 11); the swap (step 12) is up to the test. */
    private void readyToSwap() {
        BigInteger cash = readyWithExactAllowance();
        when(cashApprovals.find(INVESTOR)).thenReturn(java.util.Optional.of(
                new CashApprovalStore.Approval(INVESTOR, TOKEN.toLowerCase(), cash, Instant.now())));
        when(contracts.receipt(eq("dvd.initiateDVDTransfer"), any())).thenReturn(initiatedReceipt());
    }

    /** The receipt of initiateDVDTransfer, with its DVDTransferInitiated event (the transfer id is topic 1). */
    private static TransactionReceipt initiatedReceipt() {
        String topic = Numeric.toHexString(Hash.sha3(
                "DVDTransferInitiated(bytes32,address,address,uint256,address,address,uint256)".getBytes(StandardCharsets.UTF_8)));
        String zero = "0".repeat(64);
        Log event = new Log(false, "0x0", "0x0", "0xa1", "0xb1", "0x1", DVD, "0x" + zero.repeat(4), null,
                List.of(topic, TRANSFER_ID, "0x" + zero, "0x" + zero));
        TransactionReceipt receipt = new TransactionReceipt();
        receipt.setTransactionHash("0xa1");
        receipt.setBlockNumber("0x1");
        receipt.setGasUsed("0x1");
        receipt.setLogs(List.of(event));
        return receipt;
    }

    /** Every check up to the cash allowance passes, and the on-chain allowance is exactly the settlement's cash. */
    private BigInteger readyWithExactAllowance() {
        BigInteger cash = PRICE.multiply(BigInteger.valueOf(BONDS));
        returns(() -> registry.contains(INVESTOR), true);
        returns(() -> bondToken.balanceOf(BND), BigInteger.valueOf(BONDS));
        returns(() -> bondToken.allowance(BND, DVD), BigInteger.valueOf(BONDS));
        returns(() -> cashToken.balanceOf(INVESTOR), cash);
        returns(() -> cashToken.allowance(INVESTOR, DVD), cash);
        return cash;
    }

    private void settle() {
        settlementService.settle(new SettlementRequest(TOKEN, INVESTOR.toLowerCase(), BONDS));
    }

    /**
     * Stubs a wrapper read, e.g. {@code returns(() -> token.balanceOf(x), 10)}: the (mocked) wrapper method returns a call
     * object, and {@code contracts.call(thatCall)} returns {@code value}.
     */
    @SuppressWarnings("unchecked")
    private <T> void returns(Supplier<RemoteFunctionCall<T>> wrapperMethod, T value) {
        RemoteFunctionCall<T> read = mock(RemoteFunctionCall.class);
        when(wrapperMethod.get()).thenReturn(read);
        when(contracts.call(read)).thenReturn(value);
    }

    private static DeploymentState deal() {
        return new DeploymentState(BND, null, null, null, null, null, CASH, DVD, TOKEN, REGISTRY, null, "Bond", "BND",
                5000, PRICE, List.of(BND, INVESTOR), List.of(INVESTOR), Instant.now());
    }
}
