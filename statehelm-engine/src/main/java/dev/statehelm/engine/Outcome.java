package dev.statehelm.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.List;

/** Result of interpreting one state; applied to the database by {@link TransitionService}. */
sealed interface Outcome {

    /** An error that was caught or retried, kept for the event history. */
    record ErrorInfo(String error, String cause) {}

    /** Continue with {@code state} using {@code output}; {@code caught} is set when a Catch rule fired. */
    record Next(String state, JsonNode output, ErrorInfo caught) implements Outcome {}

    /** The state machine (or the current branch) ended with {@code output}. */
    record End(JsonNode output) implements Outcome {}

    /** The state failed for good (no Retry or Catch applied). */
    record Fail(String error, String cause) implements Outcome {}

    /**
     * Run this same step again at {@code availableAt} with the new retry state: used for durable
     * {@code Wait} and for {@code Retry} backoff. {@code retried} is set for retries.
     */
    record Defer(Instant availableAt, ObjectNode retryState, ErrorInfo retried) implements Outcome {}

    /** The task was handed off with a token; the step parks until the token is resolved. */
    record AwaitToken(String token) implements Outcome {}

    /** Start branches of a Parallel or Map state behind a join barrier. */
    record Fork(List<BranchSpec> branches, int maxConcurrency, String nextState) implements Outcome {}

    /** One branch of a fork: its start state, input and the context persisted with its step jobs. */
    record BranchSpec(int index, String startAt, JsonNode input, ObjectNode contextJson) {}
}
