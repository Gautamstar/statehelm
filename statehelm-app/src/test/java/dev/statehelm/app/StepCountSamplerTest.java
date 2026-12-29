package dev.statehelm.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.statehelm.engine.ExecutionEngine.StepCounts;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class StepCountSamplerTest {

    private static final Duration INTERVAL = Duration.ofMillis(400);

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private StepCountSampler started(Supplier<StepCounts> source) {
        StepCountSampler sampler = new StepCountSampler(source, INTERVAL, registry);
        sampler.start();
        return sampler;
    }

    private double pending() {
        return registry.get("statehelm.steps.pending").gauge().value();
    }

    private double inFlight() {
        return registry.get("statehelm.steps.in.flight").gauge().value();
    }

    @Test
    void readingAGaugeNeverWaitsForASampleThatHangs() throws Exception {
        CountDownLatch hang = new CountDownLatch(1);
        try (var sampler = started(() -> {
            try {
                hang.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return new StepCounts(1, 1);
        })) {
            long before = System.nanoTime();
            assertThat(pending()).isNaN();
            assertThat(inFlight()).isNaN();
            assertThat(Duration.ofNanos(System.nanoTime() - before)).isLessThan(INTERVAL);
        }
    }

    @Test
    void lastValueSurvivesAShortOutageThenTurnsToNanAndRecovers() {
        AtomicBoolean down = new AtomicBoolean();
        try (var sampler = started(() -> {
            if (down.get()) {
                throw new IllegalStateException("postgres is down");
            }
            return new StepCounts(7, 3);
        })) {
            await().atMost(Duration.ofSeconds(5)).until(() -> pending() == 7 && inFlight() == 3);
            down.set(true);
            assertThat(pending()).isEqualTo(7);
            await().atMost(Duration.ofSeconds(5)).until(() -> Double.isNaN(pending()) && Double.isNaN(inFlight()));
            down.set(false);
            await().atMost(Duration.ofSeconds(5)).until(() -> pending() == 7 && inFlight() == 3);
        }
    }
}
