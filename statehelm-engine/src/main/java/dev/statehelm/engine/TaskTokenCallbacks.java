package dev.statehelm.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Handles {@code SendTaskSuccess}, {@code SendTaskFailure} and {@code SendTaskHeartbeat} for
 * {@code .waitForTaskToken} tasks. A callback that arrives before the invoker has returned is stored
 * on the step and applied when the step would otherwise park.
 */
final class TaskTokenCallbacks {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final StepRepository steps;
    private final StateExecutor executor;
    private final TransitionService transitions;
    private final TaskTokenRepository tokenRepo;

    TaskTokenCallbacks(JdbcClient jdbc, TransactionTemplate tx, StepRepository steps, StateExecutor executor,
            TransitionService transitions, TaskTokenRepository tokenRepo) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.steps = steps;
        this.executor = executor;
        this.transitions = transitions;
        this.tokenRepo = tokenRepo;
    }

    /** Completes a {@code .waitForTaskToken} task successfully with {@code outputJson}. */
    void success(String token, String outputJson) {
        JsonNode result;
        try {
            result = Json.parse(outputJson);
        } catch (IllegalArgumentException e) {
            throw new EngineException("InvalidOutput", e.getMessage());
        }
        ObjectNode early = Json.MAPPER.createObjectNode();
        early.put("token", token);
        early.put("kind", "success");
        early.set("output", result);
        resolveToken(token, "SUCCEEDED", c -> executor.finishTask(c, token, result), early);
    }

    /** Validates that the token is pending and its step is WAITING_TOKEN on it, then pushes its heartbeat deadline forward. */
    void heartbeat(String token) {
        var row = jdbc.sql("""
                        SELECT t.status, j.status, j.retry_state->>'token', j.id
                        FROM task_tokens t JOIN step_jobs j ON j.id = t.step_job_id WHERE t.token = :t
                        """)
                .param("t", token)
                .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)}).optional()
                .orElseThrow(() -> new EngineException("InvalidToken", "The provided task token is not valid"));
        if (!"PENDING".equals(row[0])) {
            throw new EngineException("TaskTimedOut", "The task token is no longer pending");
        }
        if (!"WAITING_TOKEN".equals(row[1]) || !token.equals(row[2])) {
            throw new EngineException("InvalidToken", "The provided task token is not valid");
        }
        steps.load(UUID.fromString(row[3]), null).map(executor::heartbeatInterval)
                .ifPresent(interval -> tokenRepo.touchHeartbeat(token, interval));
    }

    /** Fails a {@code .waitForTaskToken} task; Retry and Catch rules of the state still apply. */
    void failure(String token, String error, String cause) {
        String err = error == null || error.isBlank() ? "States.TaskFailed" : error;
        String why = cause == null ? "" : cause;
        ObjectNode early = Json.MAPPER.createObjectNode();
        early.put("token", token);
        early.put("kind", "failure");
        early.put("error", err);
        early.put("cause", why);
        resolveToken(token, "FAILED", c -> executor.onError(c, err, why), early);
    }

    /**
     * Resolves a token. When the step is still IN_FLIGHT (the callback beat the invoker's return) the
     * result is recorded on the step and applied by {@code TransitionService.awaitToken} in the
     * transaction that would otherwise park it. The execution row is locked first, like every writer.
     */
    private void resolveToken(String token, String newStatus, Function<StepContext, Outcome> outcome,
            ObjectNode early) {
        tx.executeWithoutResult(status -> {
            String arn = jdbc.sql("SELECT execution_arn FROM task_tokens WHERE token = :t").param("t", token)
                    .query(String.class).optional()
                    .orElseThrow(() -> new EngineException("InvalidToken", "The provided task token is not valid"));
            jdbc.sql("SELECT status FROM executions WHERE arn = :a FOR UPDATE").param("a", arn).query(String.class).optional();
            var found = jdbc.sql("SELECT step_job_id, status FROM task_tokens WHERE token = :t FOR UPDATE")
                    .param("t", token).query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).optional()
                    .orElseThrow(() -> new EngineException("InvalidToken", "The provided task token is not valid"));
            if (!"PENDING".equals(found[1])) {
                throw new EngineException("TaskTimedOut", "The task token is no longer pending");
            }
            StepContext c = steps.load(UUID.fromString(found[0]), null)
                    .orElseThrow(() -> new EngineException("InvalidToken", "The provided task token is not valid"));
            if ("WAITING_TOKEN".equals(c.status()) && token.equals(c.retryState().path("token").asText(null))) {
                jdbc.sql("UPDATE task_tokens SET status = :s WHERE token = :t").param("s", newStatus).param("t", token).update();
                transitions.applyInTx(c, outcome.apply(c));
            } else if ("IN_FLIGHT".equals(c.status())) {
                recordEarlyResult(c, token, early);
            } else {
                throw new EngineException("InvalidToken", "The provided task token is not valid");
            }
        });
    }

    private void recordEarlyResult(StepContext c, String token, ObjectNode early) {
        if (token.equals(c.retryState().path("earlyResult").path("token").asText(null))) {
            throw new EngineException("TaskTimedOut", "The task token was already resolved");
        }
        jdbc.sql("""
                        UPDATE step_jobs
                        SET retry_state = jsonb_set(retry_state, '{earlyResult}', CAST(:e AS jsonb)), updated_at = NOW()
                        WHERE id = :id AND status = 'IN_FLIGHT'
                        """)
                .param("e", Json.write(early)).param("id", c.jobId()).update();
    }
}
