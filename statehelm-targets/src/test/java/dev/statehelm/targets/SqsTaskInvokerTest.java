package dev.statehelm.targets;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SqsTaskInvokerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record SentMessage(String queueUrl, String body) {}

    private static final class FakeSqsPort implements SqsPort {
        final List<SentMessage> sent = new ArrayList<>();
        RuntimeException failure;

        @Override
        public void sendMessage(String queueUrl, String body) {
            if (failure != null) {
                throw failure;
            }
            sent.add(new SentMessage(queueUrl, body));
        }
    }

    @Test
    void sendsPayloadWithTaskTokenAndReturnsWaitingForToken() throws Exception {
        FakeSqsPort fakeSqs = new FakeSqsPort();
        SqsTaskInvoker invoker = new SqsTaskInvoker(fakeSqs);
        String queueUrl = "https://sqs.us-east-1.amazonaws.com/123456789012/orders";

        InvocationResult result =
                invoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "EnqueueOrder",
                                queueUrl,
                                "{\"orderId\":42}",
                                "token-xyz",
                                Duration.ofSeconds(10)));

        assertThat(result).isEqualTo(new InvocationResult.WaitingForToken());
        assertThat(fakeSqs.sent).hasSize(1);
        SentMessage msg = fakeSqs.sent.getFirst();
        assertThat(msg.queueUrl()).isEqualTo(queueUrl);
        JsonNode json = MAPPER.readTree(msg.body());
        assertThat(json.get("orderId").asInt()).isEqualTo(42);
        assertThat(json.get("taskToken").asText()).isEqualTo("token-xyz");
    }

    @Test
    void wrapsNonObjectPayloadWithTaskToken() throws Exception {
        FakeSqsPort fakeSqs = new FakeSqsPort();
        SqsTaskInvoker invoker = new SqsTaskInvoker(fakeSqs);

        InvocationResult result =
                invoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "EnqueueBatch",
                                "sqs://local/batch-queue",
                                "[1,2,3]",
                                "token-batch",
                                Duration.ofSeconds(10)));

        assertThat(result).isEqualTo(new InvocationResult.WaitingForToken());
        JsonNode json = MAPPER.readTree(fakeSqs.sent.getFirst().body());
        assertThat(json.get("taskToken").asText()).isEqualTo("token-batch");
        assertThat(json.get("input").isArray()).isTrue();
        assertThat(json.get("input")).hasSize(3);
    }

    @Test
    void mapsSqsPortExceptionToStatesTaskFailed() {
        FakeSqsPort fakeSqs = new FakeSqsPort();
        fakeSqs.failure = new IllegalStateException("Queue does not exist");
        SqsTaskInvoker invoker = new SqsTaskInvoker(fakeSqs);

        InvocationResult result =
                invoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "EnqueueOrder",
                                "https://sqs.us-east-1.amazonaws.com/123456789012/missing",
                                "{}",
                                "token-1",
                                Duration.ofSeconds(10)));

        assertThat(result).isInstanceOf(InvocationResult.Failure.class);
        InvocationResult.Failure failure = (InvocationResult.Failure) result;
        assertThat(failure.error()).isEqualTo(HttpTaskInvoker.ERROR_TASK_FAILED);
        assertThat(failure.cause()).contains("Queue does not exist");
    }

    @Test
    void rejectsBlankResourceAndMalformedJson() {
        FakeSqsPort fakeSqs = new FakeSqsPort();
        SqsTaskInvoker invoker = new SqsTaskInvoker(fakeSqs);

        InvocationResult blankRes =
                invoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1", "Task", "   ", "{}", "tok", Duration.ofSeconds(5)));
        InvocationResult badJson =
                invoker.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "Task",
                                "sqs://local/q",
                                "{not-json",
                                "tok",
                                Duration.ofSeconds(5)));

        assertThat(blankRes).isInstanceOf(InvocationResult.Failure.class);
        assertThat(badJson).isInstanceOf(InvocationResult.Failure.class);
        assertThat(fakeSqs.sent).isEmpty();
    }
}
