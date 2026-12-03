package bondpoc.chain;

/**
 * A transaction was sent, but whether it was mined is not known: no receipt within app.chain.receipt-timeout-seconds,
 * or the node could not be asked. It may still be mined later, so the caller must not treat it as failed (e.g. send a
 * compensating transaction) before checking {@link #hash()} on-chain.
 */
public class TxOutcomeUnknownException extends ChainException {
    private final String hash;

    public TxOutcomeUnknownException(String hash, String message) {
        super(message);
        this.hash = hash;
    }

    public TxOutcomeUnknownException(String hash, String message, Throwable cause) {
        super(message, cause);
        this.hash = hash;
    }

    /** The hash of the transaction that was sent. */
    public String hash() {
        return hash;
    }
}
