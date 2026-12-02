package dev.statehelm.core.api;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Handles AWS Step Functions JSON 1.0 RPC invocations dispatched by {@code statehelm-api}.
 */
public interface SfnRpcHandler {

    /**
     * Executes the requested Step Functions action.
     *
     * @param action parsed RPC action
     * @param requestBody parsed JSON request body (never null; empty object if body was empty)
     * @return JSON response body to serialize back to the client
     */
    JsonNode handle(SfnAction action, JsonNode requestBody);
}
