package dev.statehelm.engine;

import org.flywaydb.core.Flyway;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.containers.PostgreSQLContainer;

/** One shared PostgreSQL container for all engine tests, migrated once. */
final class TestDb {

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
    private static PGSimpleDataSource dataSource;

    private TestDb() {}

    static synchronized PGSimpleDataSource dataSource() {
        if (dataSource == null) {
            POSTGRES.start();
            PGSimpleDataSource ds = new PGSimpleDataSource();
            ds.setURL(POSTGRES.getJdbcUrl());
            ds.setUser(POSTGRES.getUsername());
            ds.setPassword(POSTGRES.getPassword());
            Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            dataSource = ds;
        }
        return dataSource;
    }

    static JdbcClient jdbc() {
        return JdbcClient.create(dataSource());
    }

    static void reset() {
        jdbc().sql("TRUNCATE step_jobs, executions, state_machine_revisions, state_machines CASCADE").update();
    }
}
