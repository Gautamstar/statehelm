package dev.statehelm.targets;

/**
 * Contract between the engine and the task targets. The engine calls {@link #invoke} for each
 * {@code Task} state; implementations (HTTP, SQS) run the call and report the outcome.
 *
 * <p>Implementations must be safe to call from many virtual threads at once and must never throw
 * for a target-side failure: map it to {@link InvocationResult.Failure} so the engine can apply
 * {@code Retry}/{@code Catch}.
 */
public interface TaskInvoker {

    /** Runs one task invocation and returns its outcome. */
    InvocationResult invoke(InvocationRequest request);
}
