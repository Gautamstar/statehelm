package dev.statehelm.api.store;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.core.error.AwsStepFunctionsException;
import java.time.Instant;

/** Small helpers for reading request fields and writing AWS style timestamps. */
public final class Json {

    private Json() {
    }

    /** Returns a non-empty string field or throws a ValidationException naming it. */
    public static String requiredText(JsonNode body, String field) {
        JsonNode n = body.get(field);
        if (n == null || n.isNull() || !n.isTextual() || n.asText().isEmpty()) {
            throw AwsStepFunctionsException.validationException(
                    "1 validation error detected: Value null at '" + field + "' failed to satisfy constraint: "
                            + "Member must not be null");
        }
        return n.asText();
    }

    /** Returns a field as text, or null when it is absent or JSON null. */
    public static String optionalText(JsonNode body, String field) {
        JsonNode n = body.get(field);
        return n == null || n.isNull() ? null : n.asText();
    }

    /** Returns a field as an int, or 0 when it is absent or JSON null. */
    public static int optionalInt(JsonNode body, String field) {
        JsonNode n = body.get(field);
        return n == null || n.isNull() ? 0 : n.asInt();
    }

    /** Writes an instant as epoch seconds with millisecond fraction, the AWS JSON 1.0 timestamp format. */
    public static void putTimestamp(ObjectNode node, String field, Instant instant) {
        if (instant != null) {
            node.put(field, instant.toEpochMilli() / 1000.0);
        }
    }
}
