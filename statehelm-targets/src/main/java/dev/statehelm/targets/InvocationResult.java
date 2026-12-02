package dev.statehelm.targets;

/** Outcome of a {@link TaskInvoker#invoke} call. */
public sealed interface InvocationResult {

    /** The target answered; {@code outputJson} is the raw result as JSON text. */
    record Success(String outputJson) implements InvocationResult {}

    /** The call failed; {@code error} is the ASL error name (for example {@code States.TaskFailed}). */
    record Failure(String error, String cause) implements InvocationResult {}

    /**
     * The request was delivered with a task token and the result will arrive later through
     * {@code SendTaskSuccess}/{@code SendTaskFailure}.
     */
    record WaitingForToken() implements InvocationResult {}
}
