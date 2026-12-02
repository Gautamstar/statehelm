package dev.statehelm.core.asl;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/**
 * ASL inline {@code Map} state iterating over a JSON array with bounded concurrency.
 */
public record MapState(
        String name,
        String comment,
        PathSpec inputPath,
        String itemsPath,
        JsonNode parameters,
        JsonNode itemSelector,
        StateMachineDefinition iterator,
        Integer maxConcurrency,
        JsonNode resultSelector,
        PathSpec resultPath,
        PathSpec outputPath,
        List<RetryRule> retry,
        List<CatchRule> catchRules,
        String next,
        boolean end
) implements AslState {

    public MapState {
        inputPath = inputPath == null ? PathSpec.ROOT : inputPath;
        resultPath = resultPath == null ? PathSpec.ROOT : resultPath;
        outputPath = outputPath == null ? PathSpec.ROOT : outputPath;
        parameters = parameters == null ? null : parameters.deepCopy();
        itemSelector = itemSelector == null ? null : itemSelector.deepCopy();
        resultSelector = resultSelector == null ? null : resultSelector.deepCopy();
        retry = retry == null ? List.of() : List.copyOf(retry);
        catchRules = catchRules == null ? List.of() : List.copyOf(catchRules);
    }

    @Override
    public String type() {
        return "Map";
    }

    @Override
    public boolean isTerminal() {
        return end;
    }
}
