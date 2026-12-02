package bondpoc.events;

import bondpoc.chain.contracts.MockCashToken.ApprovalEventResponse;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import java.math.BigInteger;
import java.time.Instant;
import org.web3j.protocol.core.methods.response.Log;

/**
 * One stored ERC-20 {@code Approval(owner, spender, value)} event; addresses are lowercase. Columns follow Spring's
 * default naming (blockNumber -> block_number); the schema is created by Flyway (db/migration).
 */
@Entity
@Table(name = "approval_events")
public class ApprovalEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    private String contractAddress;
    private String ownerAddress;
    private String spenderAddress;
    /** The approved allowance, raw token units. */
    @Column(precision = 78, scale = 0)
    private BigInteger amount;
    private Long blockNumber;
    private String blockHash;
    private String transactionHash;
    private Integer logIndex;
    /** True if a chain reorganisation removed the log after it was stored. */
    private boolean removed;
    @Column(updatable = false)
    private Instant createdAt;

    protected ApprovalEvent() {}

    /** From the event the generated wrapper decoded (its {@code log} carries where it happened). */
    static ApprovalEvent of(ApprovalEventResponse approval) {
        Log log = approval.log;
        ApprovalEvent event = new ApprovalEvent();
        event.contractAddress = lower(log.getAddress());
        event.ownerAddress = lower(approval.owner);
        event.spenderAddress = lower(approval.spender);
        event.amount = approval.value;
        event.blockNumber = log.getBlockNumber().longValueExact();
        event.blockHash = log.getBlockHash();
        event.transactionHash = lower(log.getTransactionHash());
        event.logIndex = log.getLogIndex().intValueExact();
        event.removed = log.isRemoved();
        return event;
    }

    /** Query-by-example probe: null fields match anything; {@code removed} always matches (excluded when ignored). */
    public static ApprovalEvent probe(String contractAddress, String ownerAddress, String spenderAddress) {
        ApprovalEvent probe = new ApprovalEvent();
        probe.contractAddress = lower(contractAddress);
        probe.ownerAddress = lower(ownerAddress);
        probe.spenderAddress = lower(spenderAddress);
        return probe;
    }

    @PrePersist
    void onCreate() {
        createdAt = Instant.now();
    }

    private static String lower(String value) {
        return value == null || value.isBlank() ? null : value.trim().toLowerCase();
    }

    public Long getId() { return id; }
    public String getContractAddress() { return contractAddress; }
    public String getOwnerAddress() { return ownerAddress; }
    public String getSpenderAddress() { return spenderAddress; }
    public BigInteger getAmount() { return amount; }
    public Long getBlockNumber() { return blockNumber; }
    public String getBlockHash() { return blockHash; }
    public String getTransactionHash() { return transactionHash; }
    public Integer getLogIndex() { return logIndex; }
    public boolean isRemoved() { return removed; }
    public Instant getCreatedAt() { return createdAt; }

    void markRemoved() { removed = true; }
}
