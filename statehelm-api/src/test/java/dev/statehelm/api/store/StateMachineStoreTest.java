package dev.statehelm.api.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.statehelm.core.api.SfnAction;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class StateMachineStoreTest extends PostgresHandlerTestBase {

    @Test
    void createReturnsArnAndCreatesRevision() {
        String arn = createMachine("sm1", "STANDARD");
        assertThat(arn).isEqualTo("arn:aws:states:us-east-1:123456789012:stateMachine:sm1");
        assertThat(jdbc.sql("SELECT count(*) FROM state_machines WHERE current_revision_id IS NOT NULL")
                .query(Integer.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT count(*) FROM state_machine_revisions").query(Integer.class).single())
                .isEqualTo(1);
    }

    @Test
    void duplicateNameFails() {
        createMachine("dup", "STANDARD");
        var ex = error(() -> createMachine("dup", "STANDARD"));
        assertThat(ex.getErrorType()).isEqualTo("StateMachineAlreadyExists");
        assertThat(ex.getHttpStatus()).isEqualTo(400);
    }

    @Test
    void invalidDefinitionRollsBackNothing() {
        var ex = error(() -> call(SfnAction.CREATE_STATE_MACHINE,
                "{\"name\":\"bad\",\"definition\":\"{\\\"StartAt\\\":\\\"X\\\",\\\"States\\\":{}}\",\"roleArn\":\"r\"}"));
        assertThat(ex.getErrorType()).isEqualTo("InvalidDefinition");
        assertThat(jdbc.sql("SELECT count(*) FROM state_machines").query(Integer.class).single()).isZero();
    }

    @Test
    void describeAndUnknownAndInvalidArn() {
        String arn = createMachine("d1", "EXPRESS");
        JsonNode d = call(SfnAction.DESCRIBE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn + "\"}");
        assertThat(d.get("type").asText()).isEqualTo("EXPRESS");
        assertThat(d.get("status").asText()).isEqualTo("ACTIVE");
        assertThat(d.get("roleArn").asText()).isEqualTo(ROLE);
        assertThat(error(() -> call(SfnAction.DESCRIBE_STATE_MACHINE,
                "{\"stateMachineArn\":\"arn:aws:states:us-east-1:123456789012:stateMachine:nope\"}"))
                .getErrorType()).isEqualTo("StateMachineDoesNotExist");
        assertThat(error(() -> call(SfnAction.DESCRIBE_STATE_MACHINE, "{\"stateMachineArn\":\"bad\"}"))
                .getErrorType()).isEqualTo("InvalidArn");
    }

    @Test
    void listPagesInStableOrder() {
        for (int i = 0; i < 5; i++) {
            createMachine("l" + i, "STANDARD");
        }
        List<String> names = new ArrayList<>();
        String token = null;
        do {
            String body = token == null ? "{\"maxResults\":2}" : "{\"maxResults\":2,\"nextToken\":\"" + token + "\"}";
            JsonNode page = call(SfnAction.LIST_STATE_MACHINES, body);
            page.get("stateMachines").forEach(n -> names.add(n.get("name").asText()));
            token = page.has("nextToken") ? page.get("nextToken").asText() : null;
        } while (token != null);
        assertThat(names).containsExactly("l0", "l1", "l2", "l3", "l4");
        assertThat(error(() -> call(SfnAction.LIST_STATE_MACHINES, "{\"nextToken\":\"garbage\"}")).getErrorType())
                .isEqualTo("InvalidToken");
    }

    @Test
    void updateChecksExistenceFirstThenAddsRevision() {
        String missing = "arn:aws:states:us-east-1:123456789012:stateMachine:ghost";
        assertThat(error(() -> call(SfnAction.UPDATE_STATE_MACHINE,
                "{\"stateMachineArn\":\"" + missing + "\",\"definition\":\"{}\"}")).getErrorType())
                .isEqualTo("StateMachineDoesNotExist");

        String arn = createMachine("u1", "STANDARD");
        String updated = PASS.replace("\"A\"", "\"B\"");
        JsonNode r = call(SfnAction.UPDATE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn + "\",\"definition\":"
                + MAPPER.valueToTree(updated) + "}");
        assertThat(r.get("updateDate").asDouble()).isPositive();
        assertThat(jdbc.sql("SELECT count(*) FROM state_machine_revisions").query(Integer.class).single())
                .isEqualTo(2);
        assertThat(call(SfnAction.DESCRIBE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn + "\"}")
                .get("definition").asText()).contains("\"B\"");
        assertThat(error(() -> call(SfnAction.UPDATE_STATE_MACHINE,
                "{\"stateMachineArn\":\"" + arn + "\",\"definition\":\"{\\\"StartAt\\\":\\\"X\\\",\\\"States\\\":{}}\"}"))
                .getErrorType()).isEqualTo("InvalidDefinition");
    }

    @Test
    void deleteRemovesAndIsIdempotent() {
        String arn = createMachine("x1", "STANDARD");
        call(SfnAction.DELETE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn + "\"}");
        call(SfnAction.DELETE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn + "\"}");
        assertThat(jdbc.sql("SELECT count(*) FROM state_machines").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM state_machine_revisions").query(Integer.class).single()).isZero();
    }

    @Test
    void deletingMachineWithRunningExecutionHidesFromListAndRejectsMutations() {
        String deletingArn = createMachine("del1", "STANDARD");
        String activeArn = createMachine("keep1", "STANDARD");
        String execArn = insertExecution(deletingArn, "run1", "RUNNING");
        insertEvent(execArn, 1);

        call(SfnAction.DELETE_STATE_MACHINE, "{\"stateMachineArn\":\"" + deletingArn + "\"}");

        JsonNode described = call(SfnAction.DESCRIBE_STATE_MACHINE, "{\"stateMachineArn\":\"" + deletingArn + "\"}");
        assertThat(described.get("status").asText()).isEqualTo("DELETING");

        JsonNode listed = call(SfnAction.LIST_STATE_MACHINES, "{}");
        assertThat(listed.get("stateMachines")).hasSize(1);
        assertThat(listed.get("stateMachines").get(0).get("stateMachineArn").asText()).isEqualTo(activeArn);

        var updateErr = error(() -> call(SfnAction.UPDATE_STATE_MACHINE,
                "{\"stateMachineArn\":\"" + deletingArn + "\",\"roleArn\":\"" + ROLE + "\"}"));
        assertThat(updateErr.getErrorType()).isEqualTo("StateMachineDeleting");
        assertThat(updateErr.getHttpStatus()).isEqualTo(400);

        var startErr = error(() -> call(SfnAction.START_EXECUTION,
                "{\"stateMachineArn\":\"" + deletingArn + "\",\"name\":\"run2\",\"input\":\"{}\"}"));
        assertThat(startErr.getErrorType()).isEqualTo("StateMachineDeleting");
        assertThat(startErr.getHttpStatus()).isEqualTo(400);

        var createErr = error(() -> createMachine("del1", "STANDARD"));
        assertThat(createErr.getErrorType()).isEqualTo("StateMachineDeleting");
        assertThat(createErr.getHttpStatus()).isEqualTo(400);

        assertThat(machines.purgeDeleting()).isZero();
    }

    @Test
    void deleteOpportunisticallyPurgesWhenExecutionsAreCompletedAndFreesName() {
        String arn = createMachine("done1", "STANDARD");
        call(SfnAction.UPDATE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn + "\",\"definition\":"
                + MAPPER.valueToTree(PASS.replace("\"A\"", "\"B\"")) + "}");
        String execArn = insertExecution(arn, "run1", "SUCCEEDED");
        insertEvent(execArn, 1);

        call(SfnAction.DELETE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn + "\"}");

        assertThat(jdbc.sql("SELECT count(*) FROM state_machines").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM state_machine_revisions").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM executions").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM execution_events").query(Integer.class).single()).isZero();
        assertThat(error(() -> call(SfnAction.DESCRIBE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn + "\"}"))
                .getErrorType()).isEqualTo("StateMachineDoesNotExist");

        String recreated = createMachine("done1", "STANDARD");
        assertThat(recreated).isEqualTo(arn);
        assertThat(call(SfnAction.DESCRIBE_STATE_MACHINE, "{\"stateMachineArn\":\"" + recreated + "\"}")
                .get("status").asText()).isEqualTo("ACTIVE");
    }

    @Test
    void createSucceedsWithNameOfDeletingMachineOnceRunningExecutionFinishes() {
        String arn = createMachine("reuse1", "STANDARD");
        String execArn = insertExecution(arn, "run1", "RUNNING");
        call(SfnAction.DELETE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn + "\"}");
        assertThat(call(SfnAction.DESCRIBE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn + "\"}")
                .get("status").asText()).isEqualTo("DELETING");

        jdbc.sql("UPDATE executions SET status = 'SUCCEEDED', stopped_at = NOW() WHERE arn = :arn")
                .param("arn", execArn).update();

        String recreated = createMachine("reuse1", "STANDARD");
        assertThat(recreated).isEqualTo(arn);
        assertThat(call(SfnAction.DESCRIBE_STATE_MACHINE, "{\"stateMachineArn\":\"" + recreated + "\"}")
                .get("status").asText()).isEqualTo("ACTIVE");
        assertThat(call(SfnAction.LIST_STATE_MACHINES, "{}").get("stateMachines")).hasSize(1);
    }

    @Test
    void scheduledFinalizerPurgesDeletingMachineOnceNoRunningExecutionsRemain() throws Exception {
        String arn = createMachine("sched1", "STANDARD");
        String execArn = insertExecution(arn, "run1", "RUNNING");
        insertEvent(execArn, 1);
        call(SfnAction.DELETE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn + "\"}");

        jdbc.sql("UPDATE executions SET status = 'FAILED', stopped_at = NOW() WHERE arn = :arn")
                .param("arn", execArn).update();

        try (DeletingStateMachineFinalizer finalizer =
                     new DeletingStateMachineFinalizer(machines, Duration.ofMillis(50))) {
            finalizer.start();
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline
                    && jdbc.sql("SELECT count(*) FROM state_machines").query(Integer.class).single() > 0) {
                Thread.sleep(25);
            }
        }

        assertThat(jdbc.sql("SELECT count(*) FROM state_machines").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM state_machine_revisions").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM executions").query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM execution_events").query(Integer.class).single()).isZero();
        assertThat(createMachine("sched1", "STANDARD")).isEqualTo(arn);
    }

    @Test
    void purgeDeletingSkipsLockedRows() throws Exception {
        String arn1 = createMachine("lock1", "STANDARD");
        String arn2 = createMachine("lock2", "STANDARD");
        String exec1 = insertExecution(arn1, "run1", "RUNNING");
        String exec2 = insertExecution(arn2, "run2", "RUNNING");
        call(SfnAction.DELETE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn1 + "\"}");
        call(SfnAction.DELETE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn2 + "\"}");
        jdbc.sql("UPDATE executions SET status = 'SUCCEEDED', stopped_at = NOW() WHERE arn IN (:a, :b)")
                .param("a", exec1).param("b", exec2).update();

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT arn FROM state_machines WHERE arn = ? FOR UPDATE")) {
                ps.setString(1, arn1);
                ps.executeQuery().next();

                assertThat(machines.purgeDeleting()).isEqualTo(1);
                assertThat(machines.find(arn1)).isPresent();
                assertThat(machines.find(arn2)).isEmpty();
            } finally {
                conn.rollback();
            }
        }

        assertThat(machines.purgeDeleting()).isEqualTo(1);
        assertThat(machines.find(arn1)).isEmpty();
    }

    private String insertExecution(String smArn, String execName, String status) {
        UUID revId = jdbc.sql("SELECT current_revision_id FROM state_machines WHERE arn = :arn")
                .param("arn", smArn).query(UUID.class).single();
        String smName = smArn.substring(smArn.lastIndexOf(':') + 1);
        String execArn = "arn:aws:states:us-east-1:123456789012:execution:" + smName + ":" + execName;
        jdbc.sql("INSERT INTO executions (arn, state_machine_arn, revision_id, name, status, input_json) "
                + "VALUES (:a, :sm, :rev, :n, :st, '{}'::jsonb)")
                .param("a", execArn).param("sm", smArn).param("rev", revId)
                .param("n", execName).param("st", status).update();
        return execArn;
    }

    private void insertEvent(String execArn, int eventId) {
        jdbc.sql("INSERT INTO execution_events (execution_arn, event_id, previous_event_id, type, details_json) "
                + "VALUES (:a, :i, :p, 'ExecutionStarted', '{}'::jsonb)")
                .param("a", execArn).param("i", eventId).param("p", eventId - 1).update();
    }
}
