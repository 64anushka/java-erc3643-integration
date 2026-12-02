package bondpoc.events;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ApprovalEventRepository extends JpaRepository<ApprovalEvent, Long> {

    Optional<ApprovalEvent> findByTransactionHashAndLogIndex(String transactionHash, Integer logIndex);

    /** The newest stored event: a restart resumes listening from its block. */
    Optional<ApprovalEvent> findFirstByOrderByBlockNumberDesc();
}
