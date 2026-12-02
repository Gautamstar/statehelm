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
    void register(String token, UUID jobId, String executionArn, Duration timeout) {
        jdbc.sql("""
                        INSERT INTO task_tokens (token, step_job_id, execution_arn, timeout_deadline)
                        VALUES (:t, :j, :a, NOW() + make_interval(secs => :s))
                        """)
                .param("t", token)
                .param("j", jobId)
                .param("a", executionArn)
                .param("s", (double) timeout.toSeconds())
                .update();
    }
}
