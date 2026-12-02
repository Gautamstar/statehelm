package dev.statehelm.core.asl;

/**
 * ASL terminal {@code Fail} state terminating an execution or branch with an error and cause.
 */
public record FailState(
        String name,
        String comment,
        String error,
        String errorPath,
        String cause,
        String causePath
) implements AslState {

    @Override
    public String type() {
        return "Fail";
    }

    @Override
    public boolean isTerminal() {
        return true;
    }
}
