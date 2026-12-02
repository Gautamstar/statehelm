package dev.statehelm.targets;

/**
 * Thrown by {@link SsrfGuard} when a target host resolves to a blocked or unresolvable address.
 */
public final class SsrfBlockedException extends RuntimeException {

    public SsrfBlockedException(String message) {
        super(message);
    }

    public SsrfBlockedException(String message, Throwable cause) {
        super(message, cause);
    }
}
