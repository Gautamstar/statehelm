package dev.statehelm.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import dev.statehelm.targets.SqsPort;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;

class AwsSqsPortTest {

    private static final String HTTPS = "https://sqs.us-east-1.amazonaws.com/123456789012/q";

    @Test
    void sendsMessageToQueue() {
        SqsClient client = mock(SqsClient.class);
        new AwsSqsPort(client, false).sendMessage(HTTPS, "{\"a\":1}");
        ArgumentCaptor<SendMessageRequest> req = ArgumentCaptor.forClass(SendMessageRequest.class);
        verify(client).sendMessage(req.capture());
        assertThat(req.getValue().queueUrl()).isEqualTo(HTTPS);
        assertThat(req.getValue().messageBody()).isEqualTo("{\"a\":1}");
    }

    @Test
    void rejectsHttpWithoutEndpointOverride() {
        SqsClient client = mock(SqsClient.class);
        assertThatThrownBy(() -> new AwsSqsPort(client, false).sendMessage("http://localhost:9324/q", "x"))
                .isInstanceOf(IllegalArgumentException.class);
        verify(client, never()).sendMessage(any(SendMessageRequest.class));
    }

    @Test
    void allowsHttpWithEndpointOverrideAndRejectsGarbage() {
        SqsClient client = mock(SqsClient.class);
        AwsSqsPort port = new AwsSqsPort(client, true);
        port.sendMessage("http://localhost:9324/q", "x");
        verify(client).sendMessage(any(SendMessageRequest.class));
        assertThatThrownBy(() -> port.sendMessage("file:///etc/passwd", "x"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> port.sendMessage("not a url", "x"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(StatehelmEngineConfig.class, StatehelmSqsConfig.class)
                .withBean(DataSource.class, () -> mock(DataSource.class))
                .withBean(MeterRegistry.class, SimpleMeterRegistry::new);
    }

    @Test
    void awsAdapterReplacesStubWhenEnabled() {
        runner().withPropertyValues(
                        "statehelm.sqs.enabled=true",
                        "statehelm.region=eu-west-1",
                        "statehelm.sqs.endpoint=http://localhost:9324",
                        "aws.accessKeyId=test", "aws.secretAccessKey=test")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(SqsPort.class);
                    assertThat(ctx.getBean(SqsPort.class)).isInstanceOf(AwsSqsPort.class);
                });
    }

    @Test
    void noAwsBeansWhenDisabled() {
        runner().run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(SqsClient.class);
            assertThat(ctx).doesNotHaveBean(SqsPort.class);
        });
    }
}
