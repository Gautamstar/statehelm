package dev.statehelm.asl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.statehelm.core.error.AslValidationException;
import org.junit.jupiter.api.Test;

class AslValidatorTest {

    private final AslCompiler compiler = new AslCompiler();

    @Test
    void rejectsChoiceSpecifyingNextOrEnd() {
        String json = """
                {
                  "StartAt": "C",
                  "States": {
                    "C": {
                      "Type": "Choice",
                      "Choices": [{ "Variable": "$.x", "IsPresent": true, "Next": "Done" }],
                      "Next": "Done"
                    },
                    "Done": { "Type": "Succeed" }
                  }
                }
                """;
        assertThatThrownBy(() -> compiler.compile(json))
                .isInstanceOf(AslValidationException.class)
                .hasMessageContaining("Choice");
    }

    @Test
    void rejectsUnknownChoiceDefaultAndCatchNext() {
        String json = """
                {
                  "StartAt": "C",
                  "States": {
                    "C": {
                      "Type": "Choice",
                      "Choices": [{ "Variable": "$.x", "IsPresent": true, "Next": "MissingChoiceTarget" }],
                      "Default": "MissingDefault"
                    },
                    "T": {
                      "Type": "Task",
                      "Resource": "mock://t",
                      "Catch": [{ "ErrorEquals": ["States.ALL"], "Next": "MissingCatchTarget" }],
                      "End": true
                    }
                  }
                }
                """;
        assertThatThrownBy(() -> compiler.compile(json))
                .isInstanceOf(AslValidationException.class)
                .satisfies(ex -> {
                    AslValidationException ave = (AslValidationException) ex;
                    assertThat(ave.getMessage())
                            .contains("MissingChoiceTarget")
                            .contains("MissingDefault")
                            .contains("MissingCatchTarget");
                });
    }

    @Test
    void rejectsInvalidPathSpecSyntax() {
        String json = """
                {
                  "StartAt": "P",
                  "States": {
                    "P": {
                      "Type": "Pass",
                      "InputPath": "$.",
                      "ResultPath": "notAPath",
                      "OutputPath": "$$.",
                      "End": true
                    }
                  }
                }
                """;
        assertThatThrownBy(() -> compiler.compile(json))
                .isInstanceOf(AslValidationException.class)
                .hasMessageContaining("PathSpec");
    }

    @Test
    void recursivelyValidatesParallelBranchesAndMapIterator() {
        String json = """
                {
                  "StartAt": "P",
                  "States": {
                    "P": {
                      "Type": "Parallel",
                      "Branches": [
                        {
                          "StartAt": "BadBranch",
                          "States": {
                            "BadBranch": { "Type": "Task", "End": true }
                          }
                        }
                      ],
                      "Next": "M"
                    },
                    "M": {
                      "Type": "Map",
                      "Iterator": {
                        "StartAt": "MissingStart",
                        "States": {
                          "S": { "Type": "Succeed" }
                        }
                      },
                      "End": true
                    }
                  }
                }
                """;
        assertThatThrownBy(() -> compiler.compile(json))
                .isInstanceOf(AslValidationException.class)
                .satisfies(ex -> assertThat(ex.getMessage())
                        .contains("Resource")
                        .contains("MissingStart"));
    }

    @Test
    void rejectsDuplicateJsonKeysAndUnsupportedQueryLanguageOrDistributedMap() {
        String dupKeys = """
                {
                  "StartAt": "A",
                  "StartAt": "B",
                  "States": { "A": { "Type": "Succeed" }, "B": { "Type": "Succeed" } }
                }
                """;
        assertThatThrownBy(() -> compiler.compile(dupKeys))
                .isInstanceOf(AslValidationException.class);

        String jsonata = """
                {
                  "QueryLanguage": "JSONata",
                  "StartAt": "A",
                  "States": { "A": { "Type": "Succeed" } }
                }
                """;
        assertThatThrownBy(() -> compiler.compile(jsonata))
                .isInstanceOf(AslValidationException.class)
                .hasMessageContaining("QueryLanguage");

        String distributedMap = """
                {
                  "StartAt": "M",
                  "States": {
                    "M": {
                      "Type": "Map",
                      "ItemReader": { "Resource": "arn:aws:states:::s3:listObjectsV2" },
                      "ItemProcessor": {
                        "ProcessorConfig": { "Mode": "DISTRIBUTED" },
                        "StartAt": "S",
                        "States": { "S": { "Type": "Succeed" } }
                      },
                      "End": true
                    }
                  }
                }
                """;
        assertThatThrownBy(() -> compiler.compile(distributedMap))
                .isInstanceOf(AslValidationException.class)
                .satisfies(ex -> assertThat(ex.getMessage())
                        .contains("Distributed Map")
                        .contains("INLINE"));
    }

    @Test
    void rejectsInvalidChoiceLiteralsPayloadTemplatesResultPathAndExclusivity() {
        String badChoiceLiteral = """
                {
                  "StartAt": "C",
                  "States": {
                    "C": {
                      "Type": "Choice",
                      "Choices": [
                        { "Variable": "$.x", "NumericEquals": "notANum", "Next": "Done" },
                        { "Variable": "$.ts", "TimestampGreaterThan": "not-a-ts", "Next": "Done" }
                      ],
                      "Default": "Done"
                    },
                    "Done": { "Type": "Succeed" }
                  }
                }
                """;
        assertThatThrownBy(() -> compiler.compile(badChoiceLiteral))
                .isInstanceOf(AslValidationException.class)
                .satisfies(ex -> assertThat(ex.getMessage())
                        .contains("NumericEquals")
                        .contains("TimestampGreaterThan"));

        String badTemplateAndResultPath = """
                {
                  "StartAt": "P",
                  "States": {
                    "P": {
                      "Type": "Pass",
                      "Parameters": {
                        "badKey.$": "notAPathOrIntrinsic",
                        "badIntrinsic.$": "States.Unknown(1)"
                      },
                      "ResultPath": "$.items[0]",
                      "End": true
                    }
                  }
                }
                """;
        assertThatThrownBy(() -> compiler.compile(badTemplateAndResultPath))
                .isInstanceOf(AslValidationException.class)
                .satisfies(ex -> assertThat(ex.getMessage())
                        .contains("badKey.$")
                        .contains("badIntrinsic.$")
                        .contains("ResultPath"));

        String badTaskAndFailAndStatesAll = """
                {
                  "StartAt": "T",
                  "States": {
                    "T": {
                      "Type": "Task",
                      "Resource": "mock://t",
                      "TimeoutSeconds": 10,
                      "HeartbeatSeconds": 10,
                      "Retry": [
                        { "ErrorEquals": ["States.ALL", "Other"] },
                        { "ErrorEquals": ["Custom"] }
                      ],
                      "Next": "F"
                    },
                    "F": {
                      "Type": "Fail",
                      "Error": "E",
                      "ErrorPath": "$.err"
                    },
                    "Unreachable": {
                      "Type": "Succeed"
                    }
                  }
                }
                """;
        assertThatThrownBy(() -> compiler.compile(badTaskAndFailAndStatesAll))
                .isInstanceOf(AslValidationException.class)
                .satisfies(ex -> assertThat(ex.getMessage())
                        .contains("HeartbeatSeconds")
                        .contains("States.ALL")
                        .contains("ErrorPath")
                        .contains("unreachable"));
    }
}
