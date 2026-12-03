package dev.statehelm.api.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import dev.statehelm.core.api.SfnAction;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Tags, definition validation and version listing, the RPCs the Terraform AWS provider relies on. */
class TerraformRpcsTest extends PostgresHandlerTestBase {

    private static final String MISSING_ARN = "arn:aws:states:us-east-1:123456789012:stateMachine:nope";

    private String tagsJson(int count, String prefix) {
        List<String> items = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            items.add("{\"key\":\"" + prefix + i + "\",\"value\":\"v" + i + "\"}");
        }
        return "[" + String.join(",", items) + "]";
    }

    private JsonNode tags(String arn) {
        return call(SfnAction.LIST_TAGS_FOR_RESOURCE, "{\"resourceArn\":\"" + arn + "\"}").get("tags");
    }

    private JsonNode tag(String arn, String tagsJson) {
        return call(SfnAction.TAG_RESOURCE, "{\"resourceArn\":\"" + arn + "\",\"tags\":" + tagsJson + "}");
    }

    @Test
    void newMachineHasNoTags() {
        assertThat(tags(createMachine("t0", "STANDARD"))).isEmpty();
    }

    @Test
    void tagResourceAddsAndOverwritesValues() {
        String arn = createMachine("t1", "STANDARD");
        tag(arn, "[{\"key\":\"env\",\"value\":\"dev\"},{\"key\":\"team\",\"value\":\"a\"}]");
        tag(arn, "[{\"key\":\"env\",\"value\":\"prod\"}]");
        JsonNode result = tags(arn);
        assertThat(result).hasSize(2);
        assertThat(result.get(0).get("key").asText()).isEqualTo("env");
        assertThat(result.get(0).get("value").asText()).isEqualTo("prod");
    }

    @Test
    void untagResourceRemovesKeysAndIgnoresUnknownOnes() {
        String arn = createMachine("t2", "STANDARD");
        tag(arn, "[{\"key\":\"a\",\"value\":\"1\"},{\"key\":\"b\",\"value\":\"2\"}]");
        call(SfnAction.UNTAG_RESOURCE, "{\"resourceArn\":\"" + arn + "\",\"tagKeys\":[\"a\",\"zzz\"]}");
        JsonNode result = tags(arn);
        assertThat(result).hasSize(1);
        assertThat(result.get(0).get("key").asText()).isEqualTo("b");
    }

    @Test
    void createStateMachineStoresTagsFromTheRequest() {
        String arn = call(SfnAction.CREATE_STATE_MACHINE, "{\"name\":\"t3\",\"definition\":"
                + MAPPER.valueToTree(PASS) + ",\"roleArn\":\"" + ROLE + "\",\"tags\":"
                + "[{\"key\":\"owner\",\"value\":\"me\"}]}").get("stateMachineArn").asText();
        assertThat(tags(arn)).hasSize(1);
    }

    @Test
    void invalidTagOnCreateRejectsTheWholeCreate() {
        var ex = error(() -> call(SfnAction.CREATE_STATE_MACHINE, "{\"name\":\"t4\",\"definition\":"
                + MAPPER.valueToTree(PASS) + ",\"roleArn\":\"" + ROLE + "\",\"tags\":"
                + "[{\"key\":\"aws:x\",\"value\":\"v\"}]}"));
        assertThat(ex.getErrorType()).isEqualTo("ValidationException");
        assertThat(jdbc.sql("SELECT count(*) FROM state_machines").query(Integer.class).single()).isZero();
    }

    @Test
    void fiftyTagsAreAllowedAndTheFiftyFirstIsTooMany() {
        String arn = createMachine("t5", "STANDARD");
        tag(arn, tagsJson(50, "k"));
        var ex = error(() -> tag(arn, "[{\"key\":\"extra\",\"value\":\"v\"}]"));
        assertThat(ex.getErrorType()).isEqualTo("TooManyTags");
        assertThat(tags(arn)).hasSize(50);
    }

    @Test
    void rejectedTagRequestLeavesExistingTagsUntouched() {
        String arn = createMachine("t6", "STANDARD");
        tag(arn, tagsJson(40, "k"));
        var ex = error(() -> tag(arn, tagsJson(20, "other")));
        assertThat(ex.getErrorType()).isEqualTo("TooManyTags");
        assertThat(tags(arn)).hasSize(40);
    }

    @Test
    void overlongKeyAndValueAndDuplicateKeysAreValidationErrors() {
        String arn = createMachine("t7", "STANDARD");
        String longKey = "k".repeat(129);
        String longValue = "v".repeat(257);
        assertThat(error(() -> tag(arn, "[{\"key\":\"" + longKey + "\",\"value\":\"v\"}]")).getErrorType())
                .isEqualTo("ValidationException");
        assertThat(error(() -> tag(arn, "[{\"key\":\"k\",\"value\":\"" + longValue + "\"}]")).getErrorType())
                .isEqualTo("ValidationException");
        assertThat(error(() -> tag(arn, "[{\"key\":\"k\",\"value\":\"1\"},{\"key\":\"k\",\"value\":\"2\"}]"))
                .getErrorType()).isEqualTo("ValidationException");
    }

    @Test
    void emptyValueAndMaxLengthKeyAreAccepted() {
        String arn = createMachine("t8", "STANDARD");
        tag(arn, "[{\"key\":\"" + "k".repeat(128) + "\",\"value\":\"\"}]");
        assertThat(tags(arn)).hasSize(1);
    }

    @Test
    void tagOperationsOnUnknownOrMalformedArnsFailWithAwsErrors() {
        assertThat(error(() -> tags(MISSING_ARN)).getErrorType()).isEqualTo("ResourceNotFound");
        assertThat(error(() -> tag(MISSING_ARN, "[{\"key\":\"a\",\"value\":\"b\"}]")).getErrorType())
                .isEqualTo("ResourceNotFound");
        assertThat(error(() -> call(SfnAction.UNTAG_RESOURCE,
                "{\"resourceArn\":\"" + MISSING_ARN + "\",\"tagKeys\":[\"a\"]}")).getErrorType())
                .isEqualTo("ResourceNotFound");
        assertThat(error(() -> tags("not-an-arn")).getErrorType()).isEqualTo("InvalidArn");
    }

    @Test
    void tagsAreRemovedWhenTheMachineIsDeleted() {
        String arn = createMachine("t9", "STANDARD");
        tag(arn, "[{\"key\":\"a\",\"value\":\"b\"}]");
        call(SfnAction.DELETE_STATE_MACHINE, "{\"stateMachineArn\":\"" + arn + "\"}");
        assertThat(jdbc.sql("SELECT count(*) FROM resource_tags").query(Integer.class).single()).isZero();
    }

    @Test
    void validateAcceptsAGoodDefinition() {
        JsonNode r = call(SfnAction.VALIDATE_STATE_MACHINE_DEFINITION,
                "{\"definition\":" + MAPPER.valueToTree(PASS) + ",\"type\":\"EXPRESS\"}");
        assertThat(r.get("result").asText()).isEqualTo("OK");
        assertThat(r.get("diagnostics")).isEmpty();
    }

    @Test
    void validateReportsErrorDiagnosticsForABadDefinitionWithoutStoringAnything() {
        JsonNode r = call(SfnAction.VALIDATE_STATE_MACHINE_DEFINITION,
                "{\"definition\":\"{\\\"StartAt\\\":\\\"X\\\",\\\"States\\\":{}}\"}");
        assertThat(r.get("result").asText()).isEqualTo("FAIL");
        ArrayNode d = (ArrayNode) r.get("diagnostics");
        assertThat(d).isNotEmpty();
        assertThat(d.get(0).get("severity").asText()).isEqualTo("ERROR");
        assertThat(d.get(0).get("code").asText()).isEqualTo("SCHEMA_VALIDATION_FAILED");
        assertThat(jdbc.sql("SELECT count(*) FROM state_machines").query(Integer.class).single()).isZero();
    }

    @Test
    void validateFlagsMalformedJsonAndRejectsAnUnknownType() {
        JsonNode r = call(SfnAction.VALIDATE_STATE_MACHINE_DEFINITION, "{\"definition\":\"{not json\"}");
        assertThat(r.get("result").asText()).isEqualTo("FAIL");
        assertThat(r.get("diagnostics").get(0).get("code").asText()).isEqualTo("INVALID_JSON_DESCRIPTION");
        var ex = error(() -> call(SfnAction.VALIDATE_STATE_MACHINE_DEFINITION,
                "{\"definition\":" + MAPPER.valueToTree(PASS) + ",\"type\":\"BOGUS\"}"));
        assertThat(ex.getErrorType()).isEqualTo("ValidationException");
    }

    @Test
    void listVersionsIsEmptyForAnExistingMachineAndFailsForUnknownOnes() {
        String arn = createMachine("v1", "STANDARD");
        JsonNode r = call(SfnAction.LIST_STATE_MACHINE_VERSIONS, "{\"stateMachineArn\":\"" + arn + "\"}");
        assertThat(r.get("stateMachineVersions")).isEmpty();
        assertThat(error(() -> call(SfnAction.LIST_STATE_MACHINE_VERSIONS,
                "{\"stateMachineArn\":\"" + MISSING_ARN + "\"}")).getErrorType())
                .isEqualTo("StateMachineDoesNotExist");
        assertThat(error(() -> call(SfnAction.LIST_STATE_MACHINE_VERSIONS, "{\"stateMachineArn\":\"x\"}"))
                .getErrorType()).isEqualTo("InvalidArn");
    }
}
