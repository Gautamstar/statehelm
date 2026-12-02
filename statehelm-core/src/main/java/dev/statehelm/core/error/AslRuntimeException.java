package dev.statehelm.core.error;

import java.util.Objects;

/**
 * Runtime execution error surfaced inside an ASL state machine (for example {@code States.Runtime}
 * or {@code States.NoChoiceMatched}) that may be matched by {@code Retry} or {@code Catch} rules.
 */
public class AslRuntimeException extends RuntimeException {

    private final String errorCode;
    private final String causeMessage;

    public AslRuntimeException(String errorCode, String causeMessage) {
        super(errorCode + ": " + causeMessage);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
        this.causeMessage = causeMessage == null ? "" : causeMessage;
    }

    public AslRuntimeException(String errorCode, String causeMessage, Throwable cause) {
        super(errorCode + ": " + causeMessage, cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode must not be null");
        this.causeMessage = causeMessage == null ? "" : causeMessage;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public String getCauseMessage() {
        return causeMessage;
    }
}
