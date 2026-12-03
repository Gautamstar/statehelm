package dev.statehelm.core.asl;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Compiled, immutable representation of an ASL state machine (or nested branch/iterator).
 */
public record StateMachineDefinition(
        String comment,
        String startAt,
        String version,
        Integer timeoutSeconds,
        Map<String, AslState> states
) {
    public StateMachineDefinition {
        if (states == null || states.isEmpty()) {
            states = Map.of();
        } else {
            states = Collections.unmodifiableMap(new LinkedHashMap<>(states));
        }
    }

    /** The state with that name, if the definition has one. */
    public Optional<AslState> state(String name) {
        return Optional.ofNullable(states.get(name));
    }

    /** The state with that name; throws a runtime error naming it when it does not exist. */
    public AslState requireState(String name) {
        AslState state = states.get(name);
        if (state == null) {
            throw new IllegalArgumentException("Unknown ASL state: " + name);
        }
        return state;
    }
}
