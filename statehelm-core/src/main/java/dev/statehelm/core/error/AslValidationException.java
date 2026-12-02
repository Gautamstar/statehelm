package dev.statehelm.core.error;

import java.util.List;

/**
 * Thrown when compiling or validating an ASL state machine definition fails.
 */
public class AslValidationException extends AwsStepFunctionsException {

    private final List<String> errors;

    public AslValidationException(String message) {
        this(List.of(message));
    }

    public AslValidationException(List<String> errors) {
        super("InvalidDefinition", 400, formatMessage(errors));
        this.errors = errors == null ? List.of() : List.copyOf(errors);
    }

    public List<String> getErrors() {
        return errors;
    }

    private static String formatMessage(List<String> errors) {
        if (errors == null || errors.isEmpty()) {
            return "Invalid ASL state machine definition";
        }
        return String.join("; ", errors);
    }
}
