package dev.statehelm.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.core.asl.MapState;
import dev.statehelm.core.asl.ParallelState;
import dev.statehelm.core.asl.TaskState;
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

    TransitionService(JdbcClient jdbc, TransactionTemplate tx, StepRepository steps, EventWriter events) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.steps = steps;
        this.events = events;
    }

    /** Applies {@code outcome} for step {@code c} in a single transaction. */
    void apply(StepContext c, Outcome outcome) {
        tx.executeWithoutResult(status -> applyInTx(c, outcome));
    }

    private void applyInTx(StepContext c, Outcome outcome) {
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
        switch (outcome) {
            case Outcome.Next n -> next(c, n);
            case Outcome.End e -> end(c, e);
            case Outcome.Fail f -> fail(c, f.error(), f.cause());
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
        finishExecution(c.executionArn(), "SUCCEEDED", e.output(), null, null);
    }

    private void fail(StepContext c, String error, String cause) {
        markDone(c);
        if (c.state() instanceof TaskState || c.state() instanceof ParallelState || c.state() instanceof MapState) {
            failedEvent(c, error, cause);
        }
        finishExecution(c.executionArn(), "FAILED", null, error, cause);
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
    }

    private static void requireOwned(int rows, StepContext c) {
        if (rows != 1) {
            throw new StaleStepException("Step " + c.jobId() + " is no longer owned by this worker");
        }
    }
}
