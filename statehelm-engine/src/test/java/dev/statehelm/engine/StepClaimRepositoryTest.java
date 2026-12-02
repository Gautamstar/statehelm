package dev.statehelm.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.statehelm.engine.StepClaimRepository.ClaimedStep;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
class StepClaimRepositoryTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    private static JdbcClient jdbc;
    private static StepClaimRepository repo;

    @BeforeAll
    static void migrate() {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setURL(POSTGRES.getJdbcUrl());
        ds.setUser(POSTGRES.getUsername());
        ds.setPassword(POSTGRES.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        jdbc = JdbcClient.create(ds);
        repo = new StepClaimRepository(jdbc);
    }

    @BeforeEach
    void clean() {
        jdbc.sql("TRUNCATE step_jobs, executions, state_machine_revisions, state_machines CASCADE").update();
        jdbc.sql("""
                INSERT INTO state_machines (arn, name, definition_json, role_arn, type, status)
                VALUES ('sm', 'sm', '{}'::jsonb, 'role', 'STANDARD', 'ACTIVE')
                """).update();
        jdbc.sql("""
                INSERT INTO state_machine_revisions (revision_id, state_machine_arn, definition_json)
                VALUES ('00000000-0000-0000-0000-000000000001', 'sm', '{}'::jsonb)
                """).update();
    }

    private void execution(String arn, String status) {
        jdbc.sql("""
                INSERT INTO executions (arn, state_machine_arn, revision_id, name, status, input_json)
                VALUES (:a, 'sm', '00000000-0000-0000-0000-000000000001', :a, :s, '{}'::jsonb)
                """).param("a", arn).param("s", status).update();
    }

    private void job(String arn, String availableOffsetSql) {
        jdbc.sql("INSERT INTO step_jobs (execution_arn, state_name, input_json, available_at) "
                        + "VALUES (:a, 'S', '{}'::jsonb, NOW() + " + availableOffsetSql + ")")
                .param("a", arn)
                .update();
    }

    @Test
    void claimsDueJobAsInFlightWithLease() {
        execution("e1", "RUNNING");
        job("e1", "INTERVAL '-1 second'");

        List<ClaimedStep> claimed = repo.claim("w1", 10, Duration.ofSeconds(30));

        assertThat(claimed).hasSize(1);
        assertThat(claimed.get(0).attempt()).isEqualTo(1);
        var row = jdbc.sql("SELECT status, worker_id, lease_until > NOW() AS leased FROM step_jobs")
                .query().singleRow();
        assertThat(row).containsEntry("status", "IN_FLIGHT").containsEntry("worker_id", "w1").containsEntry("leased", true);
    }

    @Test
    void skipsFutureJobsAndJobsOfNonRunningExecutions() {
        execution("e1", "RUNNING");
        execution("e2", "ABORTED");
        job("e1", "INTERVAL '1 hour'");
        job("e2", "INTERVAL '-1 second'");

        assertThat(repo.claim("w1", 10, Duration.ofSeconds(30))).isEmpty();
    }

    @Test
    void respectsBatchSizeAndSecondClaimGetsTheRest() {
        execution("e1", "RUNNING");
        for (int i = 0; i < 5; i++) job("e1", "INTERVAL '-1 second'");

        assertThat(repo.claim("w1", 3, Duration.ofSeconds(30))).hasSize(3);
        assertThat(repo.claim("w2", 3, Duration.ofSeconds(30))).hasSize(2);
    }

    @Test
    void concurrentWorkersNeverClaimTheSameJob() throws Exception {
        execution("e1", "RUNNING");
        for (int i = 0; i < 200; i++) job("e1", "INTERVAL '-1 second'");

        int workers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        List<Future<List<ClaimedStep>>> futures = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            String id = "w" + w;
            Callable<List<ClaimedStep>> task = () -> {
                List<ClaimedStep> mine = new ArrayList<>();
                List<ClaimedStep> batch;
                while (!(batch = repo.claim(id, 7, Duration.ofSeconds(30))).isEmpty()) mine.addAll(batch);
                return mine;
            };
            futures.add(pool.submit(task));
        }
        List<UUID> ids = new ArrayList<>();
        for (var f : futures) f.get().forEach(c -> ids.add(c.id()));
        pool.shutdown();

        assertThat(ids).hasSize(200).doesNotHaveDuplicates();
    }
}
