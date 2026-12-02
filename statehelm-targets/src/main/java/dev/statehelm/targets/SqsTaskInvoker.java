package dev.statehelm.targets;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Objects;

/**
 * {@link TaskInvoker} implementation that publishes task payloads to an SQS queue via
 * {@link SqsPort}.
 *
 * <p>Injects {@code taskToken} into the JSON message body when present and returns
 * {@link InvocationResult.WaitingForToken} once the queue accepts the message.
 */
public final class SqsTaskInvoker implements TaskInvoker {

    private final SqsPort sqsPort;
    private final ObjectMapper objectMapper;

    public SqsTaskInvoker(SqsPort sqsPort) {
        this(sqsPort, new ObjectMapper());
    }

    public SqsTaskInvoker(SqsPort sqsPort, ObjectMapper objectMapper) {
        this.sqsPort = Objects.requireNonNull(sqsPort, "sqsPort must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @Override
    public InvocationResult invoke(InvocationRequest request) {
        if (request == null || request.resource() == null || request.resource().isBlank()) {
            return new InvocationResult.Failure(
                    HttpTaskInvoker.ERROR_TASK_FAILED, "SQS queue resource is blank");
        }

        String messageBody;
        try {
            messageBody =
                    TaskPayloads.withTaskToken(
                            objectMapper, request.payloadJson(), request.taskToken());
        } catch (JsonProcessingException e) {
            return new InvocationResult.Failure(
                    HttpTaskInvoker.ERROR_TASK_FAILED, "Invalid JSON payload: " + e.getMessage());
        }

        try {
            sqsPort.sendMessage(request.resource().trim(), messageBody);
            return request.taskToken() == null
                    ? new InvocationResult.Success("{}")
                    : new InvocationResult.WaitingForToken();
        } catch (RuntimeException e) {
            String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return new InvocationResult.Failure(
                    HttpTaskInvoker.ERROR_TASK_FAILED, "SQS sendMessage failed: " + message);
        }
    }
}
