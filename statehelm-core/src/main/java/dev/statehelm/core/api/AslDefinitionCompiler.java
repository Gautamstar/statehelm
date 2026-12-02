package dev.statehelm.core.api;

import dev.statehelm.core.asl.StateMachineDefinition;
import dev.statehelm.core.error.AslValidationException;

/**
 * Parses and validates an ASL JSON state machine definition into a {@link StateMachineDefinition}.
 */
public interface AslDefinitionCompiler {

    /**
     * Parses and validates raw ASL JSON text.
     *
     * @param definitionJson JSON string representing the ASL state machine
     * @return immutable validated {@link StateMachineDefinition}
     * @throws AslValidationException if JSON parsing or ASL semantic validation fails
     */
    StateMachineDefinition compile(String definitionJson) throws AslValidationException;
}
