package bondpoc.service;

import bondpoc.api.ApiException;
import java.util.concurrent.Semaphore;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Only one on-chain operation at a time: every operation sends transactions from the same admin account,
 * so two running at once would fight over nonces.
 */
@Component
public class OperationGuard {
    private final Semaphore permit = new Semaphore(1);

    public void acquire() {
        if (!permit.tryAcquire()) {
            throw new ApiException(HttpStatus.CONFLICT, "Another deployment / mint / settlement is still running - try again when it finishes");
        }
    }

    public void release() {
        permit.release();
    }
}
