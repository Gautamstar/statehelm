package dev.statehelm.asl;

import static org.assertj.core.api.Assertions.assertThat;

import dev.statehelm.core.asl.RetryRule;
import java.util.List;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

class RetryPolicyTest {

    @Test
    void matchesTaskFailedAndStatesAllSemantics() {
        RetryPolicy policy = new RetryPolicy();

        assertThat(policy.matchesError(List.of("States.ALL"), "CustomError", false)).isTrue();
        assertThat(policy.matchesError(List.of("States.TaskFailed"), "CustomError", true)).isTrue();
        assertThat(policy.matchesError(List.of("States.TaskFailed"), "States.Timeout", true)).isFalse();
        assertThat(policy.matchesError(List.of("States.TaskFailed"), "States.Permissions", true)).isFalse();
        assertThat(policy.matchesError(List.of("States.TaskFailed"), "CustomError", false)).isFalse();
        assertThat(policy.matchesError(List.of("CustomA", "CustomB"), "CustomB", true)).isTrue();
        assertThat(policy.matchesError(List.of("CustomA"), "CustomB", true)).isFalse();

        assertThat(policy.matchesError(List.of("States.ALL"), "States.Runtime", true)).isFalse();
        assertThat(policy.matchesError(List.of("States.TaskFailed"), "States.Runtime", true)).isFalse();
        assertThat(policy.matchesError(List.of("States.Runtime"), "States.Runtime", true)).isFalse();
        assertThat(policy.matchesError(List.of("States.ALL"), "States.DataLimitExceeded", true)).isFalse();
        assertThat(policy.matchesError(List.of("States.TaskFailed"), "States.DataLimitExceeded", true)).isFalse();
        assertThat(policy.matchesError(List.of("States.DataLimitExceeded"), "States.DataLimitExceeded", true)).isTrue();
    }

    @Test
    void computesExponentialBackoffWithCapAndFullJitter() {
        RetryRule noJitter = new RetryRule(List.of("States.ALL"), 2, 4, 2.0, 5, "NONE");
        RetryPolicy deterministic = new RetryPolicy(new FixedZeroRandom());

        assertThat(deterministic.computeDelaySeconds(noJitter, 1)).isEqualTo(2);
        assertThat(deterministic.computeDelaySeconds(noJitter, 2)).isEqualTo(4);
        assertThat(deterministic.computeDelaySeconds(noJitter, 3)).isEqualTo(5);

        RetryRule fullJitter = new RetryRule(List.of("States.ALL"), 4, 3, 2.0, 10, "FULL");
        assertThat(deterministic.computeDelaySeconds(fullJitter, 2)).isEqualTo(0);
    }

    private static final class FixedZeroRandom implements RandomGenerator {
        @Override
        public long nextLong() {
            return 0L;
        }

        @Override
        public long nextLong(long origin, long bound) {
            return origin;
        }
    }
}
