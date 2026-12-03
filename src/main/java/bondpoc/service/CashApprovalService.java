package bondpoc.service;

import bondpoc.api.ApiException;
import bondpoc.chain.CashToken;
import bondpoc.chain.CashTokens;
import bondpoc.chain.ChainAwareGasProvider;
import bondpoc.chain.ChainClient;
import bondpoc.chain.ChainClient.UnsignedTransaction;
import bondpoc.chain.Contracts;
import bondpoc.chain.TxResult;
import bondpoc.chain.contracts.ERC20;
import bondpoc.chain.contracts.IdentityRegistry;
import bondpoc.chain.contracts.Token;
import bondpoc.dto.CashApprovalRequest;
import bondpoc.dto.CashApprovalResponse;
import java.math.BigInteger;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.web3j.crypto.Keys;

/**
 * Step 10 for investors whose private key the backend does not have: the investor approves its cash tokens
 * (stablecoin) to the DVD manager by signing the transaction in its own wallet.
 * <ol>
 *   <li>{@link #buildApproval} returns the unsigned approve transaction.</li>
 *   <li>The investor signs it, and either its wallet sends it, or the signed transaction is passed to
 *       {@link #broadcast}.</li>
 * </ol>
 * POST /api/settlements then sees the allowance and skips its own approve step.
 */
@Service
public class CashApprovalService {
    private final Contracts contracts;
    private final ChainClient chainClient;
    private final ChainAwareGasProvider gasProvider;
    private final CashTokens cashTokens;
    private final StateStore stateStore;
    private final CashApprovalStore cashApprovals;

    public CashApprovalService(Contracts contracts, ChainClient chainClient, ChainAwareGasProvider gasProvider,
                               CashTokens cashTokens, StateStore stateStore, CashApprovalStore cashApprovals) {
        this.contracts = contracts;
        this.chainClient = chainClient;
        this.gasProvider = gasProvider;
        this.cashTokens = cashTokens;
        this.stateStore = stateStore;
        this.cashApprovals = cashApprovals;
    }

    /** A deal imported by the reconciliation job has no price per bond until someone sets it. */
    static void requirePrice(DeploymentState deal) {
        if (deal.pricePerBondRaw() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "The deal " + deal.tokenName() + " (" + deal.token() + ") was imported from the "
                    + "chain by reconciliation and has no price per bond yet - set it first with POST /api/reconciliation/deals/"
                    + deal.token() + "/price");
        }
    }

    public CashApprovalResponse buildApproval(CashApprovalRequest request) {
        DeploymentState deal = stateStore.require(request.tokenAddress());
        requirePrice(deal);
        String investor = Keys.toChecksumAddress(request.investorAddress());
        CashToken cash = cashTokens.get(deal.cashToken());
        BigInteger amountRaw = approvalAmount(request, deal, cash);
        if (request.bonds() != null) {
            checkBondsAvailable(deal, request.bonds());
        }
        ERC20 cashToken = contracts.load(ERC20::load, deal.cashToken());

        if (!contracts.call(contracts.load(IdentityRegistry::load, deal.identityRegistry()).contains(investor))) {
            throw new ApiException(HttpStatus.BAD_REQUEST, investor + " is not whitelisted in the deal " + deal.tokenName()
                    + ", so it could not take part in the settlement");
        }
        if (chainClient.balance(investor).signum() == 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Investor " + investor + " has no ETH to pay the gas of the approval - fund it first");
        }

        // The same approve(spender, amount) call, built for the investor to sign in its own wallet
        String approveCall = cashToken.approve(deal.dvd(), amountRaw).encodeFunctionCall();
        UnsignedTransaction transaction = chainClient.buildUnsignedTransaction(investor, deal.cashToken(), approveCall,
                "approve(" + deal.dvd() + ")", gasProvider.forTransaction(investor, deal.cashToken(), approveCall));
        // The allowance is not tied to a deal on-chain: remember which deal this approval is for (replaces the investor's earlier one)
        cashApprovals.record(investor, deal.token(), amountRaw);
        return new CashApprovalResponse(
                investor,
                deal.cashToken(),
                cash.symbol(),
                cash.decimals(),
                deal.dvd(),
                cash.format(amountRaw),
                amountRaw.toString(),
                cash.format(contracts.call(cashToken.allowance(investor, deal.dvd()))),
                cash.format(contracts.call(cashToken.balanceOf(investor))),
                transaction,
                "Sign 'transaction' with the investor wallet " + investor + ". Either let the wallet send it, or send the "
                        + "signed transaction to POST /api/transactions/broadcast. Then call POST /api/settlements.");
    }

    /**
     * The settlement delivers the bonds from B&D's wallet, so an approval for more bonds than B&D holds (minted and not
     * yet sold) could never be settled: refuse it here instead of letting the investor approve cash for nothing.
     */
    private void checkBondsAvailable(DeploymentState deal, long bonds) {
        Token bondToken = contracts.load(Token::load, deal.token());
        BigInteger available = contracts.call(bondToken.balanceOf(deal.adminRegistrarBnd()));
        if (BigInteger.valueOf(bonds).compareTo(available) > 0) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Cannot approve cash for " + bonds + " bonds: B&D holds only "
                    + available + " bond(s) of " + deal.tokenName() + (available.signum() == 0
                    ? " - mint them first (POST /api/bonds/mint)" : " (minted and not yet sold)"));
        }
    }

    /** Sends a transaction the investor signed and waits until it is mined. */
    public TxResult broadcast(String signedTransaction) {
        return chainClient.broadcast(signedTransaction);
    }

    /**
     * The cash to approve, in raw units: bonds x price of the deal, or the given cashAmount converted with the cash
     * token's decimals(). Exactly one of them must be set.
     */
    private static BigInteger approvalAmount(CashApprovalRequest request, DeploymentState deal, CashToken cash) {
        boolean hasBonds = request.bonds() != null;
        boolean hasAmount = request.cashAmount() != null;
        if (hasBonds == hasAmount) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Give either bonds or cashAmount (exactly one of them)");
        }
        return hasBonds
                ? deal.pricePerBondRaw().multiply(BigInteger.valueOf(request.bonds()))
                : cash.toRaw(request.cashAmount());
    }
}
