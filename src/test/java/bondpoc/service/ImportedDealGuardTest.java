package bondpoc.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import bondpoc.api.ApiException;
import bondpoc.chain.CashTokens;
import bondpoc.chain.ChainAwareGasProvider;
import bondpoc.chain.ChainClient;
import bondpoc.chain.Contracts;
import bondpoc.chain.SignerProvider;
import bondpoc.dto.CashApprovalRequest;
import bondpoc.dto.SettlementRequest;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** A deal the reconciliation imported from the chain has no price per bond: nothing may be settled or approved for it. */
class ImportedDealGuardTest {
    private static final String BND = "0x1111111111111111111111111111111111111111";
    private static final String TOKEN = "0x2222222222222222222222222222222222222222";
    private static final String INVESTOR = "0x70997970c51812dc3a010c7d01b50e0d17dc79c8";

    private final StateStore stateStore = mock(StateStore.class);
    private final Contracts contracts = mock(Contracts.class);

    private DeploymentState importedDeal() {
        return new DeploymentState(BND, null, null, null, null, null, "0x4444444444444444444444444444444444444444",
                "0x3333333333333333333333333333333333333333", TOKEN, "0x5555555555555555555555555555555555555555", null,
                "Imported bond", "IMP", 5000, null, List.of(), List.of(), Instant.now());
    }

    @Test
    void aSettlementIsRefusedUntilThePriceIsSet() {
        when(stateStore.require(TOKEN)).thenReturn(importedDeal());
        SettlementService service = new SettlementService(contracts, mock(CashTokens.class), mock(SignerProvider.class), stateStore,
                mock(CashApprovalStore.class));

        assertThatThrownBy(() -> service.settle(new SettlementRequest(TOKEN, INVESTOR, 10L)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("has no price per bond yet")
                .hasMessageContaining("/api/reconciliation/deals/" + TOKEN + "/price")
                .satisfies(e -> assertThat(((ApiException) e).status()).isEqualTo(HttpStatus.CONFLICT));
        verifyNoInteractions(contracts);
    }

    @Test
    void aCashApprovalIsRefusedUntilThePriceIsSet() {
        when(stateStore.require(TOKEN)).thenReturn(importedDeal());
        CashApprovalStore approvals = mock(CashApprovalStore.class);
        ChainClient chainClient = mock(ChainClient.class);
        CashApprovalService service = new CashApprovalService(contracts, chainClient, mock(ChainAwareGasProvider.class),
                mock(CashTokens.class), stateStore, approvals);

        assertThatThrownBy(() -> service.buildApproval(new CashApprovalRequest(TOKEN, INVESTOR, 10L, null)))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("has no price per bond yet");
        verifyNoInteractions(contracts, chainClient, approvals);
    }
}
