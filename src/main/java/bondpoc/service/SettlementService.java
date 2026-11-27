package bondpoc.service;

import static bondpoc.model.Amounts.formatEurd;

import bondpoc.api.ApiException;
import bondpoc.chain.ContractClient;
import bondpoc.chain.ContractClient.DvdTransferInitiation;
import bondpoc.chain.SignerProvider;
import bondpoc.chain.TxSigner;
import bondpoc.dto.OperationResult;
import bondpoc.dto.SettlementRequest;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Settlement of bonds against EURd with one investor (delivery versus payment), done completely by B&D:
 * <ol>
 *   <li>Step 11 - B&D offers the bonds with initiateDVDTransfer.</li>
 *   <li>Step 12 - B&D executes takeDVDTransfer (allowed because B&D is the token agent): the bonds go to the
 *       investor and the EURd to B&D in ONE transaction - either both move or nothing moves.</li>
 * </ol>
 * The investor sends no transaction here. Its only action is the EURd approval it signed earlier in its own wallet
 * (POST /api/settlements/cash-approval). The backend never approves anything; it only checks the approvals exist.
 */
@Service
public class SettlementService {
    private static final Logger log = LoggerFactory.getLogger(SettlementService.class);

    private final ContractClient contractClient;
    private final SignerProvider signerProvider;
    private final StateStore stateStore;

    public SettlementService(ContractClient contractClient, SignerProvider signerProvider, StateStore stateStore) {
        this.contractClient = contractClient;
        this.signerProvider = signerProvider;
        this.stateStore = stateStore;
    }

    public OperationResult settle(SettlementRequest request) {
        DeploymentState deal = stateStore.require(request.tokenAddress());
        TxSigner bndSigner = signerProvider.admin();
        String bndAddress = bndSigner.address();
        String investor = ContractClient.toChecksumAddress(request.investorAddress());
        BigInteger bonds = BigInteger.valueOf(request.bonds());
        BigInteger cashAmountRaw = deal.pricePerBondRaw().multiply(bonds);

        checkReadyToSettle(deal, bndAddress, investor, bonds, cashAmountRaw);

        StepRecorder steps = new StepRecorder();

        // Step 11: B&D offers the bonds
        String transferId = steps.run("Step 11: B&D initiates the DVD transfer", () -> {
            DvdTransferInitiation initiation = contractClient.initiateDvdTransfer(bndSigner, deal.dvd(),
                    deal.token(), bonds, investor, deal.cashToken(), cashAmountRaw);
            steps.tx(initiation.transaction());
            return initiation.transferId();
        });

        // Step 12: B&D executes the swap (bonds -> investor, EURd -> B&D, atomically)
        try {
            steps.run("Step 12: B&D executes takeDVDTransfer (atomic bonds <-> EURd swap)", () -> {
                steps.tx(contractClient.takeDvdTransfer(bndSigner, deal.dvd(), transferId));
                return null;
            });
        } catch (RuntimeException swapFailed) {
            cancelOffer(bndSigner, deal, transferId);
            throw new ApiException(HttpStatus.BAD_GATEWAY, "The swap failed, nothing was exchanged and the offer "
                    + transferId + " was cancelled: " + swapFailed.getMessage());
        }

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("transferId", transferId);
        details.put("investor", investor);
        details.put("bonds", bonds);
        details.put("cashAmountEurd", formatEurd(cashAmountRaw));
        details.put("investorBondBalance", contractClient.balanceOf(deal.token(), investor));
        details.put("investorCashBalanceEurd", formatEurd(contractClient.balanceOf(deal.cashToken(), investor)));
        details.put("bndBondBalance", contractClient.balanceOf(deal.token(), bndAddress));
        details.put("bndCashBalanceEurd", formatEurd(contractClient.balanceOf(deal.cashToken(), bndAddress)));
        return new OperationResult("Settled: " + bonds + " bonds sent to " + investor + " for "
                + formatEurd(cashAmountRaw) + " EURd", details, steps.steps);
    }

    // ================================================================== helpers

    /** Everything the swap needs, checked before the first transaction is sent. */
    private void checkReadyToSettle(DeploymentState deal, String bndAddress, String investor, BigInteger bonds,
                                    BigInteger cashAmountRaw) {
        if (!contractClient.isWhitelisted(deal.identityRegistry(), investor)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, investor + " is not whitelisted in the identity registry of this deal");
        }
        BigInteger bndBonds = contractClient.balanceOf(deal.token(), bndAddress);
        if (bndBonds.compareTo(bonds) < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "B&D holds " + bndBonds + " bonds but " + bonds
                    + " are needed - call POST /api/bonds/mint first");
        }
        BigInteger bndBondAllowance = contractClient.allowance(deal.token(), bndAddress, deal.dvd());
        if (bndBondAllowance.compareTo(bonds) < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "B&D has approved only " + bndBondAllowance
                    + " bonds to the DVD manager but " + bonds + " are needed - POST /api/bonds/mint approves the "
                    + "DVD manager for all of B&D's bonds");
        }
        BigInteger investorCash = contractClient.balanceOf(deal.cashToken(), investor);
        if (investorCash.compareTo(cashAmountRaw) < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Investor holds " + formatEurd(investorCash) + " EURd but "
                    + formatEurd(cashAmountRaw) + " EURd are needed");
        }
        BigInteger investorCashAllowance = contractClient.allowance(deal.cashToken(), investor, deal.dvd());
        if (investorCashAllowance.compareTo(cashAmountRaw) < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Investor " + investor + " has approved only "
                    + formatEurd(investorCashAllowance) + " EURd to the DVD manager but " + formatEurd(cashAmountRaw)
                    + " EURd are needed - the investor must approve first (POST /api/settlements/cash-approval with bonds = "
                    + bonds + ")");
        }
    }

    /** Best effort: if the swap failed, do not leave an open offer behind. */
    private void cancelOffer(TxSigner bndSigner, DeploymentState deal, String transferId) {
        try {
            contractClient.cancelDvdTransfer(bndSigner, deal.dvd(), transferId);
        } catch (RuntimeException cancelFailed) {
            log.warn("Could not cancel DVD transfer {}: {}", transferId, cancelFailed.getMessage());
        }
    }
}
