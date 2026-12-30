package dev.statehelm.api.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Converts stored {@code execution_events} rows to the AWS {@code HistoryEvent} shape. Rows keep a readable form
 * (payloads as JSON values, the state name on failures); AWS SDKs drop any field that is not in their model, so
 * the type and details have to match it exactly.
 */
final class HistoryEventShape {

    private static final String STATES_INTEGRATION = ":states:::";

    private HistoryEventShape() {
    }

    /** Returns the AWS event type for a stored type. AWS has no {@code ParallelFailed} or {@code MapFailed}. */
    static String type(String storedType) {
        return switch (storedType) {
            case "ParallelFailed" -> "ParallelStateFailed";
            case "MapFailed" -> "MapStateFailed";
            default -> storedType;
        };
    }

    /** Adds the AWS details field for the event to {@code event}, or nothing when AWS defines none for its type. */
    static void putDetails(ObjectNode event, String storedType, JsonNode stored) {
        if (storedType.endsWith("StateEntered")) {
            ObjectNode d = event.putObject("stateEnteredEventDetails");
            copyText(stored, d, "name");
            putPayload(stored, d, "input");
        } else if (storedType.endsWith("StateExited")) {
            ObjectNode d = event.putObject("stateExitedEventDetails");
            copyText(stored, d, "name");
            putPayload(stored, d, "output");
        } else {
            switch (storedType) {
                case "ExecutionStarted" ->
                        putPayload(stored, event.putObject("executionStartedEventDetails"), "input");
                case "ExecutionSucceeded" ->
                        putPayload(stored, event.putObject("executionSucceededEventDetails"), "output");
                case "ExecutionFailed" -> putError(stored, event.putObject("executionFailedEventDetails"));
                case "ExecutionAborted" -> putError(stored, event.putObject("executionAbortedEventDetails"));
                case "ExecutionTimedOut" -> putError(stored, event.putObject("executionTimedOutEventDetails"));
                case "TaskFailed" -> {
                    ObjectNode d = event.putObject("taskFailedEventDetails");
                    putResource(stored, d);
                    putError(stored, d);
                }
                default -> {
                    // ParallelStateFailed and MapStateFailed carry no details in AWS.
                }
            }
        }
    }

    /** Writes a payload as a JSON string, with the "not truncated" marker AWS sends next to it. */
    private static void putPayload(JsonNode stored, ObjectNode details, String field) {
        JsonNode payload = stored.get(field);
        if (payload != null) {
            details.put(field, payload.toString());
            details.putObject(field + "Details").put("truncated", false);
        }
    }

    private static void putError(JsonNode stored, ObjectNode details) {
        copyText(stored, details, "error");
        copyText(stored, details, "cause");
    }

    /**
     * Splits a Task resource the way AWS does: {@code arn:aws:states:::sqs:sendMessage} is type {@code sqs} and
     * resource {@code sendMessage}. A URL or queue ARN has no such split, so it is returned whole.
     */
    private static void putResource(JsonNode stored, ObjectNode details) {
        String resource = Json.optionalText(stored, "resource");
        if (resource == null) {
            return; // rows written before the engine recorded the resource
        }
        int integration = resource.indexOf(STATES_INTEGRATION);
        String[] parts = integration < 0 ? new String[0]
                : resource.substring(integration + STATES_INTEGRATION.length()).split(":", 2);
        if (parts.length == 2) {
            details.put("resourceType", parts[0]).put("resource", parts[1]);
        } else {
            boolean sqs = resource.startsWith("sqs:") || resource.startsWith("arn:") && resource.contains(":sqs:");
            details.put("resourceType", sqs ? "sqs" : "http").put("resource", resource);
        }
    }

    private static void copyText(JsonNode from, ObjectNode to, String field) {
        String value = Json.optionalText(from, field);
        if (value != null) {
            to.put(field, value);
        }
    }
}
