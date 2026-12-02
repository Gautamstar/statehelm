package dev.statehelm.engine;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Enforces {@code task_tokens.timeout_deadline}: a PENDING token past its deadline is marked
 * TIMED_OUT and the waiting step gets {@code States.Timeout}, so Retry and Catch apply. Each token is
 * handled in its own transaction that locks the execution first (the same order every other writer
 * uses) and then the token row with {@code SKIP LOCKED}, so replicas never handle one token twice.
 */
final class TokenTimeoutSweeper {

    private static final int BATCH = 100;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final StepRepository steps;
    private final StateExecutor executor;
    private final TransitionService transitions;

    TokenTimeoutSweeper(JdbcClient jdbc, TransactionTemplate tx, StepRepository steps, StateExecutor executor,
            TransitionService transitions) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.steps = steps;
        this.executor = executor;
        this.transitions = transitions;
    }

    /** Handles up to one batch of overdue tokens and returns how many were timed out. */
    int sweep() {
        List<String[]> overdue = jdbc.sql("""
                        SELECT token, execution_arn FROM task_tokens
                        WHERE status = 'PENDING' AND timeout_deadline < NOW()
                        ORDER BY timeout_deadline LIMIT :n
                        """)
                .param("n", BATCH)
                .query((rs, i) -> new String[] {rs.getString(1), rs.getString(2)})
                .list();
        int timedOut = 0;
        for (String[] t : overdue) {
            Boolean done = tx.execute(status -> handle(t[0], t[1]));
            if (Boolean.TRUE.equals(done)) {
                timedOut++;
            }
        }
        return timedOut;
    }

    private boolean handle(String token, String executionArn) {
        jdbc.sql("SELECT status FROM executions WHERE arn = :a FOR UPDATE").param("a", executionArn)
                .query(String.class).optional();
        Optional<UUID> jobId = jdbc.sql("""
                        SELECT step_job_id FROM task_tokens
                        WHERE token = :t AND status = 'PENDING' AND timeout_deadline < NOW()
                        FOR UPDATE SKIP LOCKED
                        """)
                .param("t", token).query(UUID.class).optional();
        if (jobId.isEmpty()) {
            return false;
        }
        Optional<StepContext> step = steps.load(jobId.get(), null);
        if (step.isPresent() && "IN_FLIGHT".equals(step.get().status())) {
            return false; // the invocation is still running and enforces its own timeout
        }
        boolean waiting = step.isPresent() && "WAITING_TOKEN".equals(step.get().status())
                && token.equals(step.get().retryState().path("token").asText(null));
        setStatus(token, waiting ? "TIMED_OUT" : "FAILED");
        if (waiting) {
            StepContext c = step.get();
            transitions.applyInTx(c, executor.onError(c, "States.Timeout", "Task timed out waiting for a callback"));
        }
        return waiting;
    }

    private void setStatus(String token, String status) {
        jdbc.sql("UPDATE task_tokens SET status = :s WHERE token = :t").param("s", status).param("t", token).update();
    }
}
