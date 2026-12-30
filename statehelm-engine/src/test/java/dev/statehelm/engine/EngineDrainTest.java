package dev.statehelm.engine;

import static org.assertj.core.api.Assertions.assertThat;

import dev.statehelm.targets.InvocationRequest;
import dev.statehelm.targets.InvocationResult;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

class EngineDrainTest {

    private static final String DEF = """
            {"StartAt":"T","States":{
              "T":{"Type":"Task","Resource":"https://example.test/slow","Next":"Done"},
              "Done":{"Type":"Succeed"}}}""";

    private static final List<String> FULL_HISTORY = List.of(
            "ExecutionStarted", "TaskStateEntered", "TaskStateExited",
            "SucceedStateEntered", "SucceedStateExited", "ExecutionSucceeded");

    private final CountDownLatch invoked = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    private InvocationResult blockUntilReleased(InvocationRequest r) {
        invoked.countDown();
        try {
            release.await();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        return new InvocationResult.Success("{\"ok\":true}");
    }

    @Test
    void drainLetsTheRunningStepCommitAndClaimsNothingNew() throws Exception {
        try (var h = new EngineHarness(DEF)) {
            h.invoker.handler = this::blockUntilReleased;
            h.engine.start();
            String arn = h.start("{}");
            assertThat(invoked.await(10, TimeUnit.SECONDS)).isTrue();

            var drain = CompletableFuture.supplyAsync(() -> h.engine.drain(Duration.ofSeconds(20)));
            Thread.sleep(300);
            String late = h.start("{}");
            Thread.sleep(600); // three poll intervals
            assertThat(drain).isNotDone();
            assertThat(jobs(h, late)).containsExactly("T PENDING 0");

            release.countDown();
            assertThat(drain.get(10, TimeUnit.SECONDS)).isTrue();
            assertThat(jobs(h, arn)).containsExactlyInAnyOrder("T DONE 1", "Done PENDING 0");

            try (var next = new ExecutionEngine(TestDb.dataSource(), h.invoker, h.config.withWorkerId("next"))) {
                next.start();
                await(() -> "SUCCEEDED".equals(h.status(arn)) && "SUCCEEDED".equals(h.status(late)));
            }
            assertThat(h.eventTypes(arn)).isEqualTo(FULL_HISTORY);
            assertThat(h.invoker.requests).hasSize(2); // one call per execution, none repeated
        }
    }

    @Test
    void stepThatOutlivesTheDrainKeepsItsLeaseAndRunsAgainOnAnotherReplica() throws Exception {
        try (var h = new EngineHarness(DEF)) {
            h.invoker.handler = this::blockUntilReleased;
            h.engine.start();
            String arn = h.start("{}");
            assertThat(invoked.await(10, TimeUnit.SECONDS)).isTrue();

            long before = System.nanoTime();
            assertThat(h.engine.drain(Duration.ofMillis(500))).isFalse();
            assertThat(Duration.ofNanos(System.nanoTime() - before)).isLessThan(Duration.ofSeconds(5));
            assertThat(leaseIsValid(h)).isTrue();

            // The invocation ends after the deadline: its result is dropped, the row is untouched.
            release.countDown();
            Thread.sleep(500);
            assertThat(jobs(h, arn)).containsExactly("T IN_FLIGHT 1");
            assertThat(h.eventTypes(arn)).containsExactly("ExecutionStarted");

            h.jdbc.sql("UPDATE step_jobs SET lease_until = NOW() - INTERVAL '1 second'").update();
            try (var next = new ExecutionEngine(TestDb.dataSource(), h.invoker, h.config.withWorkerId("next"))) {
                next.start();
                await(() -> "SUCCEEDED".equals(h.status(arn)));
            }
            assertThat(h.eventTypes(arn)).isEqualTo(FULL_HISTORY);
        }
    }

    @Test
    void taskErrorCausedByClosingTheEngineIsNotRecordedAsAWorkflowFailure() throws Exception {
        try (var h = new EngineHarness(DEF)) {
            h.invoker.handler = r -> {
                blockUntilReleased(r);
                throw new IllegalStateException("client closed");
            };
            h.engine.start();
            String arn = h.start("{}");
            assertThat(invoked.await(10, TimeUnit.SECONDS)).isTrue();

            h.engine.close();
            release.countDown();
            Thread.sleep(500);
            assertThat(h.status(arn)).isEqualTo("RUNNING");
            assertThat(jobs(h, arn)).containsExactly("T IN_FLIGHT 1");
        }
    }

    @Test
    void idleEngineDrainsAtOnce() {
        try (var h = new EngineHarness(DEF)) {
            h.engine.start();
            long before = System.nanoTime();
            assertThat(h.engine.drain(Duration.ofSeconds(20))).isTrue();
            assertThat(Duration.ofNanos(System.nanoTime() - before)).isLessThan(Duration.ofSeconds(3));
        }
    }

    private static List<String> jobs(EngineHarness h, String arn) {
        return h.jdbc.sql("SELECT state_name || ' ' || status || ' ' || attempt FROM step_jobs WHERE execution_arn = :a")
                .param("a", arn).query(String.class).list();
    }

    private static boolean leaseIsValid(EngineHarness h) {
        return h.jdbc.sql("SELECT bool_and(lease_until > NOW()) FROM step_jobs").query(Boolean.class).single();
    }

    private static void await(BooleanSupplier done) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!done.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition met within 20 s").isLessThan(deadline);
            Thread.sleep(50);
        }
    }
}
