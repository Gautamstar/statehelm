package dev.statehelm.core.asl;

import java.util.List;

/**
 * ASL {@code Catch} fallback entry for {@code Task}, {@code Parallel}, and {@code Map} states.
 */
public record CatchRule(
        List<String> errorEquals,
        PathSpec resultPath,
        String next
) {
    public CatchRule {
        errorEquals = errorEquals == null ? List.of() : List.copyOf(errorEquals);
        resultPath = resultPath == null ? PathSpec.ROOT : resultPath;
    }
}
