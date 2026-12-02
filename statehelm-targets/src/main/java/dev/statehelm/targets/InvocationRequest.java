package dev.statehelm.targets;

import java.time.Duration;

/**
 * One task invocation.
 *
 * @param executionArn owning execution
 * @param stateName name of the Task state being run
 * @param resource target resource string from the state definition (for example an https URL or an
 *     SQS queue URL)
 * @param payloadJson effective input after {@code Parameters} processing, as JSON text
 * @param taskToken token to hand to the target for {@code .waitForTaskToken}, or {@code null} for
 *     a plain request/response call
 * @param timeout maximum time to wait for a synchronous response
 */
public record InvocationRequest(
        String executionArn,
        String stateName,
        String resource,
        String payloadJson,
        String taskToken,
        Duration timeout) {}
