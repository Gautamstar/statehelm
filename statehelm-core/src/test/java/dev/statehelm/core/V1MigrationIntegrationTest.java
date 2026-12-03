package dev.statehelm.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class V1MigrationIntegrationTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("statehelm")
            .withUsername("statehelm")
            .withPassword("statehelm");

    private static JdbcClient jdbc;

    @BeforeAll
    static void migrateDatabase() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL(POSTGRES.getJdbcUrl());
        ds.setUser(POSTGRES.getUsername());
        ds.setPassword(POSTGRES.getPassword());

        Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .load()
                .migrate();

        jdbc = JdbcClient.create(ds);
    }

    @Test
    void allNineTablesAndRequiredIndexesExist() {
        List<String> tables = jdbc.sql("""
                        SELECT tablename
                        FROM pg_tables
                        WHERE schemaname = 'public'
                          AND tablename <> 'flyway_schema_history'
                        ORDER BY tablename
                        """)
                .query(String.class)
                .list();

        assertThat(tables).containsExactly(
                "execution_events",
                "executions",
                "join_barrier_results",
                "join_barriers",
                "resource_tags",
                "state_machine_revisions",
                "state_machines",
                "step_jobs",
                "task_tokens"
        );

        Map<String, String> indexes = jdbc.sql("""
                        SELECT indexname, indexdef
                        FROM pg_indexes
                        WHERE schemaname = 'public'
                        """)
                .query((rs, rowNum) -> Map.entry(rs.getString("indexname"), rs.getString("indexdef")))
                .list()
                .stream()
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));

        assertThat(indexes).containsKey("idx_step_jobs_pending");
        assertThat(indexes.get("idx_step_jobs_pending"))
                .containsIgnoringCase("WHERE (status = 'PENDING'::text)");

        assertThat(indexes).containsKey("idx_step_jobs_inflight_lease");
        assertThat(indexes.get("idx_step_jobs_inflight_lease"))
                .containsIgnoringCase("WHERE (status = 'IN_FLIGHT'::text)");

        assertThat(indexes).containsKey("idx_step_jobs_barrier");
        assertThat(indexes.get("idx_step_jobs_barrier"))
                .containsIgnoringCase("WHERE (barrier_id IS NOT NULL)");

        assertThat(indexes).doesNotContainKey("idx_task_tokens_deadlines");

        assertThat(indexes).containsKey("idx_task_tokens_timeout");
        assertThat(indexes.get("idx_task_tokens_timeout"))
                .containsIgnoringCase("status = 'PENDING'::text")
                .containsIgnoringCase("timeout_deadline IS NOT NULL");

        assertThat(indexes).containsKey("idx_task_tokens_heartbeat");
        assertThat(indexes.get("idx_task_tokens_heartbeat"))
                .containsIgnoringCase("status = 'PENDING'::text")
                .containsIgnoringCase("heartbeat_deadline IS NOT NULL");

        assertThat(indexes).containsKey("idx_executions_sm_started");
        assertThat(indexes.get("idx_executions_sm_started"))
                .containsIgnoringCase("(state_machine_arn, started_at DESC, arn DESC)");

        assertThat(indexes).containsKey("idx_executions_sm_status_started");
        assertThat(indexes.get("idx_executions_sm_status_started"))
                .containsIgnoringCase("(state_machine_arn, status, started_at DESC, arn DESC)");

        assertThat(indexes).containsKey("idx_sm_revisions_sm_created");
    }

    @Test
    void stateMachineRevisionsAndRestrictDeleteConstraintsWork() {
        FixtureExecution fixture = createStateMachineRevisionAndExecution();

        assertThatThrownBy(() -> jdbc.sql("""
                        UPDATE state_machines
                        SET current_revision_id = :missingRev
                        WHERE arn = :arn
                        """)
                .param("missingRev", UUID.randomUUID())
                .param("arn", fixture.smArn())
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);

        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO executions (arn, state_machine_arn, revision_id, name, status, input_json)
                        VALUES (:arn, :smArn, :revId, 'exec-bad', 'INVALID_STATUS', '{}'::jsonb)
                        """)
                .param("arn", fixture.execArn() + "-bad")
                .param("smArn", fixture.smArn())
                .param("revId", fixture.revisionId())
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);

        // M10: ON DELETE RESTRICT prevents deleting a state machine while executions/revisions exist
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM state_machines WHERE arn = :arn")
                .param("arn", fixture.smArn())
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);

        // H3: ON DELETE RESTRICT prevents deleting a revision referenced by an execution
        jdbc.sql("UPDATE state_machines SET current_revision_id = NULL WHERE arn = :arn")
                .param("arn", fixture.smArn())
                .update();
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM state_machine_revisions WHERE revision_id = :revId")
                .param("revId", fixture.revisionId())
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void stepJobsLeaseAndBarrierInvariantsAreEnforced() {
        FixtureExecution fixture = createStateMachineRevisionAndExecution();

        // IN_FLIGHT without lease_until must fail
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO step_jobs (execution_arn, state_name, input_json, status, lease_until)
                        VALUES (:execArn, 'TaskA', '{}'::jsonb, 'IN_FLIGHT', NULL)
                        """)
                .param("execArn", fixture.execArn())
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);

        // IN_FLIGHT with a valid lease_until succeeds and populates default bookkeeping JSONB
        UUID inFlightJobId = jdbc.sql("""
                        INSERT INTO step_jobs (execution_arn, state_name, input_json, status, lease_until)
                        VALUES (:execArn, 'TaskA', '{}'::jsonb, 'IN_FLIGHT', :leaseUntil)
                        RETURNING id
                        """)
                .param("execArn", fixture.execArn())
                .param("leaseUntil", OffsetDateTime.now().plusSeconds(30))
                .query(UUID.class)
                .single();
        assertThat(inFlightJobId).isNotNull();

        Map<String, Object> defaults = jdbc.sql("""
                        SELECT retry_state::text AS retry_state, context_json::text AS context_json
                        FROM step_jobs
                        WHERE id = :id
                        """)
                .param("id", inFlightJobId)
                .query()
                .singleRow();
        assertThat(defaults.get("retry_state")).isEqualTo("{}");
        assertThat(defaults.get("context_json")).isEqualTo("{}");

        // Clearing lease_until while IN_FLIGHT must also fail
        assertThatThrownBy(() -> jdbc.sql("""
                        UPDATE step_jobs SET lease_until = NULL WHERE id = :id
                        """)
                .param("id", inFlightJobId)
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);

        UUID barrierId = jdbc.sql("""
                        INSERT INTO join_barriers (execution_arn, parent_state_name, next_state_name, remaining_count)
                        VALUES (:execArn, 'ParallelState', 'AfterParallel', 2)
                        RETURNING id
                        """)
                .param("execArn", fixture.execArn())
                .query(UUID.class)
                .single();

        // barrier_id set with branch_index NULL must fail
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO step_jobs (execution_arn, barrier_id, branch_index, state_name, input_json)
                        VALUES (:execArn, :barrierId, NULL, 'BranchStep', '{}'::jsonb)
                        """)
                .param("execArn", fixture.execArn())
                .param("barrierId", barrierId)
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);

        // barrier_id NULL with branch_index set must fail
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO step_jobs (execution_arn, barrier_id, branch_index, state_name, input_json)
                        VALUES (:execArn, NULL, 0, 'BranchStep', '{}'::jsonb)
                        """)
                .param("execArn", fixture.execArn())
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);

        // negative branch_index must fail
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO step_jobs (execution_arn, barrier_id, branch_index, state_name, input_json)
                        VALUES (:execArn, :barrierId, -1, 'BranchStep', '{}'::jsonb)
                        """)
                .param("execArn", fixture.execArn())
                .param("barrierId", barrierId)
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);

        // both barrier_id and non-negative branch_index set succeeds
        UUID branchJobId = jdbc.sql("""
                        INSERT INTO step_jobs (execution_arn, barrier_id, branch_index, state_name, input_json)
                        VALUES (:execArn, :barrierId, 0, 'BranchStep0', '{}'::jsonb)
                        RETURNING id
                        """)
                .param("execArn", fixture.execArn())
                .param("barrierId", barrierId)
                .query(UUID.class)
                .single();
        assertThat(branchJobId).isNotNull();

        jdbc.sql("""
                        INSERT INTO task_tokens (token, step_job_id, execution_arn, status)
                        VALUES (:token, :jobId, :execArn, 'PENDING')
                        """)
                .param("token", "tok-" + UUID.randomUUID())
                .param("jobId", branchJobId)
                .param("execArn", fixture.execArn())
                .update();
    }

    @Test
    void atomicNextEventIdAllocationIsSequentialAndThreadSafe() throws Exception {
        FixtureExecution fixture = createStateMachineRevisionAndExecution();

        Integer first = allocateNextEventId(fixture.execArn());
        Integer second = allocateNextEventId(fixture.execArn());
        assertThat(first).isEqualTo(1);
        assertThat(second).isEqualTo(2);

        int concurrentAllocations = 8;
        List<Integer> allocated = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(concurrentAllocations)) {
            List<Callable<Integer>> tasks = new ArrayList<>();
            for (int i = 0; i < concurrentAllocations; i++) {
                tasks.add(() -> allocateNextEventId(fixture.execArn()));
            }
            for (Future<Integer> future : pool.invokeAll(tasks)) {
                allocated.add(future.get());
            }
        }

        assertThat(allocated).containsExactlyInAnyOrder(3, 4, 5, 6, 7, 8, 9, 10);

        assertThatThrownBy(() -> jdbc.sql("""
                        UPDATE executions SET next_event_id = 0 WHERE arn = :arn
                        """)
                .param("arn", fixture.execArn())
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void idempotentBarrierCompletionPreventsDuplicateDecrementOnRedelivery() {
        FixtureExecution fixture = createStateMachineRevisionAndExecution();

        UUID barrierId = jdbc.sql("""
                        INSERT INTO join_barriers (execution_arn, parent_state_name, next_state_name, remaining_count)
                        VALUES (:execArn, 'FanOut', 'AfterFanOut', 2)
                        RETURNING id
                        """)
                .param("execArn", fixture.execArn())
                .query(UUID.class)
                .single();

        // Branch 0 completes first time -> decrements remaining_count from 2 to 1
        Optional<Integer> firstDeliveryBranch0 = completeBarrierBranchIdempotently(barrierId, 0, "{\"b\":0}");
        assertThat(firstDeliveryBranch0).contains(1);

        // Duplicate redelivery of branch 0 -> ON CONFLICT DO NOTHING prevents double-decrement!
        Optional<Integer> duplicateDeliveryBranch0 = completeBarrierBranchIdempotently(barrierId, 0, "{\"b\":0}");
        assertThat(duplicateDeliveryBranch0).isEmpty();

        Integer remainingAfterDuplicate = jdbc.sql("""
                        SELECT remaining_count FROM join_barriers WHERE id = :id
                        """)
                .param("id", barrierId)
                .query(Integer.class)
                .single();
        assertThat(remainingAfterDuplicate).isEqualTo(1);

        // Branch 1 completes -> decrements remaining_count from 1 to 0 and marks COMPLETED
        Optional<Integer> firstDeliveryBranch1 = completeBarrierBranchIdempotently(barrierId, 1, "{\"b\":1}");
        assertThat(firstDeliveryBranch1).contains(0);

        String finalStatus = jdbc.sql("SELECT status FROM join_barriers WHERE id = :id")
                .param("id", barrierId)
                .query(String.class)
                .single();
        assertThat(finalStatus).isEqualTo("COMPLETED");

        List<Integer> orderedBranchValues = jdbc.sql("""
                        SELECT (result_json ->> 'b')::int
                        FROM join_barrier_results
                        WHERE barrier_id = :barrierId
                        ORDER BY branch_index ASC
                        """)
                .param("barrierId", barrierId)
                .query(Integer.class)
                .list();
        assertThat(orderedBranchValues).containsExactly(0, 1);

        // Direct decrement below 0 still violates CHECK (remaining_count >= 0)
        assertThatThrownBy(() -> jdbc.sql("""
                        UPDATE join_barriers
                        SET remaining_count = remaining_count - 1
                        WHERE id = :id
                        """)
                .param("id", barrierId)
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private Integer allocateNextEventId(String execArn) {
        return jdbc.sql("""
                        UPDATE executions
                        SET next_event_id = next_event_id + 1
                        WHERE arn = :arn
                        RETURNING next_event_id - 1
                        """)
                .param("arn", execArn)
                .query(Integer.class)
                .single();
    }

    private Optional<Integer> completeBarrierBranchIdempotently(
            UUID barrierId, int branchIndex, String resultJson) {
        return jdbc.sql("""
                        WITH inserted AS (
                            INSERT INTO join_barrier_results (barrier_id, branch_index, result_json)
                            VALUES (:barrierId, :branchIndex, CAST(:resultJson AS jsonb))
                            ON CONFLICT (barrier_id, branch_index) DO NOTHING
                            RETURNING 1
                        )
                        UPDATE join_barriers
                        SET remaining_count = remaining_count - 1,
                            status = CASE WHEN remaining_count - 1 = 0 THEN 'COMPLETED' ELSE status END
                        WHERE id = :barrierId
                          AND EXISTS (SELECT 1 FROM inserted)
                        RETURNING remaining_count
                        """)
                .param("barrierId", barrierId)
                .param("branchIndex", branchIndex)
                .param("resultJson", resultJson)
                .query(Integer.class)
                .optional();
    }

    private FixtureExecution createStateMachineRevisionAndExecution() {
        String suffix = UUID.randomUUID().toString();
        String smArn = "arn:aws:states:us-east-1:000000000000:stateMachine:test-flow-" + suffix;
        String execArn = "arn:aws:states:us-east-1:000000000000:execution:test-flow:exec-" + suffix;
        String definition = "{\"StartAt\":\"Done\",\"States\":{\"Done\":{\"Type\":\"Succeed\"}}}";

        jdbc.sql("""
                        INSERT INTO state_machines (arn, name, definition_json, role_arn, type, status)
                        VALUES (:arn, :name, CAST(:def AS jsonb),
                                'arn:aws:iam::000000000000:role/TestRole', 'STANDARD', 'ACTIVE')
                        """)
                .param("arn", smArn)
                .param("name", "test-flow-" + suffix)
                .param("def", definition)
                .update();

        UUID revisionId = jdbc.sql("""
                        INSERT INTO state_machine_revisions (state_machine_arn, definition_json)
                        VALUES (:smArn, CAST(:def AS jsonb))
                        RETURNING revision_id
                        """)
                .param("smArn", smArn)
                .param("def", definition)
                .query(UUID.class)
                .single();

        jdbc.sql("""
                        UPDATE state_machines
                        SET current_revision_id = :revId
                        WHERE arn = :arn
                        """)
                .param("revId", revisionId)
                .param("arn", smArn)
                .update();

        jdbc.sql("""
                        INSERT INTO executions (arn, state_machine_arn, revision_id, name, status, input_json)
                        VALUES (:arn, :smArn, :revId, 'exec-1', 'RUNNING', '{"k":1}'::jsonb)
                        """)
                .param("arn", execArn)
                .param("smArn", smArn)
                .param("revId", revisionId)
                .update();

        return new FixtureExecution(smArn, revisionId, execArn);
    }

    private record FixtureExecution(String smArn, UUID revisionId, String execArn) {}
}
