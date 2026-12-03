package bondpoc.reconcile;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;

/** The reconciliation runs, findings and the deals the factory is known to have created (tables from migration V4). */
@Component
public class ReconcileStore {
    public static final String OPEN = "OPEN";
    public static final String RESOLVED = "RESOLVED";

    public record Run(long id, Instant startedAt, Instant finishedAt, String trigger, String status, Long fromBlock, Long toBlock,
                      Integer chainDeals, Integer localDeals, Integer openFindings, Integer repaired, String message) {}

    public record Finding(long id, long runId, String type, String severity, String subject, String detail, String status,
                          Instant createdAt, Instant lastSeenAt, Instant resolvedAt) {}

    /** A deal the factory created. {@code blockNumber} / {@code transactionHash} are null if only confirmed by lookup. */
    public record ChainDeal(String token, String identityRegistry, String compliance, String requester, Long blockNumber,
                            String transactionHash) {}

    private final JdbcClient jdbc;

    public ReconcileStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ================================================================== runs

    public long startRun(String trigger) {
        KeyHolder keys = new GeneratedKeyHolder();
        jdbc.sql("insert into reconciliation_run (started_at, trigger_type, status) values (:at, :trigger, 'RUNNING')")
                .param("at", now()).param("trigger", trigger).update(keys, "id");
        if(keys.getKey() == null) {
            throw new IllegalStateException("Failed to insert reconciliation_run");
        }
        return keys.getKey().longValue();
    }

    public void finishRun(long id, String status, Long fromBlock, Long toBlock, int chainDeals, int localDeals, int repaired,
                          String message) {
        int open = jdbc.sql("select count(*) from reconciliation_finding where status = 'OPEN' and severity <> 'INFO'")
                .query(Integer.class).single();
        jdbc.sql("update reconciliation_run set finished_at = :at, status = :status, from_block = :from, to_block = :to, "
                        + "chain_deals = :chain, local_deals = :local, open_findings = :open, repaired = :repaired, message = :message "
                        + "where id = :id")
                .param("at", now()).param("status", status).param("from", fromBlock).param("to", toBlock)
                .param("chain", chainDeals).param("local", localDeals).param("open", open).param("repaired", repaired)
                .param("message", truncate(message, 2000)).param("id", id).update();
    }

    public Optional<Run> lastRun() {
        return jdbc.sql("select * from reconciliation_run order by id desc limit 1").query(ReconcileStore::run).optional();
    }

    // ================================================================== findings

    /** An open finding of (type, subject): created, or if one is already open, updated (so it is not duplicated). */
    public void raise(long runId, String type, String subject, String severity, String detail) {
        Optional<Long> open = jdbc.sql("select id from reconciliation_finding where status = 'OPEN' and type = :type and subject = :subject")
                .param("type", type).param("subject", subject).query(Long.class).optional();
        if (open.isPresent()) {
            jdbc.sql("update reconciliation_finding set run_id = :run, detail = :detail, severity = :severity, last_seen_at = :at where id = :id")
                    .param("run", runId).param("detail", truncate(detail, 2000)).param("severity", severity).param("at", now())
                    .param("id", open.get()).update();
        } else {
            insert(runId, type, subject, severity, detail, OPEN);
        }
    }

    /** The open finding of (type, subject), if any, is resolved: what it reported is no longer true. */
    public void resolve(long runId, String type, String subject) {
        jdbc.sql("update reconciliation_finding set status = 'RESOLVED', run_id = :run, resolved_at = :at "
                        + "where status = 'OPEN' and type = :type and subject = :subject")
                .param("run", runId).param("at", now()).param("type", type).param("subject", subject).update();
    }

    /** A repair the job made, as a RESOLVED row (the trail). Also resolves an open finding of the same kind. */
    public void recordRepair(long runId, String type, String subject, String detail) {
        resolve(runId, type, subject);
        insert(runId, type, subject, "INFO", detail, RESOLVED);
    }

    public List<Finding> findings(String status) {
        return findings(status, 500, 0);
    }

    public List<Finding> findings(String status, int limit, long offset) {
        String sql = "select * from reconciliation_finding "
                + (status == null ? "" : "where status = :status ")
                + "order by id desc limit :limit offset :offset";
        JdbcClient.StatementSpec spec = jdbc.sql(sql);
        if (status != null) {
            spec = spec.param("status", status);
        }
        spec = spec.param("limit", limit).param("offset", offset);
        return spec.query(ReconcileStore::finding).list();
    }

    // ================================================================== deals the factory created

    public void upsertDeal(ChainDeal deal) {
        int updated = jdbc.sql("update reconciliation_deal set identity_registry = :ir, compliance = :compliance, requester = :requester, "
                        + "block_number = coalesce(:block, block_number), transaction_hash = coalesce(:tx, transaction_hash) where token = :token")
                .param("ir", deal.identityRegistry()).param("compliance", deal.compliance()).param("requester", deal.requester())
                .param("block", deal.blockNumber()).param("tx", deal.transactionHash()).param("token", lower(deal.token())).update();
        if (updated == 0) {
            jdbc.sql("insert into reconciliation_deal (token, identity_registry, compliance, requester, block_number, transaction_hash, confirmed_at) "
                            + "values (:token, :ir, :compliance, :requester, :block, :tx, :at)")
                    .param("token", lower(deal.token())).param("ir", deal.identityRegistry()).param("compliance", deal.compliance())
                    .param("requester", deal.requester()).param("block", deal.blockNumber()).param("tx", deal.transactionHash())
                    .param("at", now()).update();
        }
    }

    public List<ChainDeal> deals() {
        return jdbc.sql("select * from reconciliation_deal order by confirmed_at, token").query((rs, i) -> new ChainDeal(
                rs.getString("token"), rs.getString("identity_registry"), rs.getString("compliance"), rs.getString("requester"),
                (Long) rs.getObject("block_number"), rs.getString("transaction_hash"))).list();
    }

    // ================================================================== helpers

    private void insert(long runId, String type, String subject, String severity, String detail, String status) {
        OffsetDateTime now = now();
        jdbc.sql("insert into reconciliation_finding (run_id, type, severity, subject, detail, status, created_at, last_seen_at, resolved_at) "
                        + "values (:run, :type, :severity, :subject, :detail, :status, :at, :at, :resolvedAt)")
                .param("run", runId).param("type", type).param("severity", severity).param("subject", subject)
                .param("detail", truncate(detail, 2000)).param("status", status).param("at", now)
                .param("resolvedAt", RESOLVED.equals(status) ? now : null).update();
    }

    private static Run run(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Run(rs.getLong("id"), instant(rs, "started_at"), instant(rs, "finished_at"), rs.getString("trigger_type"),
                rs.getString("status"), (Long) rs.getObject("from_block"), (Long) rs.getObject("to_block"),
                (Integer) rs.getObject("chain_deals"), (Integer) rs.getObject("local_deals"), (Integer) rs.getObject("open_findings"),
                (Integer) rs.getObject("repaired"), rs.getString("message"));
    }

    private static Finding finding(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Finding(rs.getLong("id"), rs.getLong("run_id"), rs.getString("type"), rs.getString("severity"),
                rs.getString("subject"), rs.getString("detail"), rs.getString("status"), instant(rs, "created_at"),
                instant(rs, "last_seen_at"), instant(rs, "resolved_at"));
    }

    private static Instant instant(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    private static String lower(String address) {
        return address == null ? null : address.toLowerCase();
    }

    private static String truncate(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max - 3) + "...";
    }
}
