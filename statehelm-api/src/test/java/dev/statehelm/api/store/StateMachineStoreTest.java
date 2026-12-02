package dev.statehelm.api.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.statehelm.core.api.SfnAction;
import java.util.ArrayList;
import java.util.List;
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
}
