package dev.statehelm.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.UUID;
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
    void allSixCoreTablesAndPartialIndexesExist() {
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
                "join_barriers",
                "state_machines",
                "step_jobs",
                "task_tokens"
        );

        Map<String, String> stepJobIndexes = jdbc.sql("""
                        SELECT indexname, indexdef
                        FROM pg_indexes
                        WHERE schemaname = 'public' AND tablename = 'step_jobs'
                        """)
                .query((rs, rowNum) -> Map.entry(rs.getString("indexname"), rs.getString("indexdef")))
                .list()
                .stream()
                .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));

        assertThat(stepJobIndexes).containsKey("idx_step_jobs_pending");
        assertThat(stepJobIndexes.get("idx_step_jobs_pending"))
                .containsIgnoringCase("WHERE (status = 'PENDING'::text)");

        assertThat(stepJobIndexes).containsKey("idx_step_jobs_inflight_lease");
        assertThat(stepJobIndexes.get("idx_step_jobs_inflight_lease"))
                .containsIgnoringCase("WHERE (status = 'IN_FLIGHT'::text)");
    }

    @Test
    void constraintsAndAtomicJoinBarrierDecrementWorkAsDesigned() {
        String smArn = "arn:aws:states:us-east-1:000000000000:stateMachine:test-flow-" + UUID.randomUUID();
        String execArn = "arn:aws:states:us-east-1:000000000000:execution:test-flow:exec-" + UUID.randomUUID();

        jdbc.sql("""
                        INSERT INTO state_machines (arn, name, definition_json, role_arn, type, status)
                        VALUES (:arn, :name, '{"StartAt":"Done","States":{"Done":{"Type":"Succeed"}}}'::jsonb,
                                'arn:aws:iam::000000000000:role/TestRole', 'STANDARD', 'ACTIVE')
                        """)
                .param("arn", smArn)
                .param("name", "test-flow-" + UUID.randomUUID())
                .update();

        jdbc.sql("""
                        INSERT INTO executions (arn, state_machine_arn, name, status, input_json)
                        VALUES (:arn, :smArn, 'exec-1', 'RUNNING', '{"k":1}'::jsonb)
                        """)
                .param("arn", execArn)
                .param("smArn", smArn)
                .update();

        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO executions (arn, state_machine_arn, name, status, input_json)
                        VALUES (:arn, :smArn, 'exec-bad', 'INVALID_STATUS', '{}'::jsonb)
                        """)
                .param("arn", execArn + "-bad")
                .param("smArn", smArn)
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);

        UUID stepJobId = jdbc.sql("""
                        INSERT INTO step_jobs (execution_arn, state_name, input_json, status)
                        VALUES (:execArn, 'ParallelStep', '{}'::jsonb, 'PENDING')
                        RETURNING id
                        """)
                .param("execArn", execArn)
                .query(UUID.class)
                .single();
        assertThat(stepJobId).isNotNull();

        jdbc.sql("""
                        INSERT INTO task_tokens (token, step_job_id, execution_arn, status)
                        VALUES (:token, :jobId, :execArn, 'PENDING')
                        """)
                .param("token", "tok-" + UUID.randomUUID())
                .param("jobId", stepJobId)
                .param("execArn", execArn)
                .update();

        UUID barrierId = jdbc.sql("""
                        INSERT INTO join_barriers (execution_arn, parent_state_name, next_state_name, remaining_count)
                        VALUES (:execArn, 'FanOut', 'AfterFanOut', 2)
                        RETURNING id
                        """)
                .param("execArn", execArn)
                .query(UUID.class)
                .single();

        Integer first = jdbc.sql("""
                        UPDATE join_barriers
                        SET remaining_count = remaining_count - 1
                        WHERE id = :id
                        RETURNING remaining_count
                        """)
                .param("id", barrierId)
                .query(Integer.class)
                .single();
        Integer second = jdbc.sql("""
                        UPDATE join_barriers
                        SET remaining_count = remaining_count - 1
                        WHERE id = :id
                        RETURNING remaining_count
                        """)
                .param("id", barrierId)
                .query(Integer.class)
                .single();

        assertThat(first).isEqualTo(1);
        assertThat(second).isEqualTo(0);

        assertThatThrownBy(() -> jdbc.sql("""
                        UPDATE join_barriers
                        SET remaining_count = remaining_count - 1
                        WHERE id = :id
                        """)
                .param("id", barrierId)
                .update())
                .isInstanceOf(DataIntegrityViolationException.class);
    }
}
