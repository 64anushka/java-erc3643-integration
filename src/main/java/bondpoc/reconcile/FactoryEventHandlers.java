package bondpoc.reconcile;

import java.util.List;
import org.web3j.abi.EventEncoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Address;
import org.web3j.abi.datatypes.Bool;
import org.web3j.abi.datatypes.Event;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.utils.Numeric;

/**
 * The handlers of the factory's and the gateway's events. Their ABIs (artifacts/trex) say which fields are indexed:
 * <ul>
 *   <li>{@code TREXSuiteDeployed(address indexed _token, address _ir, address _irs, address _tir, address _ctr,
 *       address _mc, string indexed _salt)}: the token is topic 1, the identity registry and the compliance (_mc) are
 *       words 0 and 4 of the data (the salt is indexed, so only its hash is in the log);</li>
 *   <li>{@code GatewaySuiteDeploymentProcessed(address indexed requester, ...)}: who asked for a deployment;</li>
 *   <li>{@code DeployerAdded / DeployerRemoved(address indexed deployer)}, {@code PublicDeploymentStatusSet(bool indexed)}.</li>
 * </ul>
 */
public final class FactoryEventHandlers {
    private FactoryEventHandlers() {}

    static final Event TREX_SUITE_DEPLOYED = new Event("TREXSuiteDeployed", List.of(
            new TypeReference<Address>(true) {}, new TypeReference<Address>(false) {}, new TypeReference<Address>(false) {},
            new TypeReference<Address>(false) {}, new TypeReference<Address>(false) {}, new TypeReference<Address>(false) {},
            new TypeReference<Utf8String>(true) {}));
    static final Event GATEWAY_SUITE_DEPLOYMENT_PROCESSED = new Event("GatewaySuiteDeploymentProcessed", List.of(
            new TypeReference<Address>(true) {}, new TypeReference<Address>(false) {}, new TypeReference<Uint256>(false) {}));
    static final Event DEPLOYER_ADDED = new Event("DeployerAdded", List.of(new TypeReference<Address>(true) {}));
    static final Event DEPLOYER_REMOVED = new Event("DeployerRemoved", List.of(new TypeReference<Address>(true) {}));
    static final Event PUBLIC_DEPLOYMENT_STATUS_SET = new Event("PublicDeploymentStatusSet", List.of(new TypeReference<Bool>(true) {}));

    /** Every handler, one per event kind. */
    public static List<FactoryEventHandler> all() {
        return List.of(
                new NewDealEventHandler(),
                new DealRequesterEventHandler(),
                new PermissionEventHandler(DEPLOYER_ADDED, FactoryEventHandler.PermissionEvent.Kind.DEPLOYER_ADDED),
                new PermissionEventHandler(DEPLOYER_REMOVED, FactoryEventHandler.PermissionEvent.Kind.DEPLOYER_REMOVED),
                new PermissionEventHandler(PUBLIC_DEPLOYMENT_STATUS_SET, FactoryEventHandler.PermissionEvent.Kind.PUBLIC_DEPLOYMENT));
    }

    /** A new deal: remembers its token, identity registry and compliance. */
    static final class NewDealEventHandler implements FactoryEventHandler {
        @Override
        public String topic() {
            return EventEncoder.encode(TREX_SUITE_DEPLOYED);
        }

        @Override
        public void handle(Log log, ScanContext context) {
            String data = Numeric.cleanHexPrefix(log.getData());
            context.deployed.add(new DeployedEvent(address(log.getTopics().get(1)), address(word(data, 0)), address(word(data, 4)),
                    log.getBlockNumber().longValueExact(), log.getTransactionHash()));
        }
    }

    /** Who asked the gateway to deploy (joined to the deal by transaction hash). */
    static final class DealRequesterEventHandler implements FactoryEventHandler {
        @Override
        public String topic() {
            return EventEncoder.encode(GATEWAY_SUITE_DEPLOYMENT_PROCESSED);
        }

        @Override
        public void handle(Log log, ScanContext context) {
            context.requesterByTransaction.put(log.getTransactionHash(), address(log.getTopics().get(1)));
        }
    }

    /** A deployer added or removed, or public deployment switched on or off. */
    static final class PermissionEventHandler implements FactoryEventHandler {
        private final Event event;
        private final PermissionEvent.Kind kind;

        PermissionEventHandler(Event event, PermissionEvent.Kind kind) {
            this.event = event;
            this.kind = kind;
        }

        @Override
        public String topic() {
            return EventEncoder.encode(event);
        }

        @Override
        public void handle(Log log, ScanContext context) {
            String indexed = log.getTopics().get(1);
            boolean isFlag = kind == PermissionEvent.Kind.PUBLIC_DEPLOYMENT;
            context.permissions.add(new PermissionEvent(kind, isFlag ? "" : address(indexed), isFlag && Numeric.toBigInt(indexed).signum() != 0,
                    log.getBlockNumber().longValueExact()));
        }
    }

    /** The 32-byte word {@code index} of the data (hex without 0x). */
    static String word(String hexData, int index) {
        return hexData.substring(index * 64, (index + 1) * 64);
    }

    /** The address in a 32-byte word or topic: its last 20 bytes, lowercase, with 0x. */
    static String address(String wordOrTopic) {
        String hex = Numeric.cleanHexPrefix(wordOrTopic);
        return "0x" + hex.substring(hex.length() - 40).toLowerCase();
    }
}
