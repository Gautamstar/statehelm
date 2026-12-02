package dev.statehelm.core.asl;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/**
 * ASL {@code Parallel} state executing fixed branches concurrently and joining their outputs.
 */
public record ParallelState(
        String name,
        String comment,
        PathSpec inputPath,
        JsonNode parameters,
        JsonNode resultSelector,
        PathSpec resultPath,
        PathSpec outputPath,
        List<StateMachineDefinition> branches,
        List<RetryRule> retry,
        List<CatchRule> catchRules,
        String next,
        boolean end
) implements AslState {

    public ParallelState {
        inputPath = inputPath == null ? PathSpec.ROOT : inputPath;
        resultPath = resultPath == null ? PathSpec.ROOT : resultPath;
        outputPath = outputPath == null ? PathSpec.ROOT : outputPath;
        parameters = parameters == null ? null : parameters.deepCopy();
        resultSelector = resultSelector == null ? null : resultSelector.deepCopy();
        branches = branches == null ? List.of() : List.copyOf(branches);
        retry = retry == null ? List.of() : List.copyOf(retry);
        catchRules = catchRules == null ? List.of() : List.copyOf(catchRules);
    }

    @Override
    public String type() {
        return "Parallel";
    }

    @Override
    public boolean isTerminal() {
        return end;
    }
}
