package dev.statehelm.api.demo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

class DemoPurgeJobTest {

    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    static DataSource ds;
    JdbcClient jdbc;
    DemoPurgeJob job;

    @BeforeAll
    static void db() {
        PG.start();
        ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
    }

    @BeforeEach
    void setUp() {
        jdbc = JdbcClient.create(ds);
        jdbc.sql("TRUNCATE executions, state_machine_revisions, state_machines CASCADE").update();
        job = new DemoPurgeJob(jdbc, new TransactionTemplate(new DataSourceTransactionManager(ds)),
                DemoProperties.defaultsEnabled(), Clock.fixed(Instant.now(), ZoneOffset.UTC));
    }

    private String machine(String name, Duration age) {
        String arn = "arn:aws:states:us-east-1:123456789012:stateMachine:" + name;
        jdbc.sql("INSERT INTO state_machines (arn, name, definition_json, role_arn, type, created_at) "
                + "VALUES (:arn, :n, '{}'::jsonb, 'r', 'STANDARD', now() - make_interval(secs => :s))")
                .param("arn", arn).param("n", name).param("s", age.toSeconds()).update();
        jdbc.sql("INSERT INTO state_machine_revisions (state_machine_arn, definition_json) VALUES (:arn, '{}'::jsonb)")
                .param("arn", arn).update();
        jdbc.sql("UPDATE state_machines SET current_revision_id = (SELECT revision_id FROM state_machine_revisions "
                + "WHERE state_machine_arn = :arn) WHERE arn = :arn").param("arn", arn).update();
        return arn;
    }

    private String execution(String machineArn, String id, Duration age) {
        String arn = "arn:aws:states:us-east-1:123456789012:execution:x:" + id;
        jdbc.sql("INSERT INTO executions (arn, state_machine_arn, revision_id, name, status, input_json, started_at) "
                + "VALUES (:arn, :sm, (SELECT current_revision_id FROM state_machines WHERE arn = :sm), :n, 'RUNNING', '{}'::jsonb, now() - make_interval(secs => :s))")
                .param("arn", arn).param("sm", machineArn).param("n", id).param("s", age.toSeconds()).update();
        return arn;
    }

    private int count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Integer.class).single();
    }

    @Test
    void purgesExpiredDemoMachinesAndOldExecutionsButKeepsSeededAndFreshOnes() {
        String seeded = machine("demo-linear", Duration.ofHours(5));
        String oldMachine = machine("visitor-old", Duration.ofHours(2));
        String freshMachine = machine("visitor-new", Duration.ofMinutes(5));
        execution(oldMachine, "e-of-old-machine", Duration.ofMinutes(1));
        execution(seeded, "old-exec-on-seeded", Duration.ofHours(2));
        String keep = execution(seeded, "fresh-exec-on-seeded", Duration.ofMinutes(3));
        execution(freshMachine, "fresh-exec", Duration.ofMinutes(3));

        int removed = job.purgeOnce();

        assertThat(removed).isEqualTo(2); // the expired machine plus the old execution on the seeded machine
        assertThat(jdbc.sql("SELECT name FROM state_machines ORDER BY name").query(String.class).list())
                .containsExactly("demo-linear", "visitor-new");
        assertThat(jdbc.sql("SELECT arn FROM executions WHERE arn = :a").param("a", keep).query(String.class).list())
                .hasSize(1);
        assertThat(count("executions")).isEqualTo(2);
    }

    @Test
    void secondPassIsANoOp() {
        machine("visitor-old", Duration.ofHours(2));
        job.purgeOnce();
        assertThat(job.purgeOnce()).isZero();
    }
}
