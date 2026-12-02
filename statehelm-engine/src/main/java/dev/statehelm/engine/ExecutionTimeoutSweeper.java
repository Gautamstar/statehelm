package dev.statehelm.engine;

import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Enforces the state machine level {@code TimeoutSeconds}: a RUNNING execution older than its
 * revision's timeout ends TIMED_OUT with an {@code ExecutionTimedOut} event and all its work is
 * cancelled. Each execution is handled in its own transaction under {@code FOR UPDATE SKIP LOCKED},
 * so replicas never handle one execution twice and never wait on a busy one.
 */
final class ExecutionTimeoutSweeper {

    private static final int BATCH = 100;
    private static final String OVERDUE = """
            e.status = 'RUNNING' AND r.definition_json->>'TimeoutSeconds' IS NOT NULL
            AND e.started_at + make_interval(secs => (r.definition_json->>'TimeoutSeconds')::double precision) < NOW()
            """;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final ExecutionTerminator terminator;

    ExecutionTimeoutSweeper(JdbcClient jdbc, TransactionTemplate tx, ExecutionTerminator terminator) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.terminator = terminator;
    }

    /** Times out up to one batch of overdue executions and returns how many were timed out. */
    int sweep() {
        List<String> overdue = jdbc.sql("SELECT e.arn FROM executions e JOIN state_machine_revisions r ON r.revision_id = e.revision_id WHERE "
                        + OVERDUE + " ORDER BY e.started_at LIMIT :n")
                .param("n", BATCH).query(String.class).list();
        int count = 0;
        for (String arn : overdue) {
            if (Boolean.TRUE.equals(tx.execute(s -> timeOut(arn)))) {
                count++;
            }
        }
        return count;
    }

    private boolean timeOut(String arn) {
        boolean locked = jdbc.sql("SELECT e.arn FROM executions e JOIN state_machine_revisions r ON r.revision_id = e.revision_id WHERE e.arn = :a AND "
                        + OVERDUE + " FOR UPDATE OF e SKIP LOCKED")
                .param("a", arn).query(String.class).optional().isPresent();
        if (locked) {
            terminator.cancel(arn, "TIMED_OUT", "ExecutionTimedOut", "States.Timeout", "State machine timed out");
        }
        return locked;
    }

    /** Times out one RUNNING execution now (used when a synchronous start gives up waiting); false if it already finished. */
    boolean forceTimeOut(String arn, String cause) {
        return Boolean.TRUE.equals(tx.execute(s -> {
            String status = jdbc.sql("SELECT status FROM executions WHERE arn = :a FOR UPDATE")
                    .param("a", arn).query(String.class).optional().orElse(null);
            if (!"RUNNING".equals(status)) {
                return false;
            }
            terminator.cancel(arn, "TIMED_OUT", "ExecutionTimedOut", "States.Timeout", cause);
            return true;
        }));
    }
}
