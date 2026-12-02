package dev.statehelm.asl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.InvalidPathException;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.PathNotFoundException;
import com.jayway.jsonpath.spi.json.JacksonJsonNodeJsonProvider;
import com.jayway.jsonpath.spi.mapper.JacksonMappingProvider;
import dev.statehelm.core.asl.AslContext;
import dev.statehelm.core.asl.PathSpec;
import dev.statehelm.core.error.AslRuntimeException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Evaluates ASL JSONPath expressions ({@code $} payload and {@code $$} context) and applies
 * {@code InputPath}, {@code ResultPath}, and {@code OutputPath} transformations without mutating
 * caller-owned {@link JsonNode} trees.
 */
public final class JsonPathEvaluator {

    private final ObjectMapper objectMapper;
    private final Configuration jsonPathConfig;

    public JsonPathEvaluator() {
        this(new ObjectMapper());
    }

    public JsonPathEvaluator(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.jsonPathConfig = Configuration.builder()
                .jsonProvider(new JacksonJsonNodeJsonProvider(objectMapper))
                .mappingProvider(new JacksonMappingProvider(objectMapper))
                .build();
    }

    public ObjectMapper objectMapper() {
        return objectMapper;
    }

    /**
     * Checks whether the given JSONPath resolves to an existing node (including JSON {@code null}).
     */
    public boolean isPresent(String path, JsonNode payload, AslContext context) {
        if (path == null || path.isBlank()) {
            return false;
        }
        try {
            JsonNode target = selectRoot(path, payload, context);
            if (target == null) {
                return false;
            }
            String expr = normalizeExpression(path);
            if ("$".equals(expr)) {
                return true;
            }
            Object result = JsonPath.using(jsonPathConfig).parse(target).read(expr);
            return result != null;
        } catch (InvalidPathException e) {
            return false;
        }
    }

    /**
     * Evaluates a {@code $} or {@code $$} JSONPath expression and returns a defensive copy of the
     * matched {@link JsonNode}.
     *
     * @throws AslRuntimeException with {@code States.Runtime} if the path cannot be resolved
     */
    public JsonNode evaluate(String path, JsonNode payload, AslContext context) {
        if (path == null || path.isBlank()) {
            throw new AslRuntimeException("States.Runtime", "JSONPath expression must not be blank");
        }
        JsonNode target = selectRoot(path, payload, context);
        if (target == null) {
            throw new AslRuntimeException("States.Runtime", "Cannot evaluate path '" + path + "' against null target");
        }
        String expr = normalizeExpression(path);
        if ("$".equals(expr)) {
            return target.deepCopy();
        }
        try {
            Object raw = JsonPath.using(jsonPathConfig).parse(target).read(expr);
            if (raw == null) {
                return NullNode.instance;
            }
            if (raw instanceof JsonNode node) {
                return node.deepCopy();
            }
            return objectMapper.valueToTree(raw);
        } catch (PathNotFoundException e) {
            throw new AslRuntimeException("States.Runtime", "Path not found: " + path, e);
        } catch (InvalidPathException e) {
            throw new AslRuntimeException("States.Runtime", "Invalid JSONPath: " + path, e);
        }
    }

    /**
     * Applies {@code InputPath} to the raw state input.
     */
    public JsonNode applyInputPath(PathSpec inputPath, JsonNode rawInput, AslContext context) {
        PathSpec effective = inputPath == null ? PathSpec.ROOT : inputPath;
        return switch (effective) {
            case PathSpec.Root ignored -> rawInput == null ? objectMapper.createObjectNode() : rawInput.deepCopy();
            case PathSpec.Null ignored -> objectMapper.createObjectNode();
            case PathSpec.Expression(String expr) -> evaluate(expr, rawInput, context);
        };
    }

    /**
     * Applies {@code ResultPath} to merge {@code result} into a copy of {@code rawInput}.
     */
    public JsonNode applyResultPath(PathSpec resultPath, JsonNode rawInput, JsonNode result) {
        PathSpec effective = resultPath == null ? PathSpec.ROOT : resultPath;
        JsonNode safeResult = result == null ? NullNode.instance : result.deepCopy();
        return switch (effective) {
            case PathSpec.Root ignored -> safeResult;
            case PathSpec.Null ignored -> rawInput == null ? objectMapper.createObjectNode() : rawInput.deepCopy();
            case PathSpec.Expression(String expr) -> mergeAtPath(expr, rawInput, safeResult);
        };
    }

    /**
     * Applies {@code OutputPath} to the post-{@code ResultPath} state output.
     */
    public JsonNode applyOutputPath(PathSpec outputPath, JsonNode postResult, AslContext context) {
        PathSpec effective = outputPath == null ? PathSpec.ROOT : outputPath;
        return switch (effective) {
            case PathSpec.Root ignored -> postResult == null ? objectMapper.createObjectNode() : postResult.deepCopy();
            case PathSpec.Null ignored -> objectMapper.createObjectNode();
            case PathSpec.Expression(String expr) -> evaluate(expr, postResult, context);
        };
    }

    private JsonNode selectRoot(String path, JsonNode payload, AslContext context) {
        if (path.startsWith("$$")) {
            if (context == null) {
                throw new AslRuntimeException("States.Runtime", "Context $$ is unavailable for path: " + path);
            }
            return context.toJsonNode(objectMapper);
        }
        return payload;
    }

    private String normalizeExpression(String path) {
        if (path.startsWith("$$")) {
            return path.length() == 2 ? "$" : path.substring(1);
        }
        return path;
    }

    private JsonNode mergeAtPath(String expr, JsonNode rawInput, JsonNode result) {
        if (!expr.startsWith("$.")) {
            throw new AslRuntimeException(
                    "States.ResultPathMatchFailure",
                    "Invalid ResultPath '" + expr + "': must be '$', null, or start with '$.'");
        }
        JsonNode rootCopy = rawInput == null ? objectMapper.createObjectNode() : rawInput.deepCopy();
        if (!(rootCopy instanceof ObjectNode current)) {
            throw new AslRuntimeException(
                    "States.ResultPathMatchFailure",
                    "Cannot apply ResultPath '" + expr + "' to non-object input");
        }
        List<String> segments = splitReferencePath(expr);
        for (int i = 0; i < segments.size() - 1; i++) {
            String segment = segments.get(i);
            JsonNode child = current.get(segment);
            if (child == null) {
                ObjectNode created = objectMapper.createObjectNode();
                current.set(segment, created);
                current = created;
            } else if (child instanceof ObjectNode childObj) {
                current = childObj;
            } else {
                throw new AslRuntimeException(
                        "States.ResultPathMatchFailure",
                        "ResultPath '" + expr + "' encountered non-object node at segment '" + segment + "'");
            }
        }
        current.set(segments.get(segments.size() - 1), result);
        return rootCopy;
    }

    private List<String> splitReferencePath(String expr) {
        String remainder = expr.substring(2);
        if (remainder.isEmpty()) {
            throw new AslRuntimeException("States.ResultPathMatchFailure", "Invalid ResultPath: " + expr);
        }
        String[] parts = remainder.split("\\.", -1);
        List<String> segments = new ArrayList<>(parts.length);
        for (String part : parts) {
            if (part.isEmpty()) {
                throw new AslRuntimeException("States.ResultPathMatchFailure", "Invalid ResultPath: " + expr);
            }
            segments.add(part);
        }
        return segments;
    }
}
