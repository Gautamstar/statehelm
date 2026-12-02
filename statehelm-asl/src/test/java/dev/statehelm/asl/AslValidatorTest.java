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
}
