package dev.statehelm.asl;

import dev.statehelm.core.asl.RetryRule;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;

/**
 * Evaluates ASL {@code Retry} and {@code Catch} error matching and exponential backoff with
 * optional {@code FULL} jitter.
 */
public final class RetryPolicy {

    private final RandomGenerator random;

    public RetryPolicy() {
        this(ThreadLocalRandom.current());
    }

    public RetryPolicy(RandomGenerator random) {
        this.random = Objects.requireNonNull(random, "random must not be null");
    }

    /**
     * Checks whether {@code errorEquals} matches {@code errorCode} according to ASL semantics.
     *
     * <p>{@code States.Runtime} is terminal and never matches any {@code Retry} or {@code Catch}
     * rule. {@code States.ALL} and {@code States.TaskFailed} never match
     * {@code States.DataLimitExceeded}. {@code States.TaskFailed} matches any other Task error
     * except {@code States.Timeout} and {@code States.Permissions}.
     */
    public boolean matchesError(List<String> errorEquals, String errorCode, boolean isTaskState) {
        if (errorEquals == null || errorEquals.isEmpty() || errorCode == null) {
            return false;
        }
        if ("States.Runtime".equals(errorCode)) {
            return false;
        }
        boolean isDataLimitExceeded = "States.DataLimitExceeded".equals(errorCode);
        for (String candidate : errorEquals) {
            if ("States.ALL".equals(candidate) && !isDataLimitExceeded) {
                return true;
            }
            if ("States.TaskFailed".equals(candidate)
                    && isTaskState
                    && !isDataLimitExceeded
                    && !"States.Timeout".equals(errorCode)
                    && !"States.Permissions".equals(errorCode)) {
                return true;
            }
            if (candidate.equals(errorCode)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Computes the retry backoff delay in seconds for the given 1-based retry {@code attempt}.
     */
    public long computeDelaySeconds(RetryRule rule, int attempt) {
        Objects.requireNonNull(rule, "rule must not be null");
        if (attempt <= 0) {
            return 0;
        }
        double computed = rule.intervalSeconds() * Math.pow(rule.backoffRate(), attempt - 1);
        long delay = Double.isInfinite(computed) || computed >= Long.MAX_VALUE
                ? Long.MAX_VALUE
                : Math.round(computed);

        if (rule.maxDelaySeconds() != null) {
            delay = Math.min(delay, rule.maxDelaySeconds());
        }
        if (delay <= 0) {
            return 0;
        }
        if ("FULL".equals(rule.jitterStrategy())) {
            return random.nextLong(0, delay + 1);
        }
        return delay;
    }
}
