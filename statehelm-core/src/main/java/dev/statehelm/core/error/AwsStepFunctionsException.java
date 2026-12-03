package dev.statehelm.core.error;

import dev.statehelm.core.api.SfnAction;
import java.util.Objects;

/**
 * Domain exception representing AWS Step Functions JSON 1.0 RPC errors.
 */
public class AwsStepFunctionsException extends RuntimeException {

    private final String errorType;
    private final int httpStatus;

    public AwsStepFunctionsException(String errorType, int httpStatus, String message) {
        super(message);
        this.errorType = Objects.requireNonNull(errorType, "errorType must not be null");
        this.httpStatus = httpStatus;
    }

    public AwsStepFunctionsException(String errorType, int httpStatus, String message, Throwable cause) {
        super(message, cause);
        this.errorType = Objects.requireNonNull(errorType, "errorType must not be null");
        this.httpStatus = httpStatus;
    }

    public String getErrorType() {
        return errorType;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    public static AwsStepFunctionsException invalidDefinition(String message) {
        return new AwsStepFunctionsException("InvalidDefinition", 400, message);
    }

    public static AwsStepFunctionsException stateMachineAlreadyExists(String message) {
        return new AwsStepFunctionsException("StateMachineAlreadyExists", 400, message);
    }

    public static AwsStepFunctionsException stateMachineDoesNotExist(String message) {
        return new AwsStepFunctionsException("StateMachineDoesNotExist", 400, message);
    }

    public static AwsStepFunctionsException executionAlreadyExists(String message) {
        return new AwsStepFunctionsException("ExecutionAlreadyExists", 400, message);
    }

    public static AwsStepFunctionsException executionDoesNotExist(String message) {
        return new AwsStepFunctionsException("ExecutionDoesNotExist", 400, message);
    }

    public static AwsStepFunctionsException invalidArn(String message) {
        return new AwsStepFunctionsException("InvalidArn", 400, message);
    }

    public static AwsStepFunctionsException invalidName(String message) {
        return new AwsStepFunctionsException("InvalidName", 400, message);
    }

    public static AwsStepFunctionsException invalidToken(String message) {
        return new AwsStepFunctionsException("InvalidToken", 400, message);
    }

    public static AwsStepFunctionsException taskDoesNotExist(String message) {
        return new AwsStepFunctionsException("TaskDoesNotExist", 400, message);
    }

    public static AwsStepFunctionsException taskTimedOut(String message) {
        return new AwsStepFunctionsException("TaskTimedOut", 400, message);
    }

    public static AwsStepFunctionsException validationException(String message) {
        return new AwsStepFunctionsException("ValidationException", 400, message);
    }

    public static AwsStepFunctionsException unknownOperation(String message) {
        return new AwsStepFunctionsException("UnknownOperationException", 400, message);
    }

    public static AwsStepFunctionsException missingAuthenticationToken(String message) {
        return new AwsStepFunctionsException("MissingAuthenticationTokenException", 403, message);
    }

    public static AwsStepFunctionsException unrecognizedClient(String message) {
        return new AwsStepFunctionsException("UnrecognizedClientException", 403, message);
    }

    public static AwsStepFunctionsException invalidSignature(String message) {
        return new AwsStepFunctionsException("InvalidSignatureException", 403, message);
    }

    public static AwsStepFunctionsException resourceNotFound(String message) {
        return new AwsStepFunctionsException("ResourceNotFound", 400, message);
    }

    public static AwsStepFunctionsException tooManyTags(String message) {
        return new AwsStepFunctionsException("TooManyTags", 400, message);
    }

    public static AwsStepFunctionsException notImplemented(SfnAction action) {
        return new AwsStepFunctionsException(
                "NotImplementedException",
                501,
                "Action not implemented yet: " + action.actionName()
        );
    }
}
