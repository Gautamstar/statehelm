package dev.statehelm.engine;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.targets.TaskInvoker;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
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

    public ExecutionEngine(DataSource dataSource, TaskInvoker invoker, EngineConfig config) {
        this.jdbc = JdbcClient.create(dataSource);
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.events = new EventWriter(jdbc);
        this.steps = new StepRepository(jdbc);
        StateExecutor executor = new StateExecutor(invoker, config);
        TransitionService transitions = new TransitionService(jdbc, tx, steps, events);
        this.runner = new StepRunner(new StepClaimRepository(jdbc), steps, executor, transitions, config);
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
        String input = inputJson == null || inputJson.isBlank() ? "{}" : inputJson;
        validateInput(input);
        try {
            return tx.execute(status -> insertExecution(stateMachineArn, name, input));
        } catch (DuplicateKeyException e) {
            throw new EngineException("ExecutionAlreadyExists", "Execution already exists: " + name);
        }
    }

    private StartedExecution insertExecution(String smArn, String name, String input) {
        UUID revision = jdbc.sql("""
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
        String arn = smArn.replace(":stateMachine:", ":execution:") + ":" + name;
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

    /** Looks up the current status of an execution. */
    public Optional<String> status(String executionArn) {
        return jdbc.sql("SELECT status FROM executions WHERE arn = :a").param("a", executionArn).query(String.class).optional();
    }

    @Override
    public void close() {
        runner.close();
    }
}
