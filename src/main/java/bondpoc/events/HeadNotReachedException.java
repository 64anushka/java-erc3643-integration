package bondpoc.events;

import bondpoc.chain.ChainException;

/**
 * The node answering eth_getLogs is a block or two behind the one that answered eth_blockNumber (load-balanced public
 * RPC). Not an error: nothing was skipped, the next poll asks again.
 */
public class HeadNotReachedException extends ChainException {
    public HeadNotReachedException(String message) {
        super(message);
    }
}
