package dev.statehelm.targets;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TaskInvokerRouterTest {

    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://sqs.us-east-1.amazonaws.com/123456789012/orders",
                "https://sqs.eu-west-1.amazonaws.com.cn/123456789012/orders",
                "https://queue.amazonaws.com/123456789012/legacy",
                "sqs://local/my-queue",
                "arn:aws:sqs:us-east-1:123456789012:orders",
                "arn:aws:states:::sqs:sendMessage.waitForTaskToken"
            })
    void routesSqsResourcesToSqsInvoker(String resource) {
        AtomicReference<String> routedTo = new AtomicReference<>();
        TaskInvoker http =
                req -> {
                    routedTo.set("http");
                    return new InvocationResult.Success("{}");
                };
        TaskInvoker sqs =
                req -> {
                    routedTo.set("sqs");
                    return new InvocationResult.WaitingForToken();
                };

        TaskInvokerRouter router = new TaskInvokerRouter(http, sqs);
        InvocationResult result =
                router.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "Enqueue",
                                resource,
                                "{}",
                                "tok-1",
                                Duration.ofSeconds(5)));

        assertThat(routedTo.get()).isEqualTo("sqs");
        assertThat(result).isEqualTo(new InvocationResult.WaitingForToken());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://api.example.com/v1/tasks",
                "http://service.internal.example/run",
                "https://hooks.example.org:8443/callback?x=1"
            })
    void routesHttpResourcesToHttpInvoker(String resource) {
        AtomicReference<String> routedTo = new AtomicReference<>();
        TaskInvoker http =
                req -> {
                    routedTo.set("http");
                    return new InvocationResult.Success("{\"ok\":true}");
                };
        TaskInvoker sqs =
                req -> {
                    routedTo.set("sqs");
                    return new InvocationResult.WaitingForToken();
                };

        TaskInvokerRouter router = new TaskInvokerRouter(http, sqs);
        InvocationResult result =
                router.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "CallHttp",
                                resource,
                                "{}",
                                null,
                                Duration.ofSeconds(5)));

        assertThat(routedTo.get()).isEqualTo("http");
        assertThat(result).isEqualTo(new InvocationResult.Success("{\"ok\":true}"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "   ",
                "ftp://example.com/file",
                "arn:aws:lambda:us-east-1:123456789012:function:hello",
                "not a valid uri"
            })
    void returnsFailureForUnsupportedResources(String resource) {
        TaskInvoker failIfCalled =
                req -> {
                    throw new AssertionError("Should not dispatch unsupported resource");
                };
        TaskInvokerRouter router = new TaskInvokerRouter(failIfCalled, failIfCalled);

        InvocationResult result =
                router.invoke(
                        new InvocationRequest(
                                "arn:exec:1",
                                "Unknown",
                                resource,
                                "{}",
                                null,
                                Duration.ofSeconds(5)));

        assertThat(result).isInstanceOf(InvocationResult.Failure.class);
        assertThat(((InvocationResult.Failure) result).error())
                .isEqualTo(HttpTaskInvoker.ERROR_TASK_FAILED);
    }

    @Test
    void returnsFailureForNullRequest() {
        TaskInvoker noop = req -> new InvocationResult.Success("{}");
        TaskInvokerRouter router = new TaskInvokerRouter(noop, noop);

        InvocationResult result = router.invoke(null);

        assertThat(result).isInstanceOf(InvocationResult.Failure.class);
    }
}
