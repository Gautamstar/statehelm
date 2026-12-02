package dev.statehelm.engine;

import java.time.Duration;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Persists {@code .waitForTaskToken} tokens in {@code task_tokens}. */
final class TaskTokenRepository {

    private final JdbcClient jdbc;

    TaskTokenRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Registers a token before the task is invoked so a fast callback can never beat the insert. */
    void register(String token, UUID jobId, String executionArn, Duration timeout, Duration heartbeat) {
        jdbc.sql("""
                        INSERT INTO task_tokens (token, step_job_id, execution_arn, timeout_deadline, heartbeat_deadline)
                        VALUES (:t, :j, :a, NOW() + make_interval(secs => :s),
                                CASE WHEN CAST(:h AS double precision) IS NULL THEN NULL
                                     ELSE NOW() + make_interval(secs => CAST(:h AS double precision)) END)
                        """)
                .param("t", token)
                .param("j", jobId)
                .param("a", executionArn)
                .param("s", (double) timeout.toSeconds())
                .param("h", heartbeat == null ? null : (Double) (double) heartbeat.toSeconds())
                .update();
    }

    /** Marks every still-PENDING token of the step FAILED because the step moved on or is being run again. */
    void supersede(UUID jobId) {
        jdbc.sql("UPDATE task_tokens SET status = 'FAILED' WHERE step_job_id = :j AND status = 'PENDING'")
                .param("j", jobId)
                .update();
    }

    /** Pushes the heartbeat deadline of a still-PENDING token forward by {@code interval}. */
    void touchHeartbeat(String token, Duration interval) {
        jdbc.sql("""
                        UPDATE task_tokens SET heartbeat_deadline = NOW() + make_interval(secs => :s)
                        WHERE token = :t AND status = 'PENDING' AND heartbeat_deadline IS NOT NULL
                        """)
                .param("s", (double) interval.toSeconds())
                .param("t", token)
                .update();
    }
}
