package dev.statehelm.core.asl;

/**
 * ASL {@code Wait} state pausing execution for a relative duration or until an absolute timestamp.
 */
public record WaitState(
        String name,
        String comment,
        PathSpec inputPath,
        PathSpec outputPath,
        Integer seconds,
        String secondsPath,
        String timestamp,
        String timestampPath,
        String next,
        boolean end
) implements AslState {

    public WaitState {
        inputPath = inputPath == null ? PathSpec.ROOT : inputPath;
        outputPath = outputPath == null ? PathSpec.ROOT : outputPath;
    }

    @Override
    public String type() {
        return "Wait";
    }

    @Override
    public boolean isTerminal() {
        return end;
    }
}
