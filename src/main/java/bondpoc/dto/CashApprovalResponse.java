package bondpoc.dto;

import bondpoc.chain.ChainClient.UnsignedTransaction;

/**
 * The unsigned approve transaction for the investor, plus the context to check it before signing.
 *
 * @param transaction the transaction to sign (and send) with the investor's wallet
 * @param nextStep    what to do with it
 */
public record CashApprovalResponse(
        String investor,
        String cashToken,
        String spender,
        String amountEurd,
        String amountRaw,
        String currentAllowanceEurd,
        String investorCashBalanceEurd,
        UnsignedTransaction transaction,
        String nextStep) {}
