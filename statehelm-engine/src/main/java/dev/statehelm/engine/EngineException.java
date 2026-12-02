package dev.statehelm.engine;

/** Error raised by {@link ExecutionEngine}; {@code code} is an AWS-style error name the API layer can map. */
public class EngineException extends RuntimeException {

    private final String code;

    public EngineException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
