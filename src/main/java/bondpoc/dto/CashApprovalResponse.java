package bondpoc.dto;

import bondpoc.chain.ChainClient.UnsignedTransaction;

/**
 * The unsigned approve transaction for the investor, plus the context to check it before signing. Amounts are in
 * whole cash tokens (converted with the token's decimals()); {@code amountRaw} is the on-chain value.
 *
 * @param cashSymbol   symbol of the cash token, from the contract (e.g. EURd)
 * @param cashDecimals decimals of the cash token, from the contract
 * @param transaction  the transaction to sign (and send) with the investor's wallet
 * @param nextStep     what to do with it
 */
public record CashApprovalResponse(
        String investor,
        String cashToken,
        String cashSymbol,
        int cashDecimals,
        String spender,
        String amount,
        String amountRaw,
        String currentAllowance,
        String investorCashBalance,
        UnsignedTransaction transaction,
        String nextStep) {}
