package bondpoc.reconcile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.web3j.protocol.core.methods.response.Log;

/**
 * Reacts to one kind of event of the factory or the gateway. The reconciliation scan hands every log it reads to the
 * handler whose {@link #topic()} matches, so supporting another event means adding a handler.
 */
public interface FactoryEventHandler {

    /** topic0 (the event signature hash) this handler is for. */
    String topic();

    void handle(Log log, ScanContext context);

    /** A TREXSuiteDeployed event: a deal the factory created. */
    record DeployedEvent(String token, String identityRegistry, String compliance, long block, String transactionHash) {}

    /** A change of who may deploy through the gateway. */
    record PermissionEvent(Kind kind, String subject, boolean flag, long block) {
        public enum Kind { DEPLOYER_ADDED, DEPLOYER_REMOVED, PUBLIC_DEPLOYMENT }
    }

    /** What the handlers collected from one batch of blocks. */
    final class ScanContext {
        final List<DeployedEvent> deployed = new ArrayList<>();
        /** Who asked the gateway to deploy, by transaction hash (the factory event does not say). */
        final Map<String, String> requesterByTransaction = new HashMap<>();
        final List<PermissionEvent> permissions = new ArrayList<>();
    }
}
