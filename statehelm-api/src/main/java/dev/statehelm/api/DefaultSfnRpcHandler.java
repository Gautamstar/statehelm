package dev.statehelm.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.statehelm.core.api.AslDefinitionCompiler;
import dev.statehelm.core.api.SfnAction;
import dev.statehelm.core.api.SfnRpcHandler;
import dev.statehelm.core.error.AwsStepFunctionsException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

/**
 * Fallback M1 {@link SfnRpcHandler} active until the durable {@code statehelm-engine} implementation is wired.
 * Validates ASL definitions when {@link AslDefinitionCompiler} is present on the classpath and otherwise reports
 * {@code NotImplementedException}.
 */
@Component
@ConditionalOnMissingBean(value = SfnRpcHandler.class, ignored = DefaultSfnRpcHandler.class)
public class DefaultSfnRpcHandler implements SfnRpcHandler {

    private final ObjectProvider<AslDefinitionCompiler> aslCompilerProvider;

    public DefaultSfnRpcHandler(ObjectProvider<AslDefinitionCompiler> aslCompilerProvider) {
        this.aslCompilerProvider = aslCompilerProvider;
    }

    @Override
    public JsonNode handle(SfnAction action, JsonNode requestBody) {
        if (action == SfnAction.CREATE_STATE_MACHINE || action == SfnAction.UPDATE_STATE_MACHINE) {
            validateDefinitionIfPresent(requestBody);
        }
        throw AwsStepFunctionsException.notImplemented(action);
    }

    private void validateDefinitionIfPresent(JsonNode requestBody) {
        if (requestBody == null || !requestBody.hasNonNull("definition")) {
            return;
        }
        JsonNode definitionNode = requestBody.get("definition");
        if (!definitionNode.isTextual()) {
            throw AwsStepFunctionsException.validationException("Field 'definition' must be a JSON string");
        }
        AslDefinitionCompiler compiler = aslCompilerProvider.getIfAvailable();
        if (compiler != null) {
            compiler.compile(definitionNode.asText());
        }
    }
}
