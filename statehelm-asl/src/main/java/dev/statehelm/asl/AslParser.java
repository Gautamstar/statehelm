package dev.statehelm.asl;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.statehelm.core.asl.AslState;
import dev.statehelm.core.asl.CatchRule;
import dev.statehelm.core.asl.ChoiceRule;
import dev.statehelm.core.asl.ChoiceState;
import dev.statehelm.core.asl.ComparisonOperator;
import dev.statehelm.core.asl.FailState;
import dev.statehelm.core.asl.MapState;
import dev.statehelm.core.asl.ParallelState;
import dev.statehelm.core.asl.PassState;
import dev.statehelm.core.asl.PathSpec;
import dev.statehelm.core.asl.RetryRule;
import dev.statehelm.core.asl.StateMachineDefinition;
import dev.statehelm.core.asl.SucceedState;
import dev.statehelm.core.asl.TaskState;
import dev.statehelm.core.asl.WaitState;
import dev.statehelm.core.error.AslValidationException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Parses raw Amazon States Language (ASL) JSON text into a {@link StateMachineDefinition}.
 */
public final class AslParser {

    private static final int DEFAULT_RETRY_INTERVAL_SECONDS = 1;
    private static final int DEFAULT_RETRY_MAX_ATTEMPTS = 3;
    private static final double DEFAULT_RETRY_BACKOFF_RATE = 2.0;

    private static final Set<String> MACHINE_FIELDS = Set.of(
            "Comment", "Version", "TimeoutSeconds", "StartAt", "States", "QueryLanguage");
    private static final Set<String> ITEM_PROCESSOR_FIELDS = Set.of(
            "Comment", "Version", "TimeoutSeconds", "StartAt", "States", "QueryLanguage", "ProcessorConfig");
    private static final Set<String> TASK_FIELDS = Set.of(
            "Type", "Comment", "QueryLanguage", "Resource", "InputPath", "Parameters",
            "ResultSelector", "ResultPath", "OutputPath", "Next", "End",
            "TimeoutSeconds", "TimeoutSecondsPath", "HeartbeatSeconds", "HeartbeatSecondsPath",
            "Retry", "Catch");
    private static final Set<String> PASS_FIELDS = Set.of(
            "Type", "Comment", "QueryLanguage", "InputPath", "Parameters",
            "Result", "ResultPath", "OutputPath", "Next", "End");
    private static final Set<String> CHOICE_FIELDS = Set.of(
            "Type", "Comment", "QueryLanguage", "InputPath", "OutputPath", "Choices", "Default");
    private static final Set<String> WAIT_FIELDS = Set.of(
            "Type", "Comment", "QueryLanguage", "InputPath", "OutputPath",
            "Seconds", "SecondsPath", "Timestamp", "TimestampPath", "Next", "End");
    private static final Set<String> PARALLEL_FIELDS = Set.of(
            "Type", "Comment", "QueryLanguage", "InputPath", "Parameters",
            "ResultSelector", "ResultPath", "OutputPath", "Branches", "Retry", "Catch", "Next", "End");
    private static final Set<String> MAP_FIELDS = Set.of(
            "Type", "Comment", "QueryLanguage", "InputPath", "ItemsPath", "Parameters",
            "ItemSelector", "ItemProcessor", "Iterator", "MaxConcurrency", "ProcessorConfig",
            "ResultSelector", "ResultPath", "OutputPath", "Retry", "Catch", "Next", "End");
    private static final Set<String> SUCCEED_FIELDS = Set.of(
            "Type", "Comment", "QueryLanguage", "InputPath", "OutputPath");
    private static final Set<String> FAIL_FIELDS = Set.of(
            "Type", "Comment", "QueryLanguage", "Error", "ErrorPath", "Cause", "CausePath");
    private static final Set<String> RETRY_FIELDS = Set.of(
            "ErrorEquals", "IntervalSeconds", "MaxAttempts", "BackoffRate", "MaxDelaySeconds", "JitterStrategy");
    private static final Set<String> CATCH_FIELDS = Set.of(
            "ErrorEquals", "ResultPath", "Next", "Comment");

    private final ObjectMapper objectMapper;

    public AslParser() {
        this(new ObjectMapper());
    }

    public AslParser(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null")
                .copy()
                .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    /**
     * Parses raw ASL JSON text into a {@link StateMachineDefinition}.
     *
     * @param definitionJson raw JSON string
     * @return parsed {@link StateMachineDefinition}
     * @throws AslValidationException if the JSON syntax or structural shape is invalid
     */
    public StateMachineDefinition parse(String definitionJson) {
        if (definitionJson == null || definitionJson.isBlank()) {
            throw new AslValidationException("Invalid JSON: ASL definition must not be blank");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(definitionJson);
        } catch (JsonProcessingException e) {
            throw new AslValidationException("Invalid JSON syntax: " + e.getOriginalMessage());
        }
        if (root == null || !root.isObject()) {
            throw new AslValidationException("Invalid JSON: top-level ASL definition must be a JSON object");
        }

        List<String> errors = new ArrayList<>();
        StateMachineDefinition definition = parseStateMachine(root, "root", false, errors);
        if (!errors.isEmpty()) {
            throw new AslValidationException(errors);
        }
        return definition;
    }

    private StateMachineDefinition parseStateMachine(
            JsonNode node, String scope, boolean allowProcessorConfig, List<String> errors) {
        if (node == null || !node.isObject()) {
            errors.add(scope + ": state machine definition must be a JSON object");
            return new StateMachineDefinition(null, null, null, null, Map.of());
        }
        rejectUnknownFields(node, allowProcessorConfig ? ITEM_PROCESSOR_FIELDS : MACHINE_FIELDS, scope, errors);
        validateQueryLanguage(node, scope, errors);
        if (allowProcessorConfig && node.has("ProcessorConfig") && !node.get("ProcessorConfig").isNull()) {
            JsonNode procCfg = node.get("ProcessorConfig");
            if (!procCfg.isObject()) {
                errors.add(scope + ".ProcessorConfig: must be a JSON object");
            } else {
                String mode = optionalText(procCfg, "Mode", scope + ".ProcessorConfig", errors);
                if (mode != null && !"INLINE".equals(mode)) {
                    errors.add(scope + ".ProcessorConfig.Mode: only 'INLINE' mode is supported, got '" + mode + "'");
                }
            }
        }

        String comment = optionalText(node, "Comment", scope, errors);
        String startAt = optionalText(node, "StartAt", scope, errors);
        String version = optionalText(node, "Version", scope, errors);
        Integer timeoutSeconds = optionalInt(node, "TimeoutSeconds", scope, errors);

        Map<String, AslState> states = new LinkedHashMap<>();
        JsonNode statesNode = node.get("States");
        if (statesNode == null || statesNode.isNull()) {
            errors.add(scope + ": missing required 'States' object");
        } else if (!statesNode.isObject()) {
            errors.add(scope + ": 'States' must be a JSON object");
        } else {
            Iterator<Map.Entry<String, JsonNode>> fields = statesNode.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String stateName = entry.getKey();
                JsonNode stateNode = entry.getValue();
                AslState parsed = parseState(stateName, stateNode, scope + ".States." + stateName, errors);
                if (parsed != null) {
                    states.put(stateName, parsed);
                }
            }
        }

        return new StateMachineDefinition(comment, startAt, version, timeoutSeconds, states);
    }

    private AslState parseState(String name, JsonNode node, String scope, List<String> errors) {
        if (node == null || !node.isObject()) {
            errors.add(scope + ": state definition must be a JSON object");
            return null;
        }
        String type = optionalText(node, "Type", scope, errors);
        if (type == null || type.isBlank()) {
            errors.add(scope + ": missing required 'Type'");
            return null;
        }
        validateQueryLanguage(node, scope, errors);
        String comment = optionalText(node, "Comment", scope, errors);

        return switch (type) {
            case "Task" -> parseTaskState(name, comment, node, scope, errors);
            case "Pass" -> parsePassState(name, comment, node, scope, errors);
            case "Choice" -> parseChoiceState(name, comment, node, scope, errors);
            case "Wait" -> parseWaitState(name, comment, node, scope, errors);
            case "Parallel" -> parseParallelState(name, comment, node, scope, errors);
            case "Map" -> parseMapState(name, comment, node, scope, errors);
            case "Succeed" -> parseSucceedState(name, comment, node, scope, errors);
            case "Fail" -> parseFailState(name, comment, node, scope, errors);
            default -> {
                errors.add(scope + ": unsupported state Type '" + type + "'");
                yield null;
            }
        };
    }

    private TaskState parseTaskState(
            String name, String comment, JsonNode node, String scope, List<String> errors) {
        rejectUnknownFields(node, TASK_FIELDS, scope, errors);
        String resource = optionalText(node, "Resource", scope, errors);
        PathSpec inputPath = parsePathSpec(node, "InputPath", scope, errors);
        JsonNode parameters = optionalObject(node, "Parameters", scope, errors);
        JsonNode resultSelector = optionalObject(node, "ResultSelector", scope, errors);
        PathSpec resultPath = parsePathSpec(node, "ResultPath", scope, errors);
        PathSpec outputPath = parsePathSpec(node, "OutputPath", scope, errors);
        String next = optionalText(node, "Next", scope, errors);
        boolean end = optionalEnd(node, scope, errors);
        Integer timeoutSeconds = optionalInt(node, "TimeoutSeconds", scope, errors);
        String timeoutSecondsPath = optionalText(node, "TimeoutSecondsPath", scope, errors);
        Integer heartbeatSeconds = optionalInt(node, "HeartbeatSeconds", scope, errors);
        String heartbeatSecondsPath = optionalText(node, "HeartbeatSecondsPath", scope, errors);
        List<RetryRule> retry = parseRetryRules(node.get("Retry"), scope + ".Retry", errors);
        List<CatchRule> catchRules = parseCatchRules(node.get("Catch"), scope + ".Catch", errors);

        return new TaskState(
                name, comment, resource, inputPath, parameters, resultSelector, resultPath, outputPath,
                next, end, timeoutSeconds, timeoutSecondsPath, heartbeatSeconds, heartbeatSecondsPath,
                retry, catchRules);
    }

    private PassState parsePassState(
            String name, String comment, JsonNode node, String scope, List<String> errors) {
        rejectUnknownFields(node, PASS_FIELDS, scope, errors);
        PathSpec inputPath = parsePathSpec(node, "InputPath", scope, errors);
        JsonNode parameters = optionalObject(node, "Parameters", scope, errors);
        JsonNode result = node.has("Result") ? node.get("Result").deepCopy() : null;
        PathSpec resultPath = parsePathSpec(node, "ResultPath", scope, errors);
        PathSpec outputPath = parsePathSpec(node, "OutputPath", scope, errors);
        String next = optionalText(node, "Next", scope, errors);
        boolean end = optionalEnd(node, scope, errors);

        return new PassState(name, comment, inputPath, parameters, result, resultPath, outputPath, next, end);
    }

    private ChoiceState parseChoiceState(
            String name, String comment, JsonNode node, String scope, List<String> errors) {
        rejectUnknownFields(node, CHOICE_FIELDS, scope, errors);
        if (node.has("Next") || node.has("End")) {
            errors.add(scope + ": Choice state must not specify 'Next' or 'End'");
        }
        PathSpec inputPath = parsePathSpec(node, "InputPath", scope, errors);
        PathSpec outputPath = parsePathSpec(node, "OutputPath", scope, errors);
        String defaultNext = optionalText(node, "Default", scope, errors);

        List<ChoiceRule> choices = new ArrayList<>();
        JsonNode choicesNode = node.get("Choices");
        if (choicesNode == null || !choicesNode.isArray() || choicesNode.isEmpty()) {
            errors.add(scope + ": Choice state must specify a non-empty 'Choices' array");
        } else {
            for (int i = 0; i < choicesNode.size(); i++) {
                ChoiceRule rule = parseChoiceRule(choicesNode.get(i), true, scope + ".Choices[" + i + "]", errors);
                if (rule != null) {
                    choices.add(rule);
                }
            }
        }
        return new ChoiceState(name, comment, inputPath, outputPath, choices, defaultNext);
    }

    private ChoiceRule parseChoiceRule(
            JsonNode node, boolean topLevel, String scope, List<String> errors) {
        if (node == null || !node.isObject()) {
            errors.add(scope + ": Choice rule must be a JSON object");
            return null;
        }
        String next = null;
        if (topLevel) {
            next = optionalText(node, "Next", scope, errors);
            if (next == null || next.isBlank()) {
                errors.add(scope + ": top-level Choice rule must specify 'Next'");
            }
        } else if (node.has("Next")) {
            errors.add(scope + ": nested Choice rule must not specify 'Next'");
        }

        if (node.has("And")) {
            JsonNode andNode = node.get("And");
            if (!andNode.isArray() || andNode.isEmpty()) {
                errors.add(scope + ": 'And' must be a non-empty array");
                return null;
            }
            List<ChoiceRule> sub = new ArrayList<>();
            for (int i = 0; i < andNode.size(); i++) {
                ChoiceRule child = parseChoiceRule(andNode.get(i), false, scope + ".And[" + i + "]", errors);
                if (child != null) {
                    sub.add(child);
                }
            }
            return new ChoiceRule.AndRule(sub, next);
        }

        if (node.has("Or")) {
            JsonNode orNode = node.get("Or");
            if (!orNode.isArray() || orNode.isEmpty()) {
                errors.add(scope + ": 'Or' must be a non-empty array");
                return null;
            }
            List<ChoiceRule> sub = new ArrayList<>();
            for (int i = 0; i < orNode.size(); i++) {
                ChoiceRule child = parseChoiceRule(orNode.get(i), false, scope + ".Or[" + i + "]", errors);
                if (child != null) {
                    sub.add(child);
                }
            }
            return new ChoiceRule.OrRule(sub, next);
        }

        if (node.has("Not")) {
            ChoiceRule inner = parseChoiceRule(node.get("Not"), false, scope + ".Not", errors);
            if (inner == null) {
                return null;
            }
            return new ChoiceRule.NotRule(inner, next);
        }

        String variable = optionalText(node, "Variable", scope, errors);
        if (variable == null || variable.isBlank()) {
            errors.add(scope + ": comparison Choice rule must specify 'Variable'");
            return null;
        }

        ComparisonOperator foundOp = null;
        JsonNode expectedValue = null;
        Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            if ("Variable".equals(key) || "Next".equals(key) || "Comment".equals(key)) {
                continue;
            }
            ComparisonOperator op = ComparisonOperator.fromAslKey(key).orElse(null);
            if (op == null) {
                errors.add(scope + ": unknown Choice operator '" + key + "'");
            } else if (foundOp != null) {
                errors.add(scope + ": Choice rule must specify exactly one comparison operator");
            } else {
                foundOp = op;
                expectedValue = entry.getValue();
            }
        }
        if (foundOp == null) {
            errors.add(scope + ": Choice rule missing comparison operator");
            return null;
        }
        return new ChoiceRule.ComparisonRule(variable, foundOp, expectedValue, next);
    }

    private WaitState parseWaitState(
            String name, String comment, JsonNode node, String scope, List<String> errors) {
        rejectUnknownFields(node, WAIT_FIELDS, scope, errors);
        PathSpec inputPath = parsePathSpec(node, "InputPath", scope, errors);
        PathSpec outputPath = parsePathSpec(node, "OutputPath", scope, errors);
        Integer seconds = optionalInt(node, "Seconds", scope, errors);
        String secondsPath = optionalText(node, "SecondsPath", scope, errors);
        String timestamp = optionalText(node, "Timestamp", scope, errors);
        String timestampPath = optionalText(node, "TimestampPath", scope, errors);
        String next = optionalText(node, "Next", scope, errors);
        boolean end = optionalEnd(node, scope, errors);

        return new WaitState(
                name, comment, inputPath, outputPath,
                seconds, secondsPath, timestamp, timestampPath, next, end);
    }

    private ParallelState parseParallelState(
            String name, String comment, JsonNode node, String scope, List<String> errors) {
        rejectUnknownFields(node, PARALLEL_FIELDS, scope, errors);
        PathSpec inputPath = parsePathSpec(node, "InputPath", scope, errors);
        JsonNode parameters = optionalObject(node, "Parameters", scope, errors);
        JsonNode resultSelector = optionalObject(node, "ResultSelector", scope, errors);
        PathSpec resultPath = parsePathSpec(node, "ResultPath", scope, errors);
        PathSpec outputPath = parsePathSpec(node, "OutputPath", scope, errors);
        String next = optionalText(node, "Next", scope, errors);
        boolean end = optionalEnd(node, scope, errors);
        List<RetryRule> retry = parseRetryRules(node.get("Retry"), scope + ".Retry", errors);
        List<CatchRule> catchRules = parseCatchRules(node.get("Catch"), scope + ".Catch", errors);

        List<StateMachineDefinition> branches = new ArrayList<>();
        JsonNode branchesNode = node.get("Branches");
        if (branchesNode != null && !branchesNode.isNull()) {
            if (!branchesNode.isArray()) {
                errors.add(scope + ": 'Branches' must be an array");
            } else {
                for (int i = 0; i < branchesNode.size(); i++) {
                    branches.add(parseStateMachine(branchesNode.get(i), scope + ".Branches[" + i + "]", false, errors));
                }
            }
        }

        return new ParallelState(
                name, comment, inputPath, parameters, resultSelector, resultPath, outputPath,
                branches, retry, catchRules, next, end);
    }

    private MapState parseMapState(
            String name, String comment, JsonNode node, String scope, List<String> errors) {
        if (node.has("ItemReader") || node.has("ItemBatcher") || node.has("ResultWriter")) {
            errors.add(scope + ": Distributed Map fields (ItemReader, ItemBatcher, ResultWriter) are not supported");
        }
        if (node.has("ProcessorConfig") && !node.get("ProcessorConfig").isNull()) {
            JsonNode procCfg = node.get("ProcessorConfig");
            if (!procCfg.isObject()) {
                errors.add(scope + ".ProcessorConfig: must be a JSON object");
            } else {
                String mode = optionalText(procCfg, "Mode", scope + ".ProcessorConfig", errors);
                if (mode != null && !"INLINE".equals(mode)) {
                    errors.add(scope + ".ProcessorConfig.Mode: only 'INLINE' mode is supported, got '" + mode + "'");
                }
            }
        }
        rejectUnknownFields(node, MAP_FIELDS, scope, errors);
        PathSpec inputPath = parsePathSpec(node, "InputPath", scope, errors);
        String itemsPath = node.has("ItemsPath") ? optionalText(node, "ItemsPath", scope, errors) : "$";
        JsonNode parameters = optionalObject(node, "Parameters", scope, errors);
        JsonNode itemSelector = optionalObject(node, "ItemSelector", scope, errors);
        Integer maxConcurrency = optionalInt(node, "MaxConcurrency", scope, errors);
        JsonNode resultSelector = optionalObject(node, "ResultSelector", scope, errors);
        PathSpec resultPath = parsePathSpec(node, "ResultPath", scope, errors);
        PathSpec outputPath = parsePathSpec(node, "OutputPath", scope, errors);
        String next = optionalText(node, "Next", scope, errors);
        boolean end = optionalEnd(node, scope, errors);
        List<RetryRule> retry = parseRetryRules(node.get("Retry"), scope + ".Retry", errors);
        List<CatchRule> catchRules = parseCatchRules(node.get("Catch"), scope + ".Catch", errors);

        StateMachineDefinition iterator = null;
        boolean hasItemProcessor = node.has("ItemProcessor") && !node.get("ItemProcessor").isNull();
        boolean hasIterator = node.has("Iterator") && !node.get("Iterator").isNull();
        if (hasItemProcessor && hasIterator) {
            errors.add(scope + ": Map state cannot specify both 'ItemProcessor' and 'Iterator'");
        } else if (hasItemProcessor) {
            iterator = parseStateMachine(node.get("ItemProcessor"), scope + ".ItemProcessor", true, errors);
        } else if (hasIterator) {
            iterator = parseStateMachine(node.get("Iterator"), scope + ".Iterator", false, errors);
        }

        return new MapState(
                name, comment, inputPath, itemsPath, parameters, itemSelector, iterator,
                maxConcurrency, resultSelector, resultPath, outputPath, retry, catchRules, next, end);
    }

    private SucceedState parseSucceedState(
            String name, String comment, JsonNode node, String scope, List<String> errors) {
        rejectUnknownFields(node, SUCCEED_FIELDS, scope, errors);
        if (node.has("Next") || node.has("End")) {
            errors.add(scope + ": Succeed state must not specify 'Next' or 'End'");
        }
        PathSpec inputPath = parsePathSpec(node, "InputPath", scope, errors);
        PathSpec outputPath = parsePathSpec(node, "OutputPath", scope, errors);
        return new SucceedState(name, comment, inputPath, outputPath);
    }

    private FailState parseFailState(
            String name, String comment, JsonNode node, String scope, List<String> errors) {
        rejectUnknownFields(node, FAIL_FIELDS, scope, errors);
        if (node.has("Next") || node.has("End")) {
            errors.add(scope + ": Fail state must not specify 'Next' or 'End'");
        }
        String error = optionalText(node, "Error", scope, errors);
        String errorPath = optionalText(node, "ErrorPath", scope, errors);
        String cause = optionalText(node, "Cause", scope, errors);
        String causePath = optionalText(node, "CausePath", scope, errors);
        return new FailState(name, comment, error, errorPath, cause, causePath);
    }

    private List<RetryRule> parseRetryRules(JsonNode node, String scope, List<String> errors) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            errors.add(scope + ": 'Retry' must be an array");
            return List.of();
        }
        List<RetryRule> rules = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode item = node.get(i);
            String itemScope = scope + "[" + i + "]";
            if (item == null || !item.isObject()) {
                errors.add(itemScope + ": Retry entry must be a JSON object");
                continue;
            }
            rejectUnknownFields(item, RETRY_FIELDS, itemScope, errors);
            List<String> errorEquals = parseStringArray(item.get("ErrorEquals"), itemScope + ".ErrorEquals", errors);
            Integer interval = optionalInt(item, "IntervalSeconds", itemScope, errors);
            Integer maxAttempts = optionalInt(item, "MaxAttempts", itemScope, errors);
            Double backoff = optionalDouble(item, "BackoffRate", itemScope, errors);
            Integer maxDelay = optionalInt(item, "MaxDelaySeconds", itemScope, errors);
            String jitter = optionalText(item, "JitterStrategy", itemScope, errors);

            rules.add(new RetryRule(
                    errorEquals,
                    interval != null ? interval : DEFAULT_RETRY_INTERVAL_SECONDS,
                    maxAttempts != null ? maxAttempts : DEFAULT_RETRY_MAX_ATTEMPTS,
                    backoff != null ? backoff : DEFAULT_RETRY_BACKOFF_RATE,
                    maxDelay,
                    jitter));
        }
        return rules;
    }

    private List<CatchRule> parseCatchRules(JsonNode node, String scope, List<String> errors) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            errors.add(scope + ": 'Catch' must be an array");
            return List.of();
        }
        List<CatchRule> rules = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode item = node.get(i);
            String itemScope = scope + "[" + i + "]";
            if (item == null || !item.isObject()) {
                errors.add(itemScope + ": Catch entry must be a JSON object");
                continue;
            }
            rejectUnknownFields(item, CATCH_FIELDS, itemScope, errors);
            List<String> errorEquals = parseStringArray(item.get("ErrorEquals"), itemScope + ".ErrorEquals", errors);
            PathSpec resultPath = parsePathSpec(item, "ResultPath", itemScope, errors);
            String next = optionalText(item, "Next", itemScope, errors);
            rules.add(new CatchRule(errorEquals, resultPath, next));
        }
        return rules;
    }

    private List<String> parseStringArray(JsonNode node, String scope, List<String> errors) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            errors.add(scope + ": must be a non-empty array of strings");
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (int i = 0; i < node.size(); i++) {
            JsonNode elem = node.get(i);
            if (!elem.isTextual() || elem.asText().isBlank()) {
                errors.add(scope + "[" + i + "]: must be a non-blank string");
            } else {
                values.add(elem.asText());
            }
        }
        return values;
    }

    private PathSpec parsePathSpec(JsonNode parent, String field, String scope, List<String> errors) {
        if (!parent.has(field)) {
            return PathSpec.ROOT;
        }
        JsonNode value = parent.get(field);
        if (value.isNull()) {
            return PathSpec.NULL;
        }
        if (!value.isTextual()) {
            errors.add(scope + "." + field + ": path must be a string or null");
            return PathSpec.ROOT;
        }
        String expr = value.asText();
        if (expr.isBlank()) {
            errors.add(scope + "." + field + ": path must not be blank");
            return PathSpec.ROOT;
        }
        return PathSpec.of(expr);
    }

    private String optionalText(JsonNode parent, String field, String scope, List<String> errors) {
        if (!parent.has(field) || parent.get(field).isNull()) {
            return null;
        }
        JsonNode value = parent.get(field);
        if (!value.isTextual()) {
            errors.add(scope + "." + field + ": must be a string");
            return null;
        }
        return value.asText();
    }

    private Integer optionalInt(JsonNode parent, String field, String scope, List<String> errors) {
        if (!parent.has(field) || parent.get(field).isNull()) {
            return null;
        }
        JsonNode value = parent.get(field);
        if (!value.isIntegralNumber() || !value.canConvertToInt()) {
            errors.add(scope + "." + field + ": must be a 32-bit integer");
            return null;
        }
        return value.asInt();
    }

    private void rejectUnknownFields(
            JsonNode node, Set<String> allowed, String scope, List<String> errors) {
        Iterator<String> fieldNames = node.fieldNames();
        while (fieldNames.hasNext()) {
            String field = fieldNames.next();
            if (!allowed.contains(field)) {
                errors.add(scope + ": unknown or unsupported field '" + field + "'");
            }
        }
    }

    private void validateQueryLanguage(JsonNode node, String scope, List<String> errors) {
        if (!node.has("QueryLanguage") || node.get("QueryLanguage").isNull()) {
            return;
        }
        JsonNode ql = node.get("QueryLanguage");
        if (!ql.isTextual() || !"JSONPath".equals(ql.asText())) {
            errors.add(scope + ".QueryLanguage: only 'JSONPath' is supported, got '" + ql.asText() + "'");
        }
    }

    private Double optionalDouble(JsonNode parent, String field, String scope, List<String> errors) {
        if (!parent.has(field) || parent.get(field).isNull()) {
            return null;
        }
        JsonNode value = parent.get(field);
        if (!value.isNumber()) {
            errors.add(scope + "." + field + ": must be a number");
            return null;
        }
        return value.asDouble();
    }

    private JsonNode optionalObject(JsonNode parent, String field, String scope, List<String> errors) {
        if (!parent.has(field) || parent.get(field).isNull()) {
            return null;
        }
        JsonNode value = parent.get(field);
        if (!value.isObject()) {
            errors.add(scope + "." + field + ": must be a JSON object");
            return null;
        }
        return value.deepCopy();
    }

    private boolean optionalEnd(JsonNode parent, String scope, List<String> errors) {
        if (!parent.has("End") || parent.get("End").isNull()) {
            return false;
        }
        JsonNode value = parent.get("End");
        if (!value.isBoolean()) {
            errors.add(scope + ".End: must be a boolean");
            return false;
        }
        return value.asBoolean();
    }
}
