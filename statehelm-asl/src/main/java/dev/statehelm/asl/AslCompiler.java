package dev.statehelm.asl;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.core.api.AslDefinitionCompiler;
import dev.statehelm.core.asl.StateMachineDefinition;
import dev.statehelm.core.error.AslValidationException;
import java.util.Objects;

/**
 * Default {@link AslDefinitionCompiler} implementation combining {@link AslParser} and
 * {@link AslValidator}.
 */
public final class AslCompiler implements AslDefinitionCompiler {

    private final AslParser parser;
    private final AslValidator validator;

    public AslCompiler() {
        this(new ObjectMapper());
    }

    public AslCompiler(ObjectMapper objectMapper) {
        Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.parser = new AslParser(objectMapper);
        this.validator = new AslValidator();
    }

    public AslCompiler(AslParser parser, AslValidator validator) {
        this.parser = Objects.requireNonNull(parser, "parser must not be null");
        this.validator = Objects.requireNonNull(validator, "validator must not be null");
    }

    @Override
    public StateMachineDefinition compile(String definitionJson) throws AslValidationException {
        StateMachineDefinition definition = parser.parse(definitionJson);
        validator.validate(definition);
        return definition;
    }
}
