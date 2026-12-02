package dev.statehelm.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.asl.RetryPolicy;
import dev.statehelm.targets.TaskInvoker;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Public entry point of the durable engine. Wires the runner and reaper and exposes the operations
 * the API module calls. All state lives in PostgreSQL, so any number of replicas can run this class
 * against the same database.
 */
public final class ExecutionEngine implements AutoCloseable {

    /** Handle for a started execution. */
    public record StartedExecution(String executionArn, java.time.Instant startDate) {}

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final EventWriter events;
    private final StepRepository steps;
    private final StepRunner runner;
    private final LeaseReaper reaper;
    private final StateExecutor executor;
    private final TransitionService transitions;
    private final TokenTimeoutSweeper tokenSweeper;
    private final TaskTokenRepository tokenRepo;
    private final ExecutionTerminator terminator;
    private final ExecutionTimeoutSweeper executionSweeper;

    public ExecutionEngine(DataSource dataSource, TaskInvoker invoker, EngineConfig config) {
        this.jdbc = JdbcClient.create(dataSource);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.events = new EventWriter(jdbc);
        this.steps = new StepRepository(jdbc);
        this.tokenRepo = new TaskTokenRepository(jdbc);
        this.executor = new StateExecutor(invoker, config, this.tokenRepo, new RetryPolicy());
        this.transitions = new TransitionService(jdbc, tx, steps, events, executor);
        this.tokenSweeper = new TokenTimeoutSweeper(jdbc, tx, steps, executor, transitions);
        this.terminator = new ExecutionTerminator(jdbc, events);
        this.executionSweeper = new ExecutionTimeoutSweeper(jdbc, tx, terminator);
        this.reaper = new LeaseReaper(jdbc, config, tokenSweeper, executionSweeper);
        this.runner = new StepRunner(new StepClaimRepository(jdbc), steps, executor, transitions, config);
    }

    /** The lease reaper, for starting it or driving it manually in tests. */
    public LeaseReaper reaper() {
        return reaper;
    }

    /** Times out overdue task tokens once (the reaper does this on its schedule); returns how many timed out. */
    public int sweepTokenTimeouts() {
        return tokenSweeper.sweep();
    }

    /** Times out executions past their state machine {@code TimeoutSeconds} once; returns how many timed out. */
    public int sweepExecutionTimeouts() {
        return executionSweeper.sweep();
    }

    /** Starts the step runner loop and the lease reaper. */
    public void start() {
        runner.start();
        reaper.start();
    }

    /** The step runner, for starting and stopping the loop or driving it manually in tests. */
    public StepRunner runner() {
        return runner;
    }

    /**
     * Starts an execution of the state machine's current revision: writes the execution row, the
     * {@code ExecutionStarted} event and the first step job in one transaction.
     *
     * @throws EngineException {@code StateMachineDoesNotExist}, {@code InvalidExecutionInput} or
     *     {@code ExecutionAlreadyExists}
     */
    public StartedExecution startExecution(String stateMachineArn, String name, String inputJson) {
        return startExecution(stateMachineArn, name, inputJson, null, null);
    }

    /**
     * Like {@link #startExecution(String, String, String)} but pins the revision and execution ARN the
     * caller already validated, so a concurrent UpdateStateMachine cannot change which revision runs.
     * A null {@code revisionId} or {@code executionArn} falls back to the current revision or derived ARN.
     */
    public StartedExecution startExecution(String stateMachineArn, String name, String inputJson, UUID revisionId,
            String executionArn) {
        String input = inputJson == null || inputJson.isBlank() ? "{}" : inputJson;
        validateInput(input);
        try {
            return tx.execute(status -> insertExecution(stateMachineArn, name, input, revisionId, executionArn));
        } catch (DuplicateKeyException e) {
            throw new EngineException("ExecutionAlreadyExists", "Execution already exists: " + name);
        } catch (DataIntegrityViolationException e) {
            throw new EngineException("StateMachineDoesNotExist", "State machine or revision does not exist: " + stateMachineArn);
        }
    }

    private StartedExecution insertExecution(String smArn, String name, String input, UUID pinnedRevision,
            String pinnedArn) {
        UUID revision = pinnedRevision != null ? pinnedRevision : jdbc.sql("""
                        SELECT COALESCE(sm.current_revision_id,
                                        (SELECT r.revision_id FROM state_machine_revisions r
                                         WHERE r.state_machine_arn = sm.arn ORDER BY r.created_at DESC LIMIT 1))
                        FROM state_machines sm WHERE sm.arn = :a
                        """)
                .param("a", smArn)
                .query(UUID.class)
                .optional()
                .orElseThrow(() -> new EngineException("StateMachineDoesNotExist", "State machine does not exist: " + smArn));
        String startAt = steps.startState(revision);
        String arn = pinnedArn != null ? pinnedArn : smArn.replace(":stateMachine:", ":execution:") + ":" + name;
        java.time.Instant started = jdbc.sql("""
                        INSERT INTO executions (arn, state_machine_arn, revision_id, name, input_json)
                        VALUES (:arn, :sm, :rev, :name, CAST(:in AS jsonb))
                        RETURNING started_at
                        """)
                .param("arn", arn)
                .param("sm", smArn)
                .param("rev", revision)
                .param("name", name)
                .param("in", input)
                .query((rs, n) -> rs.getTimestamp("started_at").toInstant())
                .single();
        ObjectNode details = Json.MAPPER.createObjectNode();
        details.set("input", Json.parse(input));
        events.append(arn, "ExecutionStarted", details);
        steps.insertJob(arn, "root", null, null, startAt, Json.parse(input), Json.MAPPER.createObjectNode(), "PENDING", "{}");
        return new StartedExecution(arn, started);
    }

    private static void validateInput(String input) {
        try {
            Json.parse(input);
        } catch (IllegalArgumentException e) {
            throw new EngineException("InvalidExecutionInput", e.getMessage());
        }
    }

    /** Completes a {@code .waitForTaskToken} task successfully with {@code outputJson}. */
    public void sendTaskSuccess(String token, String outputJson) {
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
    public void sendTaskHeartbeat(String token) {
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
    public void sendTaskFailure(String token, String error, String cause) {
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
    private void resolveToken(String token, String newStatus, java.util.function.Function<StepContext, Outcome> outcome,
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

    /**
     * Aborts a RUNNING execution: marks it ABORTED, writes {@code ExecutionAborted} and cancels every
     * unfinished step and open barrier. A no-op for an execution that already finished.
     *
     * @return the stop time
     * @throws EngineException {@code ExecutionDoesNotExist}
     */
    public java.time.Instant stopExecution(String executionArn, String error, String cause) {
        return tx.execute(status -> {
            String current = jdbc.sql("SELECT status FROM executions WHERE arn = :a FOR UPDATE")
                    .param("a", executionArn).query(String.class).optional()
                    .orElseThrow(() -> new EngineException("ExecutionDoesNotExist", "Execution does not exist: " + executionArn));
            if (!"RUNNING".equals(current)) {
                return jdbc.sql("SELECT stopped_at FROM executions WHERE arn = :a")
                        .param("a", executionArn).query((rs, n) -> rs.getTimestamp(1).toInstant()).single();
            }
            return terminator.cancel(executionArn, "ABORTED", "ExecutionAborted", error, cause);
        });
    }

    /** A snapshot of an execution row. */
    public record ExecutionResult(String executionArn, String stateMachineArn, String name, String status,
            java.time.Instant startDate, java.time.Instant stopDate, String input, String output, String error,
            String cause) {}

    /** Reads an execution row. */
    public Optional<ExecutionResult> describeExecution(String executionArn) {
        return jdbc.sql("""
                        SELECT arn, state_machine_arn, name, status, started_at, stopped_at, input_json::text,
                               output_json::text, error, cause FROM executions WHERE arn = :a
                        """)
                .param("a", executionArn)
                .query((rs, n) -> new ExecutionResult(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getTimestamp(5).toInstant(), rs.getTimestamp(6) == null ? null : rs.getTimestamp(6).toInstant(),
                        rs.getString(7), rs.getString(8), rs.getString(9), rs.getString(10)))
                .optional();
    }

    private static final java.time.Duration SYNC_MAX_WAIT = java.time.Duration.ofMinutes(5);

    /**
     * Waits until the execution is terminal, polling its row. The wait is bounded by the state machine's
     * {@code TimeoutSeconds} (or five minutes); past the bound a still RUNNING execution is timed out.
     *
     * @throws EngineException {@code ExecutionDoesNotExist}
     */
    public ExecutionResult awaitCompletion(String executionArn) throws InterruptedException {
        java.time.Duration bound = jdbc.sql("""
                        SELECT (r.definition_json->>'TimeoutSeconds')::bigint FROM executions e
                        JOIN state_machine_revisions r ON r.revision_id = e.revision_id WHERE e.arn = :a
                        """)
                .param("a", executionArn).query(Long.class).optional()
                .map(java.time.Duration::ofSeconds).orElse(SYNC_MAX_WAIT);
        long deadline = System.nanoTime() + bound.toNanos();
        while (true) {
            ExecutionResult r = describeExecution(executionArn)
                    .orElseThrow(() -> new EngineException("ExecutionDoesNotExist", "Execution does not exist: " + executionArn));
            if (!"RUNNING".equals(r.status())) {
                return r;
            }
            if (System.nanoTime() >= deadline) {
                executionSweeper.forceTimeOut(executionArn, "Synchronous execution timed out after " + bound.toSeconds() + "s");
                return describeExecution(executionArn).orElse(r);
            }
            Thread.sleep(20);
        }
    }

    /** Looks up the current status of an execution. */
    public Optional<String> status(String executionArn) {
        return jdbc.sql("SELECT status FROM executions WHERE arn = :a").param("a", executionArn).query(String.class).optional();
    }

    @Override
    public void close() {
        reaper.close();
        runner.close();
    }
}
