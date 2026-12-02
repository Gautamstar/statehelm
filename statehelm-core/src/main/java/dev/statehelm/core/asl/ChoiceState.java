package dev.statehelm.core.asl;

import java.util.List;

/**
 * ASL {@code Choice} branching state evaluating ordered rules against state input.
 */
public record ChoiceState(
        String name,
        String comment,
        PathSpec inputPath,
        PathSpec outputPath,
        List<ChoiceRule> choices,
        String defaultNext
) implements AslState {

    public ChoiceState {
        inputPath = inputPath == null ? PathSpec.ROOT : inputPath;
        outputPath = outputPath == null ? PathSpec.ROOT : outputPath;
        choices = choices == null ? List.of() : List.copyOf(choices);
    }

    @Override
    public String type() {
        return "Choice";
    }

    @Override
    public boolean isTerminal() {
        return false;
    }
}
