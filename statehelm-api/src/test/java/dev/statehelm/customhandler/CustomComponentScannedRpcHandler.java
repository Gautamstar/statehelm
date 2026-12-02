package dev.statehelm.customhandler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.core.api.SfnAction;
import dev.statehelm.core.api.SfnRpcHandler;
import org.springframework.stereotype.Component;

@Component
class CustomComponentScannedRpcHandler implements SfnRpcHandler {

    private final ObjectMapper objectMapper;

    CustomComponentScannedRpcHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public JsonNode handle(SfnAction action, JsonNode requestBody) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("source", "component-scanned-custom-handler");
        response.put("action", action.actionName());
        return response;
    }
}
