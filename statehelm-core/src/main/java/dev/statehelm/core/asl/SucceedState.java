package dev.statehelm.core.asl;

/**
 * ASL terminal {@code Succeed} state completing an execution or branch successfully.
 */
public record SucceedState(
        String name,
        String comment,
        PathSpec inputPath,
        PathSpec outputPath
) implements AslState {

    public SucceedState {
        inputPath = inputPath == null ? PathSpec.ROOT : inputPath;
        outputPath = outputPath == null ? PathSpec.ROOT : outputPath;
    }

    @Override
    public String type() {
        return "Succeed";
    }

    @Override
    public boolean isTerminal() {
        return true;
    }
}
