package dev.statehelm.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.statehelm.core.error.AwsStepFunctionsException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class ExecutionEventsSseControllerTest {

    private static final String VALID_ARN_1 = "arn:aws:states:us-east-1:000000000000:execution:OrderFlow:run-1";
    private static final String VALID_ARN_2 = "arn:aws:states:us-east-1:000000000000:execution:OrderFlow:run-2";

    @Test
    void rejectsInvalidExecutionArnFormatsWith400InvalidArn() {
        ExecutionEventsSseController controller = new ExecutionEventsSseController();

        List<String> invalidArns = List.of(
                "",
                "   ",
                "not-an-arn",
                "arn:aws:states:us-east-1:000:execution:sm:e1",
                "arn:aws:states:us-east-1:000000000000:stateMachine:sm",
                "arn:aws:s3:us-east-1:000000000000:execution:sm:e1",
                "arn:aws:states:US_EAST_1:000000000000:execution:sm:e1",
                "arn:aws:states:us-east-1:000000000000:execution:sm/bad:e1"
        );

        for (String badArn : invalidArns) {
            assertThatThrownBy(() -> controller.streamExecutionEvents(badArn))
                    .isInstanceOf(AwsStepFunctionsException.class)
                    .satisfies(ex -> {
                        AwsStepFunctionsException awsEx = (AwsStepFunctionsException) ex;
                        assertThat(awsEx.getHttpStatus()).isEqualTo(400);
                        assertThat(awsEx.getErrorType()).isEqualTo("InvalidArn");
                    });
        }
    }

    @Test
    void enforcesPerArnAndGlobalSubscriberCapsWith429TooManyRequests() {
        ExecutionEventsSseController controller = new ExecutionEventsSseController(2, 3);

        SseEmitter e1 = controller.streamExecutionEvents(VALID_ARN_1);
        SseEmitter e2 = controller.streamExecutionEvents(VALID_ARN_1);
        assertThat(controller.activeSubscriberCount(VALID_ARN_1)).isEqualTo(2);
        assertThat(controller.totalActiveSubscribers()).isEqualTo(2);

        // 3rd subscriber on same ARN exceeds per-ARN cap (2) -> 429
        assertThatThrownBy(() -> controller.streamExecutionEvents(VALID_ARN_1))
                .isInstanceOf(AwsStepFunctionsException.class)
                .satisfies(ex -> {
                    AwsStepFunctionsException awsEx = (AwsStepFunctionsException) ex;
                    assertThat(awsEx.getHttpStatus()).isEqualTo(429);
                    assertThat(awsEx.getErrorType()).isEqualTo("TooManyRequestsException");
                });
        assertThat(controller.totalActiveSubscribers()).isEqualTo(2);

        // 1st subscriber on ARN 2 reaches global cap (3) -> succeeds
        SseEmitter e3 = controller.streamExecutionEvents(VALID_ARN_2);
        assertThat(controller.totalActiveSubscribers()).isEqualTo(3);

        // Next subscriber on ARN 2 exceeds global cap (3) -> 429
        assertThatThrownBy(() -> controller.streamExecutionEvents(VALID_ARN_2))
                .isInstanceOf(AwsStepFunctionsException.class)
                .satisfies(ex -> {
                    AwsStepFunctionsException awsEx = (AwsStepFunctionsException) ex;
                    assertThat(awsEx.getHttpStatus()).isEqualTo(429);
                    assertThat(awsEx.getErrorType()).isEqualTo("TooManyRequestsException");
                });

        // Removing e1 is idempotent and frees both per-ARN and global capacity
        controller.removeSubscriber(VALID_ARN_1, e1);
        controller.removeSubscriber(VALID_ARN_1, e1);
        assertThat(controller.activeSubscriberCount(VALID_ARN_1)).isEqualTo(1);
        assertThat(controller.totalActiveSubscribers()).isEqualTo(2);

        SseEmitter e4 = controller.streamExecutionEvents(VALID_ARN_1);
        assertThat(e4).isNotNull();
        assertThat(controller.activeSubscriberCount(VALID_ARN_1)).isEqualTo(2);
        assertThat(controller.totalActiveSubscribers()).isEqualTo(3);

        controller.removeSubscriber(VALID_ARN_1, e2);
        controller.removeSubscriber(VALID_ARN_1, e4);
        controller.removeSubscriber(VALID_ARN_2, e3);
        assertThat(controller.totalActiveSubscribers()).isZero();
    }

    @Test
    void publishEventEvictsTimedOutAndBrokenEmittersWhileDeliveringToHealthySubscribers() {
        ExecutionEventsSseController controller = new ExecutionEventsSseController();

        SseEmitter illegalStateEmitter = new SseEmitter(1_000L) {
            @Override
            public void send(SseEventBuilder builder) {
                throw new IllegalStateException("ResponseBodyEmitter has already completed");
            }

            @Override
            public void completeWithError(Throwable ex) {
                throw new IllegalStateException("Already completed");
            }
        };

        List<SseEmitter.SseEventBuilder> deliveredEvents = new ArrayList<>();
        SseEmitter healthyEmitter = new SseEmitter(60_000L) {
            @Override
            public void send(SseEventBuilder builder) {
                deliveredEvents.add(builder);
            }
        };

        SseEmitter brokenPipeEmitter = new SseEmitter(1_000L) {
            @Override
            public void send(SseEventBuilder builder) throws IOException {
                throw new IOException("Broken pipe");
            }
        };

        controller.registerSubscriber(VALID_ARN_1, illegalStateEmitter);
        controller.registerSubscriber(VALID_ARN_1, healthyEmitter);
        controller.registerSubscriber(VALID_ARN_1, brokenPipeEmitter);
        assertThat(controller.activeSubscriberCount(VALID_ARN_1)).isEqualTo(3);
        assertThat(controller.totalActiveSubscribers()).isEqualTo(3);

        controller.publishEvent(VALID_ARN_1, "stateEntered", Map.of("state", "ChargeCard"));

        assertThat(deliveredEvents).hasSize(1);
        assertThat(controller.activeSubscriberCount(VALID_ARN_1)).isEqualTo(1);
        assertThat(controller.totalActiveSubscribers()).isEqualTo(1);
    }

    @Test
    void concurrentSubscribeAndRemoveNeverOrphansEmitterOrCorruptsCounts() throws Exception {
        ExecutionEventsSseController controller = new ExecutionEventsSseController(64, 128);
        int threads = 12;
        int iterationsPerThread = 100;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    startLatch.await();
                    for (int i = 0; i < iterationsPerThread; i++) {
                        SseEmitter emitter = new SseEmitter(60_000L);
                        controller.registerSubscriber(VALID_ARN_1, emitter);
                        controller.publishEvent(VALID_ARN_1, "tick", Map.of("i", i));
                        controller.removeSubscriber(VALID_ARN_1, emitter);
                    }
                    return null;
                }));
            }

            startLatch.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }

            // Register one final emitter right after churn and verify it is tracked and receives events
            List<SseEmitter.SseEventBuilder> received = new ArrayList<>();
            SseEmitter survivor = new SseEmitter(60_000L) {
                @Override
                public void send(SseEventBuilder builder) {
                    received.add(builder);
                }
            };
            controller.registerSubscriber(VALID_ARN_1, survivor);
            assertThat(controller.activeSubscriberCount(VALID_ARN_1)).isEqualTo(1);
            assertThat(controller.totalActiveSubscribers()).isEqualTo(1);

            controller.publishEvent(VALID_ARN_1, "done", Map.of("ok", true));
            assertThat(received).hasSize(1);

            controller.removeSubscriber(VALID_ARN_1, survivor);
            assertThat(controller.activeSubscriberCount(VALID_ARN_1)).isZero();
            assertThat(controller.totalActiveSubscribers()).isZero();
        } finally {
            pool.shutdownNow();
        }
    }
}
