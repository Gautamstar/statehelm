package dev.statehelm.engine;

/**
 * Thrown inside a transition transaction when the step no longer belongs to the caller (its lease
 * expired and it was reaped or re-claimed, or its barrier was cancelled). The transaction rolls
 * back so a stale worker can never change execution state.
 */
final class StaleStepException extends RuntimeException {

    StaleStepException(String message) {
        super(message, null, false, false);
    }
}
