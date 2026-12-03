package dev.statehelm.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.targets.InvocationRequest;
import dev.statehelm.targets.InvocationResult;
import dev.statehelm.targets.SqsTaskInvoker;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;

/**
 * Runs {@link SqsTaskInvoker} and {@link AwsSqsPort} against a real SQS-compatible server
 * (ElasticMQ in a container). This is not AWS SQS itself. Skipped when Docker is unavailable.
 */
@Testcontainers(disabledWithoutDocker = true)
class SqsRealQueueTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static GenericContainer<?> elasticMq;
    private static SqsClient client;
    private static SqsTaskInvoker invoker;

    @BeforeAll
    static void start() {
        elasticMq = new GenericContainer<>(DockerImageName.parse("softwaremill/elasticmq-native:1.7.1"))
                .withExposedPorts(9324);
        elasticMq.start();
        URI endpoint = URI.create("http://" + elasticMq.getHost() + ":" + elasticMq.getMappedPort(9324));
        client = SqsClient.builder()
                .region(Region.US_EAST_1)
                .endpointOverride(endpoint)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("x", "x")))
                .httpClient(UrlConnectionHttpClient.create())
                .build();
        invoker = new SqsTaskInvoker(new AwsSqsPort(client, true));
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.close();
        }
        if (elasticMq != null) {
            elasticMq.stop();
        }
    }

    private static String newQueue(String name) {
        return client.createQueue(b -> b.queueName(name)).queueUrl();
    }

    private static List<Message> receive(String queueUrl) {
        return client.receiveMessage(ReceiveMessageRequest.builder()
                        .queueUrl(queueUrl)
                        .waitTimeSeconds(5)
                        .maxNumberOfMessages(1)
                        .build())
                .messages();
    }

    private static InvocationRequest request(String queueUrl, String payload, String token) {
        return new InvocationRequest("arn:exec", "Send", queueUrl, payload, token, Duration.ofSeconds(5));
    }

    @Test
    void deliversTaskPayloadToRealQueueAndSucceeds() throws Exception {
        String queue = newQueue("plain-task");
        InvocationResult result = invoker.invoke(request(queue, "{\"orderId\":42}", null));

        assertThat(result).isInstanceOf(InvocationResult.Success.class);
        List<Message> messages = receive(queue);
        assertThat(messages).hasSize(1);
        JsonNode body = MAPPER.readTree(messages.get(0).body());
        assertThat(body.get("orderId").asInt()).isEqualTo(42);
        assertThat(body.has("taskToken")).isFalse();
    }

    @Test
    void waitForTaskTokenMessageCarriesTokenInBodyAndReturnsWaiting() throws Exception {
        String queue = newQueue("token-task");
        InvocationResult result = invoker.invoke(request(queue, "{\"orderId\":7}", "tok-123"));

        assertThat(result).isInstanceOf(InvocationResult.WaitingForToken.class);
        List<Message> messages = receive(queue);
        assertThat(messages).hasSize(1);
        JsonNode body = MAPPER.readTree(messages.get(0).body());
        assertThat(body.get("taskToken").asText()).isEqualTo("tok-123");
        assertThat(body.get("orderId").asInt()).isEqualTo(7);
    }

    @Test
    void missingQueueSurfacesAsTaskFailure() {
        String missing = newQueue("soon-gone");
        client.deleteQueue(b -> b.queueUrl(missing));

        InvocationResult result = invoker.invoke(request(missing, "{}", null));

        assertThat(result).isInstanceOf(InvocationResult.Failure.class);
    }
}
