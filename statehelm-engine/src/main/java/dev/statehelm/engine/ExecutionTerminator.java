package dev.statehelm.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Ends a RUNNING execution from outside its step flow (abort or state machine timeout): sets the
 * terminal status, writes the closing event and cancels every unfinished step job, open barrier and
 * pending task token. The caller must hold the execution row lock inside a transaction.
 */
final class ExecutionTerminator {

    private final JdbcClient jdbc;
    private final EventWriter events;

    ExecutionTerminator(JdbcClient jdbc, EventWriter events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    /** Moves the execution to {@code status}, appends {@code eventType} and cancels its work; returns the stop time. */
    Instant cancel(String executionArn, String status, String eventType, String error, String cause) {
        Instant stopped = jdbc.sql("""
                        UPDATE executions SET status = :s, error = :e, cause = :c, stopped_at = NOW()
                        WHERE arn = :a RETURNING stopped_at
                        """)
                .param("s", status).param("e", error).param("c", cause).param("a", executionArn)
                .query((rs, n) -> rs.getTimestamp(1).toInstant()).single();
        jdbc.sql("UPDATE step_jobs SET status = 'DONE', lease_until = NULL, updated_at = NOW() WHERE execution_arn = :a AND status <> 'DONE'")
                .param("a", executionArn).update();
        jdbc.sql("UPDATE join_barriers SET status = 'FAILED' WHERE execution_arn = :a AND status = 'OPEN'")
                .param("a", executionArn).update();
        jdbc.sql("UPDATE task_tokens SET status = 'FAILED' WHERE status = 'PENDING' AND step_job_id IN (SELECT id FROM step_jobs WHERE execution_arn = :a)")
                .param("a", executionArn).update();
        ObjectNode d = Json.MAPPER.createObjectNode();
        d.put("error", error);
        d.put("cause", cause);
        events.append(executionArn, eventType, d);
        return stopped;
    }
}
