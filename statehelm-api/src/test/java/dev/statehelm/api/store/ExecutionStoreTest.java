package dev.statehelm.api.store;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.api.ExecutionCommands;
import dev.statehelm.core.api.SfnAction;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ExecutionStoreTest extends PostgresHandlerTestBase {

    private final List<ExecutionCommands.StartRequest> started = new ArrayList<>();

    @Override
    ExecutionCommands commands() {
        return new dev.statehelm.api.NotImplementedExecutionCommands() {
            @Override
            public Started startExecution(StartRequest request) {
                started.add(request);
                jdbc.sql("INSERT INTO executions (arn, state_machine_arn, revision_id, name, input_json) "
                        + "VALUES (:a, :sm, :rev, :n, :in::jsonb)").param("a", request.executionArn())
                        .param("sm", request.stateMachineArn()).param("rev", request.revisionId())
                        .param("n", request.name()).param("in", request.inputJson()).update();
                return new Started(request.executionArn(), Instant.now());
            }

            @Override
            public Instant stopExecution(String arn, String error, String cause) {
                return Instant.now();
            }
        };
    }

    private String start(String smArn, String name, String input) {
        return call(SfnAction.START_EXECUTION, "{\"stateMachineArn\":\"" + smArn + "\",\"name\":\"" + name
                + "\",\"input\":" + MAPPER.valueToTree(input) + "}").get("executionArn").asText();
    }

    @Test
    void startValidatesAndDelegates() {
        String sm = createMachine("e1", "STANDARD");
        String arn = start(sm, "run1", "{\"a\":1}");
        assertThat(arn).endsWith(":execution:e1:run1");
        assertThat(started).singleElement().satisfies(r -> assertThat(r.revisionId()).isNotNull());
        assertThat(error(() -> start(sm, "run1", "{}")).getErrorType()).isEqualTo("ExecutionAlreadyExists");
        assertThat(error(() -> start(sm, "run2", "not json")).getErrorType()).isEqualTo("InvalidExecutionInput");
        assertThat(error(() -> start(sm, "bad/name", "{}")).getErrorType()).isEqualTo("InvalidName");
        assertThat(error(() -> start("arn:aws:states:us-east-1:123456789012:stateMachine:zz", "r", "{}"))
                .getErrorType()).isEqualTo("StateMachineDoesNotExist");
    }

    @Test
    void startSyncRejectsStandardMachinesAndDefaultPortIsNotImplemented() {
        String sm = createMachine("e2", "STANDARD");
        assertThat(error(() -> call(SfnAction.START_SYNC_EXECUTION, "{\"stateMachineArn\":\"" + sm + "\"}"))
                .getErrorType()).isEqualTo("StateMachineTypeNotSupported");
        String express = createMachine("e3", "EXPRESS");
        var ex = error(() -> call(SfnAction.START_SYNC_EXECUTION, "{\"stateMachineArn\":\"" + express + "\"}"));
        assertThat(ex.getHttpStatus()).isEqualTo(501);
    }

    @Test
    void describeListAndHistory() {
        String sm = createMachine("e4", "STANDARD");
        String a = start(sm, "a", "{\"k\":\"v\"}");
        String b = start(sm, "b", "{}");
        jdbc.sql("UPDATE executions SET status = 'SUCCEEDED', output_json = '{\"ok\":true}', stopped_at = NOW() "
                + "WHERE arn = :a").param("a", b).update();
        for (int i = 1; i <= 3; i++) {
            jdbc.sql("INSERT INTO execution_events (execution_arn, event_id, previous_event_id, type, details_json) "
                    + "VALUES (:a, :i, :p, :t, '{\"x\":1}'::jsonb)").param("a", a).param("i", i).param("p", i - 1)
                    .param("t", i == 1 ? "ExecutionStarted" : "PassStateEntered").update();
        }

        JsonNode d = call(SfnAction.DESCRIBE_EXECUTION, "{\"executionArn\":\"" + b + "\"}");
        assertThat(d.get("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(d.get("output").asText()).isEqualTo("{\"ok\": true}");
        assertThat(d.get("stopDate").asDouble()).isPositive();
        assertThat(call(SfnAction.DESCRIBE_EXECUTION, "{\"executionArn\":\"" + a + "\"}").has("stopDate")).isFalse();

        assertThat(call(SfnAction.LIST_EXECUTIONS, "{\"stateMachineArn\":\"" + sm + "\"}").get("executions"))
                .hasSize(2);
        JsonNode filtered = call(SfnAction.LIST_EXECUTIONS,
                "{\"stateMachineArn\":\"" + sm + "\",\"statusFilter\":\"RUNNING\"}");
        assertThat(filtered.get("executions")).hasSize(1);
        assertThat(filtered.get("executions").get(0).get("name").asText()).isEqualTo("a");
        JsonNode page = call(SfnAction.LIST_EXECUTIONS, "{\"stateMachineArn\":\"" + sm + "\",\"maxResults\":1}");
        assertThat(page.get("executions")).hasSize(1);
        JsonNode page2 = call(SfnAction.LIST_EXECUTIONS, "{\"stateMachineArn\":\"" + sm
                + "\",\"maxResults\":1,\"nextToken\":\"" + page.get("nextToken").asText() + "\"}");
        assertThat(page2.get("executions")).hasSize(1);
        assertThat(page2.has("nextToken")).isFalse();

        JsonNode h = call(SfnAction.GET_EXECUTION_HISTORY, "{\"executionArn\":\"" + a + "\"}");
        assertThat(h.get("events")).hasSize(3);
        assertThat(h.get("events").get(0).get("type").asText()).isEqualTo("ExecutionStarted");
        assertThat(h.get("events").get(0).has("executionStartedEventDetails")).isTrue();
        JsonNode rev = call(SfnAction.GET_EXECUTION_HISTORY,
                "{\"executionArn\":\"" + a + "\",\"reverseOrder\":true,\"maxResults\":2}");
        assertThat(rev.get("events").get(0).get("id").asInt()).isEqualTo(3);
        JsonNode rest = call(SfnAction.GET_EXECUTION_HISTORY, "{\"executionArn\":\"" + a
                + "\",\"reverseOrder\":true,\"maxResults\":2,\"nextToken\":\"" + rev.get("nextToken").asText() + "\"}");
        assertThat(rest.get("events")).hasSize(1);
        assertThat(rest.get("events").get(0).get("id").asInt()).isEqualTo(1);
    }

    @Test
    void historyUsesAwsEventShapes() {
        String arn = start(createMachine("shapes", "STANDARD"), "a", "{}");
        String[][] rows = {
                {"ExecutionStarted", "{\"input\":{\"k\":\"v\"}}",
                        "{\"executionStartedEventDetails\":{\"input\":\"{\\\"k\\\":\\\"v\\\"}\",\"inputDetails\":{\"truncated\":false}}}"},
                {"MapStateEntered", "{\"name\":\"Each\",\"input\":[1,2]}",
                        "{\"stateEnteredEventDetails\":{\"name\":\"Each\",\"input\":\"[1,2]\",\"inputDetails\":{\"truncated\":false}}}"},
                {"TaskFailed", "{\"name\":\"T\",\"resource\":\"https://x.test/a\",\"error\":\"E\",\"cause\":null}",
                        "{\"taskFailedEventDetails\":{\"resourceType\":\"http\",\"resource\":\"https://x.test/a\",\"error\":\"E\"}}"},
                {"TaskFailed", "{\"name\":\"T\",\"resource\":\"arn:aws:states:::sqs:sendMessage.waitForTaskToken\"}",
                        "{\"taskFailedEventDetails\":{\"resourceType\":\"sqs\",\"resource\":\"sendMessage.waitForTaskToken\"}}"},
                {"TaskFailed", "{\"name\":\"T\",\"resource\":\"arn:aws:sqs:us-east-1:123456789012:q\"}",
                        "{\"taskFailedEventDetails\":{\"resourceType\":\"sqs\",\"resource\":\"arn:aws:sqs:us-east-1:123456789012:q\"}}"},
                {"TaskFailed", "{\"name\":\"T\",\"error\":\"E\",\"cause\":\"old row\"}",
                        "{\"taskFailedEventDetails\":{\"error\":\"E\",\"cause\":\"old row\"}}"},
                {"MapFailed", "{\"name\":\"Each\",\"error\":\"E\",\"cause\":\"c\"}", "{}"},
                {"MapStateExited", "{\"name\":\"Each\",\"output\":null}",
                        "{\"stateExitedEventDetails\":{\"name\":\"Each\",\"output\":\"null\",\"outputDetails\":{\"truncated\":false}}}"},
                {"ExecutionTimedOut", "{\"error\":\"States.Timeout\",\"cause\":\"c\"}",
                        "{\"executionTimedOutEventDetails\":{\"error\":\"States.Timeout\",\"cause\":\"c\"}}"},
        };
        for (int i = 0; i < rows.length; i++) {
            jdbc.sql("INSERT INTO execution_events (execution_arn, event_id, previous_event_id, type, details_json) "
                    + "VALUES (:a, :i, :p, :t, CAST(:d AS jsonb))").param("a", arn).param("i", i + 1).param("p", i)
                    .param("t", rows[i][0]).param("d", rows[i][1]).update();
        }

        JsonNode events = call(SfnAction.GET_EXECUTION_HISTORY, "{\"executionArn\":\"" + arn + "\"}").get("events");
        assertThat(events).hasSize(rows.length);
        for (int i = 0; i < rows.length; i++) {
            ObjectNode event = events.get(i).deepCopy();
            assertThat(event.get("type").asText())
                    .isEqualTo(rows[i][0].equals("MapFailed") ? "MapStateFailed" : rows[i][0]);
            event.remove(List.of("id", "previousEventId", "type", "timestamp"));
            assertThat(event.toString()).as(rows[i][0]).isEqualTo(rows[i][2]);
        }
    }

    @Test
    void unknownExecutionsAndTokens() {
        String ghost = "arn:aws:states:us-east-1:123456789012:execution:m:x";
        assertThat(error(() -> call(SfnAction.DESCRIBE_EXECUTION, "{\"executionArn\":\"" + ghost + "\"}"))
                .getErrorType()).isEqualTo("ExecutionDoesNotExist");
        assertThat(error(() -> call(SfnAction.GET_EXECUTION_HISTORY, "{\"executionArn\":\"" + ghost + "\"}"))
                .getErrorType()).isEqualTo("ExecutionDoesNotExist");
        assertThat(error(() -> call(SfnAction.STOP_EXECUTION, "{\"executionArn\":\"" + ghost + "\"}"))
                .getErrorType()).isEqualTo("ExecutionDoesNotExist");
        assertThat(error(() -> call(SfnAction.DESCRIBE_EXECUTION, "{\"executionArn\":\"x\"}")).getErrorType())
                .isEqualTo("InvalidArn");
        assertThat(error(() -> call(SfnAction.SEND_TASK_HEARTBEAT, "{\"taskToken\":\"t\"}")).getHttpStatus())
                .isEqualTo(501);
        assertThat(error(() -> call(SfnAction.SEND_TASK_SUCCESS, "{\"taskToken\":\"t\",\"output\":\"{bad\"}"))
                .getErrorType()).isEqualTo("ValidationException");
    }

    @Test
    void stopDelegatesForExistingExecution() {
        String sm = createMachine("e5", "STANDARD");
        String a = start(sm, "s", "{}");
        assertThat(call(SfnAction.STOP_EXECUTION, "{\"executionArn\":\"" + a + "\"}").get("stopDate").asDouble())
                .isPositive();
    }
}
