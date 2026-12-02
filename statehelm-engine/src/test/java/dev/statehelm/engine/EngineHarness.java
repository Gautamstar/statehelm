package dev.statehelm.engine;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Test fixture: a clean database, one state machine and an engine with a fake invoker. */
final class EngineHarness implements AutoCloseable {

    static final String SM_ARN = "arn:aws:states:us-east-1:000000000000:stateMachine:test";

    final JdbcClient jdbc = TestDb.jdbc();
    final FakeInvoker invoker = new FakeInvoker();
    final ExecutionEngine engine;
    final EngineConfig config;
    private int counter;

    EngineHarness(String definitionJson) {
        this(definitionJson, EngineConfig.defaults().withWorkerId("test-worker"));
    }

    EngineHarness(String definitionJson, EngineConfig config) {
        TestDb.reset();
        this.config = config;
        UUID rev = UUID.randomUUID();
        jdbc.sql("INSERT INTO state_machines (arn, name, definition_json, role_arn) VALUES (:a, 'test', CAST(:d AS jsonb), 'role')")
                .param("a", SM_ARN).param("d", definitionJson).update();
        jdbc.sql("INSERT INTO state_machine_revisions (revision_id, state_machine_arn, definition_json) VALUES (:r, :a, CAST(:d AS jsonb))")
                .param("r", rev).param("a", SM_ARN).param("d", definitionJson).update();
        jdbc.sql("UPDATE state_machines SET current_revision_id = :r WHERE arn = :a").param("r", rev).param("a", SM_ARN).update();
        this.engine = new ExecutionEngine(TestDb.dataSource(), invoker, config);
    }

    String start(String inputJson) {
        return engine.startExecution(SM_ARN, "exec-" + (++counter), inputJson).executionArn();
    }

    /** Runs the runner until the execution leaves RUNNING or {@code timeout} passes. */
    String runToEnd(String arn, Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (!"RUNNING".equals(status(arn))) {
                return status(arn);
            }
            if (engine.runner().runOnce() == 0) {
                Thread.sleep(50);
            }
        }
        return status(arn);
    }

    String runToEnd(String arn) throws InterruptedException {
        return runToEnd(arn, Duration.ofSeconds(20));
    }

    String status(String arn) {
        return jdbc.sql("SELECT status FROM executions WHERE arn = :a").param("a", arn).query(String.class).single();
    }

    Map<String, Object> execution(String arn) {
        return jdbc.sql("SELECT status, output_json::text AS output, error, cause FROM executions WHERE arn = :a")
                .param("a", arn).query().singleRow();
    }

    List<String> eventTypes(String arn) {
        return jdbc.sql("SELECT type FROM execution_events WHERE execution_arn = :a ORDER BY event_id")
                .param("a", arn).query(String.class).list();
    }

    @Override
    public void close() {
        engine.close();
    }
}
