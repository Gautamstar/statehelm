package dev.statehelm.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.core.asl.MapState;
import dev.statehelm.core.asl.ParallelState;
import dev.statehelm.core.asl.TaskState;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Applies an {@link Outcome} to the database. Each call is ONE transaction that writes the history
 * events, settles the current step job and creates the follow-up work, so a crash can never leave an
 * execution half advanced. Every job update is guarded by the status and attempt the step was loaded
 * with: a worker that lost its lease changes nothing and its transaction rolls back.
 */
final class TransitionService {

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final StepRepository steps;
    private final EventWriter events;
    private final StateExecutor executor;
    private final TaskTokenRepository tokens;

    TransitionService(JdbcClient jdbc, TransactionTemplate tx, StepRepository steps, EventWriter events,
            StateExecutor executor) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.steps = steps;
        this.events = events;
        this.executor = executor;
        this.tokens = new TaskTokenRepository(jdbc);
    }

    /** Applies {@code outcome} for step {@code c} in a single transaction. */
    void apply(StepContext c, Outcome outcome) {
        tx.executeWithoutResult(status -> applyInTx(c, outcome));
    }

    void applyInTx(StepContext c, Outcome outcome) {
        String execStatus = jdbc.sql("SELECT status FROM executions WHERE arn = :a FOR UPDATE")
                .param("a", c.executionArn())
                .query(String.class)
                .single();
        if (!"RUNNING".equals(execStatus)) {
            jdbc.sql("UPDATE step_jobs SET status = 'DONE', lease_until = NULL WHERE id = :id AND status <> 'DONE'")
                    .param("id", c.jobId())
                    .update();
            return;
        }
        if (!c.retryState().path("entered").asBoolean(false)) {
            ObjectNode d = Json.MAPPER.createObjectNode();
            d.put("name", c.stateName());
            d.set("input", c.input());
            events.append(c.executionArn(), c.state().type() + "StateEntered", d);
        }
        dispatch(c, outcome);
    }

    private void dispatch(StepContext c, Outcome outcome) {
        switch (outcome) {
            case Outcome.Next n -> next(c, n);
            case Outcome.End e -> end(c, e);
            case Outcome.Fail f -> fail(c, f.error(), f.cause());
            case Outcome.Defer d -> defer(c, d);
            case Outcome.AwaitToken t -> awaitToken(c, t);
            case Outcome.Fork f -> fork(c, f);
            default -> throw new IllegalStateException("Unsupported outcome " + outcome);
        }
    }

    private void next(StepContext c, Outcome.Next n) {
        markDone(c);
        if (n.caught() != null) {
            failedEvent(c, n.caught().error(), n.caught().cause());
        }
        exitedEvent(c, n.output());
        steps.insertNext(c, n.state(), n.output());
    }

    private void end(StepContext c, Outcome.End e) {
        markDone(c);
        exitedEvent(c, e.output());
        if (c.barrierId() == null) {
            finishExecution(c.executionArn(), "SUCCEEDED", e.output(), null, null);
        } else {
            completeBranch(c, e.output());
        }
    }

    private void fail(StepContext c, String error, String cause) {
        markDone(c);
        if (c.state() instanceof TaskState || c.state() instanceof ParallelState || c.state() instanceof MapState) {
            failedEvent(c, error, cause);
        }
        if (c.barrierId() == null) {
            finishExecution(c.executionArn(), "FAILED", null, error, cause);
        } else {
            failBranch(c, error, cause);
        }
    }

    /** Starts the branches of a Parallel or Map state behind a new join barrier. */
    private void fork(StepContext c, Outcome.Fork f) {
        UUID barrier = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO join_barriers (id, execution_arn, parent_state_name, next_state_name, remaining_count)
                        VALUES (:id, :a, :p, :n, :r)
                        """)
                .param("id", barrier)
                .param("a", c.executionArn())
                .param("p", c.stateName())
                .param("n", f.nextState())
                .param("r", f.branches().size())
                .update();
        ObjectNode rs = withEntered(c, c.retryState().deepCopy());
        rs.put("barrierId", barrier.toString());
        parkAsWaiting(c, rs);
        for (Outcome.BranchSpec b : f.branches()) {
            boolean parked = f.maxConcurrency() > 0 && b.index() >= f.maxConcurrency();
            steps.insertJob(c.executionArn(), barrier + ":" + b.index(), barrier, b.index(), b.startAt(), b.input(),
                    b.contextJson(), parked ? "WAITING_TOKEN" : "PENDING", parked ? "{\"parked\":true}" : "{}");
        }
        if (f.branches().isEmpty()) {
            finishBarrier(barrier, c.jobId(), Json.MAPPER.createArrayNode());
        }
    }

    /**
     * Records a finished branch. The row-locking decrement serializes finishers, so exactly one of
     * them sees the counter reach zero and advances the parent state.
     */
    private void completeBranch(StepContext c, JsonNode output) {
        jdbc.sql("""
                        INSERT INTO join_barrier_results (barrier_id, branch_index, result_json)
                        VALUES (:b, :i, CAST(:r AS jsonb)) ON CONFLICT DO NOTHING
                        """)
                .param("b", c.barrierId())
                .param("i", c.branchIndex())
                .param("r", Json.write(output))
                .update();
        Integer remaining = jdbc.sql("""
                        UPDATE join_barriers SET remaining_count = remaining_count - 1
                        WHERE id = :b AND status = 'OPEN' AND remaining_count > 0
                        RETURNING remaining_count
                        """)
                .param("b", c.barrierId())
                .query(Integer.class)
                .optional()
                .orElse(null);
        if (remaining == null) {
            return;
        }
        if (remaining == 0) {
            UUID parent = findParent(c.executionArn(), c.barrierId());
            ArrayNode results = Json.MAPPER.createArrayNode();
            jdbc.sql("SELECT result_json::text FROM join_barrier_results WHERE barrier_id = :b ORDER BY branch_index")
                    .param("b", c.barrierId()).query(String.class).list().forEach(r -> results.add(Json.parse(r)));
            finishBarrier(c.barrierId(), parent, results);
        } else {
            promoteParked(c.barrierId());
        }
    }

    /** Marks the barrier COMPLETED and advances the parent state with the collected results. */
    private void finishBarrier(UUID barrier, UUID parentJobId, ArrayNode results) {
        jdbc.sql("UPDATE join_barriers SET status = 'COMPLETED' WHERE id = :b").param("b", barrier).update();
        StepContext parent = steps.load(parentJobId, null).orElseThrow();
        applyInTx(parent, executor.finishFork(parent, results));
    }

    /** A branch failed for good: cancel its siblings and let the parent's Retry or Catch decide. */
    private void failBranch(StepContext c, String error, String cause) {
        int rows = jdbc.sql("UPDATE join_barriers SET status = 'FAILED' WHERE id = :b AND status = 'OPEN'")
                .param("b", c.barrierId()).update();
        if (rows == 0) {
            return;
        }
        cancelBarrierJobs(c.barrierId());
        StepContext parent = steps.load(findParent(c.executionArn(), c.barrierId()), null).orElseThrow();
        applyInTx(parent, executor.onError(parent, error, cause));
    }

    /** Marks every unfinished job of the barrier (and of barriers nested below it) DONE. */
    private void cancelBarrierJobs(UUID barrier) {
        List<String> nested = jdbc.sql("""
                        UPDATE step_jobs SET status = 'DONE', lease_until = NULL, updated_at = NOW()
                        WHERE barrier_id = :b AND status <> 'DONE'
                        RETURNING retry_state->>'barrierId'
                        """)
                .param("b", barrier)
                .query((rs, n) -> rs.getString(1))
                .list();
        for (String id : nested) {
            if (id != null) {
                jdbc.sql("UPDATE join_barriers SET status = 'FAILED' WHERE id = :b AND status = 'OPEN'")
                        .param("b", UUID.fromString(id)).update();
                cancelBarrierJobs(UUID.fromString(id));
            }
        }
    }

    private UUID findParent(String executionArn, UUID barrier) {
        return jdbc.sql("SELECT id FROM step_jobs WHERE execution_arn = :a AND retry_state->>'barrierId' = :b")
                .param("a", executionArn)
                .param("b", barrier.toString())
                .query(UUID.class)
                .single();
    }

    /** Releases the next Map item that was held back by MaxConcurrency. */
    private void promoteParked(UUID barrier) {
        jdbc.sql("""
                        UPDATE step_jobs
                        SET status = 'PENDING', retry_state = retry_state - 'parked', available_at = NOW(), updated_at = NOW()
                        WHERE id = (SELECT id FROM step_jobs
                                    WHERE barrier_id = :b AND status = 'WAITING_TOKEN' AND retry_state->>'parked' = 'true'
                                    ORDER BY branch_index LIMIT 1 FOR UPDATE SKIP LOCKED)
                        """)
                .param("b", barrier)
                .update();
    }

    /** Puts the step back to PENDING for later: a durable Wait or a Retry backoff. */
    private void defer(StepContext c, Outcome.Defer d) {
        ObjectNode rs = withEntered(c, d.retryState());
        rs.remove("barrierId");
        rs.put("baseAttempt", c.attempt()); // progress was made: the poison-step claim count restarts here
        int rows = jdbc.sql("""
                        UPDATE step_jobs
                        SET status = 'PENDING', available_at = :at, lease_until = NULL, worker_id = NULL,
                            retry_state = CAST(:rs AS jsonb), updated_at = NOW()
                        WHERE id = :id AND status = :st AND attempt = :att
                        """)
                .param("at", Timestamp.from(d.availableAt()))
                .param("rs", Json.write(rs))
                .param("id", c.jobId())
                .param("st", c.status())
                .param("att", c.attempt())
                .update();
        requireOwned(rows, c);
        tokens.supersede(c.jobId());
        if (d.retried() != null) {
            failedEvent(c, d.retried().error(), d.retried().cause());
        }
    }

    /** Parks the step as WAITING_TOKEN until SendTaskSuccess or SendTaskFailure resolves the token. */
    private void awaitToken(StepContext c, Outcome.AwaitToken t) {
        JsonNode early = earlyResult(c, t.token());
        if (early != null) {
            boolean success = "success".equals(early.path("kind").asText());
            jdbc.sql("UPDATE task_tokens SET status = :s WHERE token = :t")
                    .param("s", success ? "SUCCEEDED" : "FAILED").param("t", t.token()).update();
            dispatch(c, success
                    ? executor.finishTask(c, t.token(), early.path("output"))
                    : executor.onError(c, early.path("error").asText(), early.path("cause").asText()));
            return;
        }
        ObjectNode rs = withEntered(c, c.retryState().deepCopy());
        rs.put("token", t.token());
        parkAsWaiting(c, rs);
    }

    /** A callback that arrived while the step was still invoking its target, recorded by the engine. */
    private JsonNode earlyResult(StepContext c, String token) {
        String json = jdbc.sql("SELECT retry_state->'earlyResult' FROM step_jobs WHERE id = :id AND status = :st AND attempt = :att")
                .param("id", c.jobId()).param("st", c.status()).param("att", c.attempt())
                .query(String.class).optional().orElse(null);
        if (json == null) {
            return null;
        }
        JsonNode early = Json.parse(json);
        return token.equals(early.path("token").asText(null)) ? early : null;
    }

    private void parkAsWaiting(StepContext c, ObjectNode retryState) {
        int rows = jdbc.sql("""
                        UPDATE step_jobs
                        SET status = 'WAITING_TOKEN', lease_until = NULL, worker_id = NULL,
                            retry_state = CAST(:rs AS jsonb), updated_at = NOW()
                        WHERE id = :id AND status = :st AND attempt = :att
                        """)
                .param("rs", Json.write(retryState))
                .param("id", c.jobId())
                .param("st", c.status())
                .param("att", c.attempt())
                .update();
        requireOwned(rows, c);
    }

    private static ObjectNode withEntered(StepContext c, ObjectNode retryState) {
        retryState.put("entered", true);
        retryState.put("enteredAt", c.aslContext().state().enteredTime().toString());
        return retryState;
    }

    private void finishExecution(String arn, String status, JsonNode output, String error, String cause) {
        jdbc.sql("""
                        UPDATE executions
                        SET status = :s, output_json = CAST(:o AS jsonb), error = :e, cause = :c, stopped_at = NOW()
                        WHERE arn = :a
                        """)
                .param("s", status)
                .param("o", output == null ? null : Json.write(output))
                .param("e", error)
                .param("c", cause)
                .param("a", arn)
                .update();
        ObjectNode d = Json.MAPPER.createObjectNode();
        if ("SUCCEEDED".equals(status)) {
            d.set("output", output);
        } else {
            d.put("error", error);
            d.put("cause", cause);
        }
        events.append(arn, "SUCCEEDED".equals(status) ? "ExecutionSucceeded" : "ExecutionFailed", d);
    }

    private void failedEvent(StepContext c, String error, String cause) {
        ObjectNode d = Json.MAPPER.createObjectNode();
        d.put("name", c.stateName());
        if (c.state() instanceof TaskState task) {
            d.put("resource", task.resource());
        }
        d.put("error", error);
        d.put("cause", cause);
        events.append(c.executionArn(), c.state().type() + "Failed", d);
    }

    private void exitedEvent(StepContext c, JsonNode output) {
        ObjectNode d = Json.MAPPER.createObjectNode();
        d.put("name", c.stateName());
        d.set("output", output);
        events.append(c.executionArn(), c.state().type() + "StateExited", d);
    }

    /** Marks the step DONE, or aborts the transaction when the caller no longer owns it. */
    private void markDone(StepContext c) {
        int rows = jdbc.sql("""
                        UPDATE step_jobs SET status = 'DONE', lease_until = NULL, updated_at = NOW()
                        WHERE id = :id AND status = :st AND attempt = :att
                        """)
                .param("id", c.jobId())
                .param("st", c.status())
                .param("att", c.attempt())
                .update();
        requireOwned(rows, c);
        tokens.supersede(c.jobId());
    }

    private static void requireOwned(int rows, StepContext c) {
        if (rows != 1) {
            throw new StaleStepException("Step " + c.jobId() + " is no longer owned by this worker");
        }
    }
}
