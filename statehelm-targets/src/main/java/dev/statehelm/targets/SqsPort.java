package dev.statehelm.targets;

/**
 * Outbound port for publishing task messages to an SQS queue.
 *
 * <p>Kept dependency-free so {@code statehelm-targets} does not require the AWS SDK; a concrete AWS
 * SDK v2 adapter can be wired at the application layer.
 */
@FunctionalInterface
public interface SqsPort {

    /** Sends a single message body to the target SQS queue URL. */
    void sendMessage(String queueUrl, String body);
}
