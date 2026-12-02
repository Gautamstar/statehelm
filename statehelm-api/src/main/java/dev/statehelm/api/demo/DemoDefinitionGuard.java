package dev.statehelm.api.demo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.core.error.AwsStepFunctionsException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Iterator;
import java.util.Map;

/** Structural caps on state machine definitions and execution inputs in demo mode. */
public final class DemoDefinitionGuard {

    private final DemoProperties limits;
    private final ObjectMapper mapper;

    public DemoDefinitionGuard(DemoProperties limits, ObjectMapper mapper) {
        this.limits = limits;
        this.mapper = mapper;
    }

    /** Throws {@code InvalidDefinition} when the definition text breaks a demo cap. */
    public void checkDefinition(String definition) {
        if (definition.getBytes(StandardCharsets.UTF_8).length > limits.maxDefinitionBytes()) {
            throw invalid("definition exceeds the demo limit of " + limits.maxDefinitionBytes() + " bytes");
        }
        JsonNode root;
        try {
            root = mapper.readTree(definition);
        } catch (JsonProcessingException e) {
            return; // the ASL compiler reports malformed JSON with its own error
        }
        if (root == null || !root.isObject()) {
            return;
        }
        requireTimeout(root, "TimeoutSeconds", "state machine");
        if (!root.has("TimeoutSeconds")) {
            throw invalid("demo mode requires a top-level TimeoutSeconds of at most " + limits.maxTimeoutSeconds());
        }
        int[] states = {0};
        checkStates(root.path("States"), states);
    }

    /** Throws {@code ValidationException} when the input text is too large or has an oversized array. */
    public void checkInput(String input) {
        if (input == null) {
            return;
        }
        if (input.getBytes(StandardCharsets.UTF_8).length > limits.maxInputBytes()) {
            throw validation("input exceeds the demo limit of " + limits.maxInputBytes() + " bytes");
        }
        try {
            checkArrays(mapper.readTree(input), "input");
        } catch (JsonProcessingException e) {
            // malformed input is rejected by the store's own validation
        }
    }

    private void checkStates(JsonNode states, int[] count) {
        if (states == null || !states.isObject()) {
            return;
        }
        for (Iterator<Map.Entry<String, JsonNode>> it = states.fields(); it.hasNext(); ) {
            if (++count[0] > limits.maxStates()) {
                throw invalid("demo mode allows at most " + limits.maxStates() + " states per machine");
            }
            checkState(it.next().getValue(), count);
        }
    }

    private void checkState(JsonNode state, int[] count) {
        switch (state.path("Type").asText()) {
            case "Wait" -> checkWait(state);
            case "Task" -> checkTask(state);
            case "Parallel" -> checkParallel(state, count);
            case "Map" -> checkMap(state, count);
            default -> { }
        }
        checkRetry(state.path("Retry"));
    }

    private void checkWait(JsonNode wait) {
        if (wait.has("SecondsPath") || wait.has("TimestampPath")) {
            throw invalid("demo mode does not allow SecondsPath or TimestampPath on Wait states");
        }
        if (wait.has("Seconds") && wait.get("Seconds").asLong(Long.MAX_VALUE) > limits.maxWaitSeconds()) {
            throw invalid("Wait Seconds is capped at " + limits.maxWaitSeconds() + " in demo mode");
        }
        if (wait.has("Timestamp")) {
            checkTimestamp(wait.get("Timestamp").asText());
        }
    }

    private void checkTimestamp(String timestamp) {
        try {
            Instant until = Instant.parse(timestamp);
            if (until.isAfter(Instant.now().plus(limits.maxWaitSeconds(), ChronoUnit.SECONDS))) {
                throw invalid("Wait Timestamp may be at most " + limits.maxWaitSeconds() + " seconds ahead in demo mode");
            }
        } catch (DateTimeParseException e) {
            throw invalid("Wait Timestamp is not a valid RFC 3339 instant");
        }
    }

    private void checkTask(JsonNode task) {
        if (task.has("TimeoutSecondsPath") || task.has("HeartbeatSecondsPath")) {
            throw invalid("demo mode does not allow TimeoutSecondsPath or HeartbeatSecondsPath");
        }
        requireTimeout(task, "TimeoutSeconds", "task");
        requireTimeout(task, "HeartbeatSeconds", "task heartbeat");
    }

    private void requireTimeout(JsonNode node, String field, String what) {
        if (node.has(field) && node.get(field).asLong(Long.MAX_VALUE) > limits.maxTimeoutSeconds()) {
            throw invalid(what + " " + field + " is capped at " + limits.maxTimeoutSeconds() + " in demo mode");
        }
    }

    private void checkParallel(JsonNode parallel, int[] count) {
        JsonNode branches = parallel.path("Branches");
        if (branches.size() > limits.maxParallelBranches()) {
            throw invalid("demo mode allows at most " + limits.maxParallelBranches() + " Parallel branches");
        }
        for (JsonNode branch : branches) {
            checkStates(branch.path("States"), count);
        }
    }

    private void checkMap(JsonNode map, int[] count) {
        if (map.path("Items").isArray() && map.path("Items").size() > limits.maxMapItems()) {
            throw invalid("demo mode allows at most " + limits.maxMapItems() + " Map items");
        }
        checkStates(map.path("ItemProcessor").path("States"), count);
        checkStates(map.path("Iterator").path("States"), count);
    }

    private void checkRetry(JsonNode retry) {
        for (JsonNode rule : retry) {
            if (rule.path("MaxAttempts").asLong(3) > 10 || rule.path("IntervalSeconds").asLong(1) > 30) {
                throw invalid("demo mode caps Retry at MaxAttempts 10 and IntervalSeconds 30");
            }
        }
    }

    /** Effective Map cap: no array anywhere in the input may exceed the Map item limit. */
    private void checkArrays(JsonNode node, String where) {
        if (node == null) {
            return;
        }
        if (node.isArray() && node.size() > limits.maxMapItems()) {
            throw validation("demo mode allows at most " + limits.maxMapItems() + " array items in " + where);
        }
        for (JsonNode child : node) {
            checkArrays(child, where);
        }
    }

    private static AwsStepFunctionsException invalid(String message) {
        return AwsStepFunctionsException.invalidDefinition("Demo mode: " + message);
    }

    private static AwsStepFunctionsException validation(String message) {
        return AwsStepFunctionsException.validationException("Demo mode: " + message);
    }
}
