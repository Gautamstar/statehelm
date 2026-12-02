package dev.statehelm.asl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.core.asl.AslContext;
import dev.statehelm.core.error.AslRuntimeException;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;

/**
 * Recursively evaluates ASL {@code Parameters}, {@code ResultSelector}, and {@code ItemSelector}
 * payload templates.
 */
public final class PayloadTemplateEvaluator {

    private final JsonPathEvaluator jsonPathEvaluator;
    private final IntrinsicEvaluator intrinsicEvaluator;
    private final ObjectMapper objectMapper;

    public PayloadTemplateEvaluator(
            JsonPathEvaluator jsonPathEvaluator, IntrinsicEvaluator intrinsicEvaluator) {
        this.jsonPathEvaluator = Objects.requireNonNull(jsonPathEvaluator, "jsonPathEvaluator must not be null");
        this.intrinsicEvaluator = Objects.requireNonNull(intrinsicEvaluator, "intrinsicEvaluator must not be null");
        this.objectMapper = jsonPathEvaluator.objectMapper();
    }

    /**
     * Evaluates a payload template against {@code payload} ({@code $}) and {@code context}
     * ({@code $$}). Returns {@code null} if {@code template} is {@code null}.
     */
    public JsonNode evaluate(JsonNode template, JsonNode payload, AslContext context) {
        if (template == null) {
            return null;
        }
        return evalNode(template, payload, context);
    }

    private JsonNode evalNode(JsonNode node, JsonNode payload, AslContext context) {
        if (node.isObject()) {
            ObjectNode result = objectMapper.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode val = entry.getValue();
                if (key.endsWith(".$")) {
                    String targetKey = key.substring(0, key.length() - 2);
                    if (!val.isTextual()) {
                        throw new AslRuntimeException(
                                "States.Runtime",
                                "Dynamic template field '" + key + "' must have a string expression");
                    }
                    result.set(targetKey, evaluateExpression(val.asText(), payload, context));
                } else {
                    result.set(key, evalNode(val, payload, context));
                }
            }
            return result;
        }
        if (node.isArray()) {
            ArrayNode result = objectMapper.createArrayNode();
            for (JsonNode element : node) {
                result.add(evalNode(element, payload, context));
            }
            return result;
        }
        return node.deepCopy();
    }

    private JsonNode evaluateExpression(String rawExpr, JsonNode payload, AslContext context) {
        String expr = rawExpr.trim();
        if (IntrinsicEvaluator.isIntrinsic(expr)) {
            return intrinsicEvaluator.evaluate(expr, payload, context);
        }
        return jsonPathEvaluator.evaluate(expr, payload, context);
    }
}
