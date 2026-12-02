package dev.statehelm.core.asl;

import java.util.List;

/**
 * ASL {@code Retry} policy entry for {@code Task}, {@code Parallel}, and {@code Map} states.
 */
public record RetryRule(
        List<String> errorEquals,
        int intervalSeconds,
        int maxAttempts,
        double backoffRate,
        Integer maxDelaySeconds,
        String jitterStrategy
) {
    public RetryRule {
        errorEquals = errorEquals == null ? List.of() : List.copyOf(errorEquals);
    }
}
