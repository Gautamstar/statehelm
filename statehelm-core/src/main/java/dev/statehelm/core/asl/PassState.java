package dev.statehelm.core.asl;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * ASL {@code Pass} state forwarding or transforming input without executing external work.
 */
public record PassState(
        String name,
        String comment,
        PathSpec inputPath,
        JsonNode parameters,
        JsonNode result,
        PathSpec resultPath,
        PathSpec outputPath,
        String next,
        boolean end
) implements AslState {

    public PassState {
        inputPath = inputPath == null ? PathSpec.ROOT : inputPath;
        resultPath = resultPath == null ? PathSpec.ROOT : resultPath;
        outputPath = outputPath == null ? PathSpec.ROOT : outputPath;
        parameters = parameters == null ? null : parameters.deepCopy();
        result = result == null ? null : result.deepCopy();
    }

    @Override
    public String type() {
        return "Pass";
    }

    @Override
    public boolean isTerminal() {
        return end;
    }
}
