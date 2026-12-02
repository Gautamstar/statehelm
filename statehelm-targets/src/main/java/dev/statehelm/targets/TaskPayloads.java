package dev.statehelm.targets;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Shared JSON payload helpers for task invokers. */
final class TaskPayloads {

    private TaskPayloads() {}

    /**
     * Injects {@code taskToken} into the JSON payload when non-null. Object payloads receive a
     * top-level {@code taskToken} field; non-object JSON values are wrapped in an object with
     * {@code input} and {@code taskToken} fields.
     */
    static String withTaskToken(ObjectMapper objectMapper, String payloadJson, String taskToken)
            throws JsonProcessingException {
        if (taskToken == null) {
            return (payloadJson == null || payloadJson.isBlank()) ? "{}" : payloadJson;
        }
        if (payloadJson == null || payloadJson.isBlank()) {
            ObjectNode obj = objectMapper.createObjectNode();
            obj.put("taskToken", taskToken);
            return objectMapper.writeValueAsString(obj);
        }
        JsonNode parsed = objectMapper.readTree(payloadJson);
        if (parsed instanceof ObjectNode obj) {
            obj.put("taskToken", taskToken);
            return objectMapper.writeValueAsString(obj);
        }
        ObjectNode wrapper = objectMapper.createObjectNode();
        wrapper.set("input", parsed);
        wrapper.put("taskToken", taskToken);
        return objectMapper.writeValueAsString(wrapper);
    }
}
