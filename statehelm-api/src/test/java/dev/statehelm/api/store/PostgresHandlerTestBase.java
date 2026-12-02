package dev.statehelm.api.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.api.ExecutionCommands;
import dev.statehelm.api.PostgresSfnRpcHandler;
import dev.statehelm.asl.AslCompiler;
import dev.statehelm.core.api.SfnAction;
import dev.statehelm.core.error.AwsStepFunctionsException;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

/** Shared Postgres 16 container and handler wiring for handler tests. */
abstract class PostgresHandlerTestBase {

    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16-alpine");
    static final ObjectMapper MAPPER = new ObjectMapper();
    static final String PASS = "{\"StartAt\":\"A\",\"States\":{\"A\":{\"Type\":\"Pass\",\"End\":true}}}";
    static final String ROLE = "arn:aws:iam::123456789012:role/r";

    static DataSource dataSource;
    JdbcClient jdbc;
    StateMachineStore machines;
    PostgresSfnRpcHandler handler;

    @BeforeAll
    static void startDb() {
        if (!PG.isRunning()) {
            PG.start();
            dataSource = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
            Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        }
    }

    @BeforeEach
    void wire() {
        jdbc = JdbcClient.create(dataSource);
        jdbc.sql("TRUNCATE executions, state_machine_revisions, state_machines CASCADE").update();
        ArnSupport arns = new ArnSupport("us-east-1", "123456789012");
        machines = new StateMachineStore(jdbc,
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)), MAPPER,
                new AslCompiler(MAPPER), arns);
        handler = new PostgresSfnRpcHandler(machines,
                new ExecutionStore(jdbc, MAPPER, arns, machines, commands()));
    }

    ExecutionCommands commands() {
        return new dev.statehelm.api.NotImplementedExecutionCommands();
    }

    JsonNode call(SfnAction action, String json) {
        try {
            return handler.handle(action, MAPPER.readTree(json));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    String createMachine(String name, String type) {
        return call(SfnAction.CREATE_STATE_MACHINE, String.format(
                "{\"name\":\"%s\",\"definition\":%s,\"roleArn\":\"%s\",\"type\":\"%s\"}", name,
                MAPPER.valueToTree(PASS), ROLE, type)).get("stateMachineArn").asText();
    }

    AwsStepFunctionsException error(Supplier<?> call) {
        try {
            call.get();
        } catch (AwsStepFunctionsException ex) {
            return ex;
        }
        throw new AssertionError("expected AwsStepFunctionsException");
    }
}
