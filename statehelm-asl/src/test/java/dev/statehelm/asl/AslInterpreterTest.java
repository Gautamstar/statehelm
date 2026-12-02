package dev.statehelm.asl;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.core.asl.StateMachineDefinition;
import dev.statehelm.core.error.AslRuntimeException;
import org.junit.jupiter.api.Test;

class AslInterpreterTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final AslCompiler compiler = new AslCompiler(mapper);
    private final AslInterpreter interpreter = new AslInterpreter();

    @Test
    void wrapsUnexpectedTaskInvokerRuntimeExceptionsAsStatesTaskFailed() {
        String asl = """
                {
                  "StartAt": "Work",
                  "States": {
                    "Work": {
                      "Type": "Task",
                      "Resource": "mock://boom",
                      "Catch": [
                        {
                          "ErrorEquals": ["States.TaskFailed"],
                          "ResultPath": "$.err",
                          "Next": "Recovered"
                        }
                      ],
                      "End": true
                    },
                    "Recovered": {
                      "Type": "Succeed"
                    }
                  }
                }
                """;
        StateMachineDefinition def = compiler.compile(asl);
        AslInterpreter.ExecutionResult result = interpreter.execute(
                def,
                mapper.createObjectNode(),
                (resource, input, ctx) -> {
                    throw new IllegalStateException("unexpected NPE/ISE");
                });

        assertThat(result.status()).isEqualTo(AslInterpreter.ExecutionResult.Status.SUCCEEDED);
        assertThat(result.output().get("err").get("Error").asText()).isEqualTo("States.TaskFailed");
        assertThat(result.output().get("err").get("Cause").asText()).isEqualTo("unexpected NPE/ISE");
    }

    @Test
    void statesRuntimeIsNeverCaughtOrRetriedByStatesAll() {
        String asl = """
                {
                  "StartAt": "Work",
                  "States": {
                    "Work": {
                      "Type": "Task",
                      "Resource": "mock://bad",
                      "InputPath": "$.missing",
                      "Retry": [
                        { "ErrorEquals": ["States.ALL"], "MaxAttempts": 2 }
                      ],
                      "Catch": [
                        { "ErrorEquals": ["States.ALL"], "Next": "Recovered" }
                      ],
                      "End": true
                    },
                    "Recovered": {
                      "Type": "Succeed"
                    }
                  }
                }
                """;
        StateMachineDefinition def = compiler.compile(asl);
        AslInterpreter.ExecutionResult result = interpreter.execute(
                def,
                mapper.createObjectNode(),
                (resource, input, ctx) -> input);

        assertThat(result.status()).isEqualTo(AslInterpreter.ExecutionResult.Status.FAILED);
        assertThat(result.error()).isEqualTo("States.Runtime");
    }

    @Test
    void statesDataLimitExceededIsNotCaughtByStatesAll() {
        String asl = """
                {
                  "StartAt": "Work",
                  "States": {
                    "Work": {
                      "Type": "Task",
                      "Resource": "mock://limit",
                      "Catch": [
                        { "ErrorEquals": ["States.ALL"], "Next": "Recovered" }
                      ],
                      "End": true
                    },
                    "Recovered": {
                      "Type": "Succeed"
                    }
                  }
                }
                """;
        StateMachineDefinition def = compiler.compile(asl);
        AslInterpreter.ExecutionResult result = interpreter.execute(
                def,
                mapper.createObjectNode(),
                (resource, input, ctx) -> {
                    throw new AslRuntimeException("States.DataLimitExceeded", "too big");
                });

        assertThat(result.status()).isEqualTo(AslInterpreter.ExecutionResult.Status.FAILED);
        assertThat(result.error()).isEqualTo("States.DataLimitExceeded");
    }
}
