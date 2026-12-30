package dev.statehelm.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import dev.statehelm.targets.InvocationResult;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class StepRunnerTest {

    private static JsonNode json(String s) {
        return Json.parse(s);
    }

    @Test
    void passChainAppliesParametersResultPathAndOutputPath() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"A","States":{
                  "A":{"Type":"Pass","Parameters":{"x.$":"$.n","k":"v"},"ResultPath":"$.a","Next":"B"},
                  "B":{"Type":"Pass","Result":{"done":true},"ResultPath":"$.b","OutputPath":"$.b","Next":"C"},
                  "C":{"Type":"Succeed"}}}""")) {
            String arn = h.start("{\"n\":7}");
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat(json((String) h.execution(arn).get("output"))).isEqualTo(json("{\"done\":true}"));
            assertThat(h.eventTypes(arn)).containsExactly(
                    "ExecutionStarted",
                    "PassStateEntered", "PassStateExited",
                    "PassStateEntered", "PassStateExited",
                    "SucceedStateEntered", "SucceedStateExited",
                    "ExecutionSucceeded");
            var ids = h.jdbc.sql("SELECT event_id FROM execution_events WHERE execution_arn = :a ORDER BY event_id")
                    .param("a", arn).query(Integer.class).list();
            assertThat(ids).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
            assertThat(h.jdbc.sql("SELECT next_event_id FROM executions WHERE arn = :a").param("a", arn)
                    .query(Integer.class).single()).isEqualTo(9);
            assertThat(h.jdbc.sql("SELECT count(*) FROM step_jobs WHERE status <> 'DONE'").query(Integer.class).single()).isZero();
        }
    }

    @Test
    void choiceRoutesOnInputAndFailsWithoutMatch() throws Exception {
        String def = """
                {"StartAt":"C","States":{
                  "C":{"Type":"Choice","Choices":[{"Variable":"$.v","NumericGreaterThan":5,"Next":"Big"}],"Default":"Small"},
                  "Big":{"Type":"Pass","Result":"big","End":true},
                  "Small":{"Type":"Pass","Result":"small","End":true}}}""";
        try (var h = new EngineHarness(def)) {
            String big = h.start("{\"v\":9}");
            String small = h.start("{\"v\":1}");
            h.runToEnd(big);
            h.runToEnd(small);
            assertThat(h.execution(big).get("output")).isEqualTo("\"big\"");
            assertThat(h.execution(small).get("output")).isEqualTo("\"small\"");
        }
        try (var h = new EngineHarness("""
                {"StartAt":"C","States":{
                  "C":{"Type":"Choice","Choices":[{"Variable":"$.v","NumericEquals":1,"Next":"E"}]},
                  "E":{"Type":"Succeed"}}}""")) {
            String arn = h.start("{\"v\":2}");
            assertThat(h.runToEnd(arn)).isEqualTo("FAILED");
            assertThat(h.execution(arn)).containsEntry("error", "States.NoChoiceMatched");
        }
    }

    @Test
    void failStateFailsExecutionWithErrorAndCause() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"F","States":{"F":{"Type":"Fail","Error":"Boom","Cause":"because"}}}""")) {
            String arn = h.start("{}");
            assertThat(h.runToEnd(arn)).isEqualTo("FAILED");
            assertThat(h.execution(arn)).containsEntry("error", "Boom").containsEntry("cause", "because");
            assertThat(h.eventTypes(arn)).containsExactly("ExecutionStarted", "FailStateEntered", "ExecutionFailed");
        }
    }

    @Test
    void taskInvokesTargetAndAppliesResultSelectorAndResultPath() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"T","States":{
                  "T":{"Type":"Task","Resource":"https://example.test/hook",
                       "Parameters":{"id.$":"$.id"},
                       "ResultSelector":{"answer.$":"$.value"},
                       "ResultPath":"$.res","End":true}}}""")) {
            h.invoker.handler = r -> new InvocationResult.Success("{\"value\":42,\"noise\":1}");
            String arn = h.start("{\"id\":\"abc\"}");
            assertThat(h.runToEnd(arn)).isEqualTo("SUCCEEDED");
            assertThat(json((String) h.execution(arn).get("output")))
                    .isEqualTo(json("{\"id\":\"abc\",\"res\":{\"answer\":42}}"));
            assertThat(h.invoker.requests).hasSize(1);
            assertThat(h.invoker.requests.get(0).resource()).isEqualTo("https://example.test/hook");
            assertThat(json(h.invoker.requests.get(0).payloadJson())).isEqualTo(json("{\"id\":\"abc\"}"));
        }
    }

    @Test
    void taskFailureFailsExecutionWhenNothingCatchesIt() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"T","States":{"T":{"Type":"Task","Resource":"https://example.test/x","End":true}}}""")) {
            h.invoker.handler = r -> new InvocationResult.Failure("Custom.Error", "nope");
            String arn = h.start("{}");
            assertThat(h.runToEnd(arn)).isEqualTo("FAILED");
            assertThat(h.execution(arn)).containsEntry("error", "Custom.Error").containsEntry("cause", "nope");
            assertThat(h.eventTypes(arn)).contains("TaskFailed");
            assertThat(h.jdbc.sql("SELECT details_json->>'resource' FROM execution_events "
                    + "WHERE execution_arn = :a AND type = 'TaskFailed'").param("a", arn).query(String.class).single())
                    .isEqualTo("https://example.test/x");
        }
    }

    @Test
    void staleWorkerCannotChangeAnExecutionAfterItsStepWasReclaimed() throws Exception {
        try (var h = new EngineHarness("""
                {"StartAt":"A","States":{"A":{"Type":"Pass","Next":"B"},"B":{"Type":"Succeed"}}}""")) {
            String arn = h.start("{}");
            var claimed = new StepClaimRepository(h.jdbc).claim("old-worker", 1, Duration.ofSeconds(30)).get(0);
            // Simulate: the lease expired and another worker claimed the step again.
            h.jdbc.sql("UPDATE step_jobs SET attempt = attempt + 1 WHERE id = :id").param("id", claimed.id()).update();
            h.engine.runner().process(claimed);
            assertThat(h.status(arn)).isEqualTo("RUNNING");
            assertThat(h.eventTypes(arn)).containsExactly("ExecutionStarted");
            assertThat(h.jdbc.sql("SELECT count(*) FROM step_jobs").query(Integer.class).single()).isEqualTo(1);
        }
    }

    @Test
    void duplicateExecutionNameIsRejected() {
        try (var h = new EngineHarness("{\"StartAt\":\"S\",\"States\":{\"S\":{\"Type\":\"Succeed\"}}}")) {
            h.engine.startExecution(EngineHarness.SM_ARN, "same", "{}");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.engine.startExecution(EngineHarness.SM_ARN, "same", "{}"))
                    .isInstanceOf(EngineException.class).extracting("code").isEqualTo("ExecutionAlreadyExists");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.engine.startExecution("arn:missing", "x", "{}"))
                    .isInstanceOf(EngineException.class).extracting("code").isEqualTo("StateMachineDoesNotExist");
        }
    }
}
