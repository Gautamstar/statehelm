package dev.statehelm.core.asl;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/**
 * ASL {@code Task} state invoking an external resource or service integration.
 */
public record TaskState(
        String name,
        String comment,
        String resource,
        PathSpec inputPath,
        JsonNode parameters,
        JsonNode resultSelector,
        PathSpec resultPath,
        PathSpec outputPath,
        String next,
        boolean end,
        Integer timeoutSeconds,
        String timeoutSecondsPath,
        Integer heartbeatSeconds,
        String heartbeatSecondsPath,
        List<RetryRule> retry,
        List<CatchRule> catchRules
) implements AslState {

    public TaskState {
        inputPath = inputPath == null ? PathSpec.ROOT : inputPath;
        resultPath = resultPath == null ? PathSpec.ROOT : resultPath;
        outputPath = outputPath == null ? PathSpec.ROOT : outputPath;
        parameters = parameters == null ? null : parameters.deepCopy();
        resultSelector = resultSelector == null ? null : resultSelector.deepCopy();
        retry = retry == null ? List.of() : List.copyOf(retry);
        catchRules = catchRules == null ? List.of() : List.copyOf(catchRules);
    }

    @Override
    public String type() {
        return "Task";
    }

    @Override
    public boolean isTerminal() {
        return end;
    }
}
