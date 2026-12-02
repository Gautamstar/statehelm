package dev.statehelm.engine;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Atomically claims runnable {@code step_jobs} rows for a worker.
 *
 * <p>The claim is a single statement: a CTE selects due {@code PENDING} rows with
 * {@code FOR UPDATE SKIP LOCKED}, so concurrent replicas never block on or double-claim the same
 * row, and the outer {@code UPDATE} flips them to {@code IN_FLIGHT} with a lease. If a worker dies
 * the lease expires and the Lease Reaper returns the row to {@code PENDING}.
 */
public final class StepClaimRepository {

    /** A step job handed to a worker, with the lease it now holds. */
    public record ClaimedStep(
            UUID id, String executionArn, String branchId, String stateName, String inputJson, int attempt) {}

    private static final String CLAIM_SQL = """
            WITH due AS (
                SELECT j.id
                FROM step_jobs j
                JOIN executions e ON e.arn = j.execution_arn
                WHERE j.status = 'PENDING'
                  AND j.available_at <= NOW()
                  AND e.status = 'RUNNING'
                ORDER BY j.available_at
                LIMIT :batchSize
                FOR UPDATE OF j SKIP LOCKED
            )
            UPDATE step_jobs s
            SET status = 'IN_FLIGHT',
                lease_until = NOW() + make_interval(secs => :leaseSeconds),
                worker_id = :workerId,
                attempt = s.attempt + 1,
                updated_at = NOW()
            FROM due
            WHERE s.id = due.id
            RETURNING s.id, s.execution_arn, s.branch_id, s.state_name, s.input_json::text AS input_json, s.attempt
            """;

    private final JdbcClient jdbc;

    public StepClaimRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Claims up to {@code batchSize} due steps for {@code workerId}, each leased for {@code lease}.
     * Runs as one atomic statement; call it outside a long-lived transaction.
     */
    public List<ClaimedStep> claim(String workerId, int batchSize, Duration lease) {
        return jdbc.sql(CLAIM_SQL)
                .param("batchSize", batchSize)
                .param("leaseSeconds", lease.toMillis() / 1000.0)
                .param("workerId", workerId)
                .query((rs, n) -> new ClaimedStep(
                        rs.getObject("id", UUID.class),
                        rs.getString("execution_arn"),
                        rs.getString("branch_id"),
                        rs.getString("state_name"),
                        rs.getString("input_json"),
                        rs.getInt("attempt")))
                .list();
    }
}
