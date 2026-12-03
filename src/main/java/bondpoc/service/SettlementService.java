package bondpoc.service;

import bondpoc.api.ApiException;
import bondpoc.api.ExceptionMessages;
import bondpoc.chain.CashToken;
import bondpoc.chain.CashTokens;
import bondpoc.chain.ChainException;
import bondpoc.chain.Contracts;
import bondpoc.chain.SignerProvider;
import bondpoc.chain.TxOutcomeUnknownException;
import bondpoc.chain.contracts.DVDTransferManager;
import bondpoc.chain.contracts.ERC20;
import bondpoc.chain.contracts.IdentityRegistry;
import bondpoc.chain.contracts.Token;
import bondpoc.dto.OperationResult;
import bondpoc.dto.SettlementRequest;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.web3j.crypto.Keys;
import org.web3j.protocol.core.methods.response.TransactionReceipt;
import org.web3j.utils.Numeric;

/**
 * Settlement of bonds against the cash token (stablecoin) with one investor (delivery versus payment), done completely by B&D:
 * <ol>
 *   <li>Step 11 - B&D offers the bonds with initiateDVDTransfer.</li>
 *   <li>Step 12 - B&D executes takeDVDTransfer (allowed because B&D is the token agent): the bonds go to the
 *       investor and the cash to B&D in ONE transaction - either both move or nothing moves.</li>
 * </ol>
 * The investor sends no transaction here. Its only action is the cash approval it signed earlier in its own wallet
 * (POST /api/settlements/cash-approval). The backend never approves anything; it only checks the approvals exist.
 */
@Service
public class SettlementService {
    private static final Logger log = LoggerFactory.getLogger(SettlementService.class);

    private final Contracts contracts;
    private final CashTokens cashTokens;
    private final SignerProvider signerProvider;
    private final StateStore stateStore;
    private final CashApprovalStore cashApprovals;

    public SettlementService(Contracts contracts, CashTokens cashTokens, SignerProvider signerProvider, StateStore stateStore,
                             CashApprovalStore cashApprovals) {
        this.contracts = contracts;
        this.cashTokens = cashTokens;
        this.signerProvider = signerProvider;
        this.stateStore = stateStore;
        this.cashApprovals = cashApprovals;
    }

    public OperationResult settle(SettlementRequest request) {
        DeploymentState deal = stateStore.require(request.tokenAddress());
        CashApprovalService.requirePrice(deal);
        String bndAddress = signerProvider.admin().address();
        String investor = Keys.toChecksumAddress(request.investorAddress());
        BigInteger bonds = BigInteger.valueOf(request.bonds());
        BigInteger cashAmountRaw = deal.pricePerBondRaw().multiply(bonds);
        Token bondToken = contracts.load(Token::load, deal.token());
        ERC20 cashToken = contracts.load(ERC20::load, deal.cashToken());
        CashToken cash = cashTokens.get(deal.cashToken()); // symbol and decimals, read from the contract
        DVDTransferManager dvd = contracts.load(DVDTransferManager::load, deal.dvd());

        checkReadyToSettle(deal, bondToken, cashToken, cash, bndAddress, investor, bonds, cashAmountRaw);

        StepRecorder steps = new StepRecorder();

        // Step 11: B&D offers the bonds; the transfer id is read from the DVDTransferInitiated event
        String transferId = steps.run("Step 11: B&D initiates the DVD transfer", () -> {
            String label = "dvd.initiateDVDTransfer";
            TransactionReceipt receipt = contracts.receipt(label,
                    dvd.initiateDVDTransfer(deal.token(), bonds, investor, deal.cashToken(), cashAmountRaw));
            steps.tx(Contracts.mined(label, receipt));
            var initiated = DVDTransferManager.getDVDTransferInitiatedEvents(receipt);
            if (initiated.isEmpty()) {
                throw new ChainException("DVDTransferInitiated event not found in tx " + receipt.getTransactionHash());
            }
            return Numeric.toHexString(initiated.get(0).transferID);
        });
        byte[] transferIdBytes = Numeric.hexStringToByteArray(transferId);

        // Step 12: B&D executes the swap (bonds -> investor, cash -> B&D, atomically)
        try {
            steps.run("Step 12: B&D executes takeDVDTransfer (atomic bonds <-> cash swap)",
                    () -> steps.tx(contracts.send("dvd.takeDVDTransfer", dvd.takeDVDTransfer(transferIdBytes))));
        } catch (TxOutcomeUnknownException swapPending) {
            // Sent, but not known to be mined: it may still swap. A cancel now would race it (and reuse its nonce), so
            // nothing is cancelled and the approval stays on record until the outcome is known.
            log.error("Swap of offer {} not confirmed (tx {}): {}", transferId, swapPending.hash(), swapPending.getMessage());
            throw new ApiException(HttpStatus.GATEWAY_TIMEOUT, "The swap transaction " + swapPending.hash() + " was sent but "
                    + "is not confirmed yet, so it is unknown whether the bonds and the cash were exchanged. The offer "
                    + transferId + " was NOT cancelled. Check the transaction before settling again: if it was mined, the "
                    + "settlement is done; if it was dropped, the offer is still open. Cause: "
                    + ExceptionMessages.causeOrSelfMessage(swapPending));
        } catch (RuntimeException swapFailed) {
            // Reverted, or refused before it was sent: either way nothing moved (the swap is atomic).
            String errorMessage = ExceptionMessages.causeOrSelfMessage(swapFailed);
            Optional<String> cancelError = cancelOffer(dvd, transferId, transferIdBytes);
            if (cancelError.isPresent()) {
                log.error("Swap failed and offer {} could not be cancelled: {}", transferId, swapFailed.getMessage());
                throw new ApiException(HttpStatus.BAD_GATEWAY, "The swap failed and nothing was exchanged, but cancelling the "
                        + "offer " + transferId + " failed, so it may still be open (" + cancelError.get() + "). Swap error: "
                        + errorMessage);
            }
            log.error("Swap failed, offer {} cancelled: {}", transferId, swapFailed.getMessage());
            throw new ApiException(HttpStatus.BAD_GATEWAY, "The swap failed, nothing was exchanged and the offer "
                    + transferId + " was cancelled: " + errorMessage);
        }

        cashApprovals.consume(investor); // the approval is used up: the DVD manager pulled exactly that cash

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("transferId", transferId);
        details.put("investor", investor);
        details.put("bonds", bonds);
        details.put("cashSymbol", cash.symbol());
        details.put("cashAmount", cash.format(cashAmountRaw));
        details.put("investorBondBalance", contracts.call(bondToken.balanceOf(investor)));
        details.put("investorCashBalance", cash.format(contracts.call(cashToken.balanceOf(investor))));
        details.put("bndBondBalance", contracts.call(bondToken.balanceOf(bndAddress)));
        details.put("bndCashBalance", cash.format(contracts.call(cashToken.balanceOf(bndAddress))));
        return new OperationResult("Settled: " + bonds + " bonds sent to " + investor + " for "
                + cash.formatWithSymbol(cashAmountRaw), details, steps.steps);
    }

    // ================================================================== helpers

    /** Everything the swap needs, checked before the first transaction is sent. */
    private void checkReadyToSettle(DeploymentState deal, Token bondToken, ERC20 cashToken, CashToken cash,
                                    String bndAddress,
                                    String investor, BigInteger bonds, BigInteger cashAmountRaw) {
        if (!contracts.call(contracts.load(IdentityRegistry::load, deal.identityRegistry()).contains(investor))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, investor + " is not whitelisted in the identity registry of this deal");
        }
        BigInteger bndBonds = contracts.call(bondToken.balanceOf(bndAddress));
        if (bndBonds.compareTo(bonds) < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "B&D holds " + bndBonds + " bonds but " + bonds
                    + " are needed - call POST /api/bonds/mint first");
        }
        BigInteger bndBondAllowance = contracts.call(bondToken.allowance(bndAddress, deal.dvd()));
        if (bndBondAllowance.compareTo(bonds) < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "B&D has approved only " + bndBondAllowance
                    + " bonds to the DVD manager but " + bonds + " are needed - POST /api/bonds/mint approves the "
                    + "DVD manager for all of B&D's bonds");
        }
        BigInteger investorCash = contracts.call(cashToken.balanceOf(investor));
        if (investorCash.compareTo(cashAmountRaw) < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Investor holds " + cash.formatWithSymbol(investorCash) + " but "
                    + cash.formatWithSymbol(cashAmountRaw) + " are needed");
        }
        BigInteger investorCashAllowance = contracts.call(cashToken.allowance(investor, deal.dvd()));
        if (investorCashAllowance.compareTo(cashAmountRaw) < 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Investor " + investor + " has approved only "
                    + cash.formatWithSymbol(investorCashAllowance) + " to the DVD manager but " + cash.formatWithSymbol(cashAmountRaw)
                    + " are needed - the investor must approve first (POST /api/settlements/cash-approval with bonds = "
                    + bonds + ")");
        }
        if (investorCashAllowance.compareTo(cashAmountRaw) > 0) {
            // An approval is for one specific purchase. A larger one would stay usable for other amounts (and what is
            // left after this settlement for another one), so the investor must approve exactly what is settled.
            BigInteger approvedBonds = deal.pricePerBondRaw().signum() > 0 ? investorCashAllowance.divide(deal.pricePerBondRaw()) : BigInteger.ZERO;
            throw new ApiException(HttpStatus.BAD_REQUEST, "Investor " + investor + " has approved "
                    + cash.formatWithSymbol(investorCashAllowance) + " (" + approvedBonds + " bonds) to the DVD manager, but this "
                    + "settlement is for " + bonds + " bonds (" + cash.formatWithSymbol(cashAmountRaw) + "). The approval must "
                    + "match the settlement exactly - the investor must approve again with bonds = " + bonds
                    + " (POST /api/settlements/cash-approval), which replaces the old approval");
        }
        checkApprovalIsForThisDeal(deal, investor, cashAmountRaw);
    }

    /**
     * The allowance is not tied to a deal on-chain (one cash token and one DVD manager serve every deal), so the
     * approval must have been made through the cash-approval API for exactly this deal and amount.
     */
    private void checkApprovalIsForThisDeal(DeploymentState deal, String investor, BigInteger cashAmountRaw) {
        var approval = cashApprovals.find(investor).orElseThrow(() -> new ApiException(HttpStatus.BAD_REQUEST,
                "No cash approval for " + deal.tokenName() + " (" + deal.token() + ") is on record for investor " + investor
                        + " - the investor must approve first (POST /api/settlements/cash-approval)"));
        if (!approval.bondToken().equalsIgnoreCase(deal.token())) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "The cash approval of investor " + investor + " is for another deal ("
                    + approval.bondToken() + "), not for " + deal.tokenName() + " (" + deal.token() + ") - the investor must "
                    + "approve again for this deal (POST /api/settlements/cash-approval with tokenAddress = " + deal.token() + ")");
        }
        if (approval.amountRaw().compareTo(cashAmountRaw) != 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "The cash approval on record for investor " + investor
                    + " is for another amount - the investor must approve again for exactly this settlement");
        }
    }

    /**
     * Best effort: if the swap failed, do not leave an open offer behind.
     *
     * @return empty if the cancel was mined, else why it was not
     */
    private Optional<String> cancelOffer(DVDTransferManager dvd, String transferId, byte[] transferIdBytes) {
        try {
            contracts.send("dvd.cancelDVDTransfer", dvd.cancelDVDTransfer(transferIdBytes));
            return Optional.empty();
        } catch (RuntimeException cancelFailed) {
            log.warn("Could not cancel DVD transfer {}: {}", transferId, cancelFailed.getMessage());
            return Optional.of(ExceptionMessages.causeOrSelfMessage(cancelFailed));
        }
    }
}
