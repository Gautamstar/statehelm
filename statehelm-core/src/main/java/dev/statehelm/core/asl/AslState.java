package dev.statehelm.core.asl;

/**
 * Closed hierarchy of v1 Amazon States Language (ASL) state types.
 */
public sealed interface AslState
        permits TaskState, PassState, ChoiceState, WaitState, ParallelState, MapState, SucceedState, FailState {

    /** State key name inside its enclosing {@code States} map. */
    String name();

    /** ASL {@code Type} discriminator ({@code Task}, {@code Pass}, etc.). */
    String type();

    /** Optional human-readable ASL {@code Comment}. */
    String comment();

    /** Whether reaching/completing this state ends the enclosing state machine or branch. */
    boolean isTerminal();
}
