package dev.statehelm.asl;

import com.fasterxml.jackson.databind.JsonNode;
import com.jayway.jsonpath.InvalidPathException;
import com.jayway.jsonpath.JsonPath;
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
import dev.statehelm.core.error.AslRuntimeException;
import dev.statehelm.core.error.AslValidationException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;

/**
 * Validates a parsed {@link StateMachineDefinition} against Amazon States Language (ASL) rules.
 */
public final class AslValidator {

    /**
     * Validates the given state machine definition, throwing {@link AslValidationException} if any
     * structural or semantic errors are found.
     *
     * @param definition compiled state machine definition
     * @throws AslValidationException if validation fails
     */
    public void validate(StateMachineDefinition definition) {
        Objects.requireNonNull(definition, "definition must not be null");
        List<String> errors = new ArrayList<>();
        validateMachine(definition, "root", errors);
        if (!errors.isEmpty()) {
            throw new AslValidationException(errors);
        }
    }

    private void validateMachine(StateMachineDefinition def, String scope, List<String> errors) {
        Map<String, AslState> states = def.states();
        if (states == null || states.isEmpty()) {
            errors.add(scope + ": 'States' must be non-empty");
            return;
        }
        if (def.startAt() == null || def.startAt().isBlank()) {
            errors.add(scope + ": missing or blank 'StartAt'");
        } else if (!states.containsKey(def.startAt())) {
            errors.add(scope + ": 'StartAt' references unknown state '" + def.startAt() + "'");
        }
        if (def.timeoutSeconds() != null && def.timeoutSeconds() <= 0) {
            errors.add(scope + ": 'TimeoutSeconds' must be positive");
        }

        Set<String> stateNames = states.keySet();
        for (AslState state : states.values()) {
            validateState(state, stateNames, scope + ".States." + state.name(), errors);
        }
        if (def.startAt() != null && states.containsKey(def.startAt())) {
            validateReachability(def.startAt(), states, scope, errors);
        }
    }

    private void validateState(
            AslState state, Set<String> stateNames, String scope, List<String> errors) {
        switch (state) {
            case TaskState task -> validateTask(task, stateNames, scope, errors);
            case PassState pass -> validatePass(pass, stateNames, scope, errors);
            case ChoiceState choice -> validateChoice(choice, stateNames, scope, errors);
            case WaitState wait -> validateWait(wait, stateNames, scope, errors);
            case ParallelState parallel -> validateParallel(parallel, stateNames, scope, errors);
            case MapState map -> validateMap(map, stateNames, scope, errors);
            case SucceedState succeed -> validateSucceed(succeed, scope, errors);
            case FailState fail -> validateFail(fail, scope, errors);
        }
    }

    private void validateTask(
            TaskState task, Set<String> stateNames, String scope, List<String> errors) {
        if (task.resource() == null || task.resource().isBlank()) {
            errors.add(scope + ": Task state must specify a non-blank 'Resource'");
        }
        validatePathSpec(task.inputPath(), scope + ".InputPath", errors);
        validatePayloadTemplate(task.parameters(), scope + ".Parameters", errors);
        validatePayloadTemplate(task.resultSelector(), scope + ".ResultSelector", errors);
        validateResultPath(task.resultPath(), scope + ".ResultPath", errors);
        validatePathSpec(task.outputPath(), scope + ".OutputPath", errors);
        if (task.timeoutSeconds() != null && task.timeoutSeconds() <= 0) {
            errors.add(scope + ".TimeoutSeconds: must be positive");
        }
        if (task.timeoutSeconds() != null && task.timeoutSecondsPath() != null) {
            errors.add(scope + ": Task cannot specify both 'TimeoutSeconds' and 'TimeoutSecondsPath'");
        }
        if (task.heartbeatSeconds() != null && task.heartbeatSeconds() <= 0) {
            errors.add(scope + ".HeartbeatSeconds: must be positive");
        }
        if (task.heartbeatSeconds() != null && task.heartbeatSecondsPath() != null) {
            errors.add(scope + ": Task cannot specify both 'HeartbeatSeconds' and 'HeartbeatSecondsPath'");
        }
        if (task.heartbeatSeconds() != null
                && task.timeoutSeconds() != null
                && task.heartbeatSeconds() >= task.timeoutSeconds()) {
            errors.add(scope + ": 'HeartbeatSeconds' must be strictly less than 'TimeoutSeconds'");
        }
        validateOptionalPath(task.timeoutSecondsPath(), scope + ".TimeoutSecondsPath", errors);
        validateOptionalPath(task.heartbeatSecondsPath(), scope + ".HeartbeatSecondsPath", errors);
        validateTransition(task.next(), task.end(), stateNames, scope, errors);
        validateRetryRules(task.retry(), scope + ".Retry", errors);
        validateCatchRules(task.catchRules(), stateNames, scope + ".Catch", errors);
    }

    private void validatePass(
            PassState pass, Set<String> stateNames, String scope, List<String> errors) {
        validatePathSpec(pass.inputPath(), scope + ".InputPath", errors);
        validatePayloadTemplate(pass.parameters(), scope + ".Parameters", errors);
        validateResultPath(pass.resultPath(), scope + ".ResultPath", errors);
        validatePathSpec(pass.outputPath(), scope + ".OutputPath", errors);
        validateTransition(pass.next(), pass.end(), stateNames, scope, errors);
    }

    private void validateChoice(
            ChoiceState choice, Set<String> stateNames, String scope, List<String> errors) {
        validatePathSpec(choice.inputPath(), scope + ".InputPath", errors);
        validatePathSpec(choice.outputPath(), scope + ".OutputPath", errors);
        if (choice.choices().isEmpty()) {
            errors.add(scope + ": Choice state must specify at least one rule in 'Choices'");
        }
        for (int i = 0; i < choice.choices().size(); i++) {
            ChoiceRule rule = choice.choices().get(i);
            String ruleScope = scope + ".Choices[" + i + "]";
            if (rule.next() == null || rule.next().isBlank()) {
                errors.add(ruleScope + ": Choice rule must specify 'Next'");
            } else if (!stateNames.contains(rule.next())) {
                errors.add(ruleScope + ": Choice 'Next' references unknown state '" + rule.next() + "'");
            }
            validateChoiceRule(rule, ruleScope, errors);
        }
        if (choice.defaultNext() != null) {
            if (choice.defaultNext().isBlank() || !stateNames.contains(choice.defaultNext())) {
                errors.add(scope + ": Choice 'Default' references unknown state '" + choice.defaultNext() + "'");
            }
        }
    }

    private void validateChoiceRule(ChoiceRule rule, String scope, List<String> errors) {
        switch (rule) {
            case ChoiceRule.AndRule and -> {
                if (and.rules().isEmpty()) {
                    errors.add(scope + ": 'And' must contain at least one rule");
                }
                for (int i = 0; i < and.rules().size(); i++) {
                    validateChoiceRule(and.rules().get(i), scope + ".And[" + i + "]", errors);
                }
            }
            case ChoiceRule.OrRule or -> {
                if (or.rules().isEmpty()) {
                    errors.add(scope + ": 'Or' must contain at least one rule");
                }
                for (int i = 0; i < or.rules().size(); i++) {
                    validateChoiceRule(or.rules().get(i), scope + ".Or[" + i + "]", errors);
                }
            }
            case ChoiceRule.NotRule not -> validateChoiceRule(not.rule(), scope + ".Not", errors);
            case ChoiceRule.ComparisonRule cmp -> {
                validatePathString(cmp.variable(), scope + ".Variable", errors);
                validateComparisonExpectedValue(cmp, scope, errors);
            }
        }
    }

    private void validateComparisonExpectedValue(
            ChoiceRule.ComparisonRule cmp, String scope, List<String> errors) {
        ComparisonOperator op = cmp.operator();
        com.fasterxml.jackson.databind.JsonNode expected = cmp.expectedValue();
        String opScope = scope + "." + op.aslKey();
        if (expected == null || expected.isNull()) {
            errors.add(opScope + ": operand value must not be null");
            return;
        }
        if (op.isPathOperator()) {
            if (!expected.isTextual()) {
                errors.add(opScope + ": path operator requires a string path");
            } else {
                validatePathString(expected.asText(), opScope, errors);
            }
            return;
        }
        switch (op) {
            case IS_PRESENT, IS_NULL, IS_NUMERIC, IS_STRING, IS_BOOLEAN, IS_TIMESTAMP, BOOLEAN_EQUALS -> {
                if (!expected.isBoolean()) {
                    errors.add(opScope + ": operand must be a boolean");
                }
            }
            case STRING_EQUALS, STRING_LESS_THAN, STRING_GREATER_THAN,
                    STRING_LESS_THAN_EQUALS, STRING_GREATER_THAN_EQUALS, STRING_MATCHES -> {
                if (!expected.isTextual()) {
                    errors.add(opScope + ": operand must be a string");
                }
            }
            case NUMERIC_EQUALS, NUMERIC_LESS_THAN, NUMERIC_GREATER_THAN,
                    NUMERIC_LESS_THAN_EQUALS, NUMERIC_GREATER_THAN_EQUALS -> {
                if (!expected.isNumber()) {
                    errors.add(opScope + ": operand must be a number");
                }
            }
            case TIMESTAMP_EQUALS, TIMESTAMP_LESS_THAN, TIMESTAMP_GREATER_THAN,
                    TIMESTAMP_LESS_THAN_EQUALS, TIMESTAMP_GREATER_THAN_EQUALS -> {
                if (!expected.isTextual()) {
                    errors.add(opScope + ": operand must be an RFC3339 timestamp string");
                } else {
                    try {
                        OffsetDateTime.parse(expected.asText());
                    } catch (DateTimeParseException e) {
                        errors.add(opScope + ": operand is not a valid RFC3339 timestamp: " + expected.asText());
                    }
                }
            }
            default -> {
                // Path operators are handled above.
            }
        }
    }

    private void validateWait(
            WaitState wait, Set<String> stateNames, String scope, List<String> errors) {
        validatePathSpec(wait.inputPath(), scope + ".InputPath", errors);
        validatePathSpec(wait.outputPath(), scope + ".OutputPath", errors);

        int count = 0;
        if (wait.seconds() != null) {
            count++;
            if (wait.seconds() < 0) {
                errors.add(scope + ": Wait 'Seconds' must be non-negative");
            }
        }
        if (wait.secondsPath() != null) {
            count++;
            validatePathString(wait.secondsPath(), scope + ".SecondsPath", errors);
        }
        if (wait.timestamp() != null) {
            count++;
            try {
                OffsetDateTime.parse(wait.timestamp());
            } catch (DateTimeParseException e) {
                errors.add(scope + ": Wait 'Timestamp' is not a valid RFC3339 timestamp: " + wait.timestamp());
            }
        }
        if (wait.timestampPath() != null) {
            count++;
            validatePathString(wait.timestampPath(), scope + ".TimestampPath", errors);
        }
        if (count != 1) {
            errors.add(scope + ": Wait state must specify exactly one of Seconds, SecondsPath, Timestamp, or TimestampPath");
        }
        validateTransition(wait.next(), wait.end(), stateNames, scope, errors);
    }

    private void validateParallel(
            ParallelState parallel, Set<String> stateNames, String scope, List<String> errors) {
        validatePathSpec(parallel.inputPath(), scope + ".InputPath", errors);
        validatePayloadTemplate(parallel.parameters(), scope + ".Parameters", errors);
        validatePayloadTemplate(parallel.resultSelector(), scope + ".ResultSelector", errors);
        validateResultPath(parallel.resultPath(), scope + ".ResultPath", errors);
        validatePathSpec(parallel.outputPath(), scope + ".OutputPath", errors);
        if (parallel.branches() == null || parallel.branches().isEmpty()) {
            errors.add(scope + ": Parallel state must specify a non-empty 'Branches' array");
        } else {
            for (int i = 0; i < parallel.branches().size(); i++) {
                validateMachine(parallel.branches().get(i), scope + ".Branches[" + i + "]", errors);
            }
        }
        validateTransition(parallel.next(), parallel.end(), stateNames, scope, errors);
        validateRetryRules(parallel.retry(), scope + ".Retry", errors);
        validateCatchRules(parallel.catchRules(), stateNames, scope + ".Catch", errors);
    }

    private void validateMap(
            MapState map, Set<String> stateNames, String scope, List<String> errors) {
        validatePathSpec(map.inputPath(), scope + ".InputPath", errors);
        validateOptionalPath(map.itemsPath(), scope + ".ItemsPath", errors);
        validatePayloadTemplate(map.parameters(), scope + ".Parameters", errors);
        validatePayloadTemplate(map.itemSelector(), scope + ".ItemSelector", errors);
        validatePayloadTemplate(map.resultSelector(), scope + ".ResultSelector", errors);
        validateResultPath(map.resultPath(), scope + ".ResultPath", errors);
        validatePathSpec(map.outputPath(), scope + ".OutputPath", errors);
        if (map.maxConcurrency() != null && map.maxConcurrency() < 0) {
            errors.add(scope + ": Map 'MaxConcurrency' must be non-negative");
        }
        if (map.iterator() == null) {
            errors.add(scope + ": Map state must specify 'ItemProcessor' or 'Iterator'");
        } else {
            validateMachine(map.iterator(), scope + ".ItemProcessor", errors);
        }
        validateTransition(map.next(), map.end(), stateNames, scope, errors);
        validateRetryRules(map.retry(), scope + ".Retry", errors);
        validateCatchRules(map.catchRules(), stateNames, scope + ".Catch", errors);
    }

    private void validateSucceed(SucceedState succeed, String scope, List<String> errors) {
        validatePathSpec(succeed.inputPath(), scope + ".InputPath", errors);
        validatePathSpec(succeed.outputPath(), scope + ".OutputPath", errors);
    }

    private void validateFail(FailState fail, String scope, List<String> errors) {
        if (fail.error() != null && fail.errorPath() != null) {
            errors.add(scope + ": Fail state cannot specify both 'Error' and 'ErrorPath'");
        }
        if (fail.cause() != null && fail.causePath() != null) {
            errors.add(scope + ": Fail state cannot specify both 'Cause' and 'CausePath'");
        }
        validateOptionalPath(fail.errorPath(), scope + ".ErrorPath", errors);
        validateOptionalPath(fail.causePath(), scope + ".CausePath", errors);
    }

    private void validateTransition(
            String next, boolean end, Set<String> stateNames, String scope, List<String> errors) {
        boolean hasNext = next != null && !next.isBlank();
        if (hasNext && end) {
            errors.add(scope + ": state cannot specify both 'Next' and 'End: true'");
        } else if (!hasNext && !end) {
            errors.add(scope + ": non-terminal state must specify either 'Next' or 'End: true'");
        } else if (hasNext && !stateNames.contains(next)) {
            errors.add(scope + ": 'Next' references unknown state '" + next + "'");
        }
    }

    private void validateRetryRules(List<RetryRule> rules, String scope, List<String> errors) {
        for (int i = 0; i < rules.size(); i++) {
            RetryRule rule = rules.get(i);
            String ruleScope = scope + "[" + i + "]";
            if (rule.errorEquals().isEmpty()) {
                errors.add(ruleScope + ": Retry rule must specify non-empty 'ErrorEquals'");
            } else if (rule.errorEquals().contains("States.ALL")) {
                if (rule.errorEquals().size() != 1) {
                    errors.add(ruleScope + ".ErrorEquals: 'States.ALL' must be the only element");
                }
                if (i != rules.size() - 1) {
                    errors.add(ruleScope + ".ErrorEquals: 'States.ALL' must be the last Retry rule");
                }
            }
            if (rule.intervalSeconds() < 0) {
                errors.add(ruleScope + ": 'IntervalSeconds' must be non-negative");
            }
            if (rule.maxAttempts() < 0) {
                errors.add(ruleScope + ": 'MaxAttempts' must be non-negative");
            }
            if (rule.backoffRate() < 1.0) {
                errors.add(ruleScope + ": 'BackoffRate' must be >= 1.0");
            }
            if (rule.maxDelaySeconds() != null && rule.maxDelaySeconds() < 0) {
                errors.add(ruleScope + ": 'MaxDelaySeconds' must be non-negative");
            }
            if (rule.jitterStrategy() != null
                    && !"FULL".equals(rule.jitterStrategy())
                    && !"NONE".equals(rule.jitterStrategy())) {
                errors.add(ruleScope + ": 'JitterStrategy' must be 'FULL' or 'NONE'");
            }
        }
    }

    private void validateCatchRules(
            List<CatchRule> rules, Set<String> stateNames, String scope, List<String> errors) {
        for (int i = 0; i < rules.size(); i++) {
            CatchRule rule = rules.get(i);
            String ruleScope = scope + "[" + i + "]";
            if (rule.errorEquals().isEmpty()) {
                errors.add(ruleScope + ": Catch rule must specify non-empty 'ErrorEquals'");
            } else if (rule.errorEquals().contains("States.ALL")) {
                if (rule.errorEquals().size() != 1) {
                    errors.add(ruleScope + ".ErrorEquals: 'States.ALL' must be the only element");
                }
                if (i != rules.size() - 1) {
                    errors.add(ruleScope + ".ErrorEquals: 'States.ALL' must be the last Catch rule");
                }
            }
            validateResultPath(rule.resultPath(), ruleScope + ".ResultPath", errors);
            if (rule.next() == null || rule.next().isBlank()) {
                errors.add(ruleScope + ": Catch rule must specify 'Next'");
            } else if (!stateNames.contains(rule.next())) {
                errors.add(ruleScope + ": Catch 'Next' references unknown state '" + rule.next() + "'");
            }
        }
    }

    private void validatePathSpec(PathSpec pathSpec, String scope, List<String> errors) {
        if (pathSpec instanceof PathSpec.Expression(String expr)) {
            validatePathString(expr, scope, errors);
        }
    }

    private void validateOptionalPath(String path, String scope, List<String> errors) {
        if (path != null) {
            validatePathString(path, scope, errors);
        }
    }

    private void validatePathString(String path, String scope, List<String> errors) {
        if (path == null || path.isBlank()) {
            errors.add(scope + ": invalid PathSpec (must not be blank)");
            return;
        }
        if ("$".equals(path)) {
            return;
        }
        boolean validPrefix = path.startsWith("$.")
                || path.startsWith("$[")
                || path.startsWith("$$.")
                || path.startsWith("$$[");
        if (!validPrefix || path.endsWith(".") || "$$.".equals(path) || "$.".equals(path)) {
            errors.add(scope + ": invalid PathSpec syntax '" + path + "'");
            return;
        }
        String jsonPathExpr = path.startsWith("$$") ? path.substring(1) : path;
        try {
            JsonPath.compile(jsonPathExpr);
        } catch (InvalidPathException e) {
            errors.add(scope + ": invalid PathSpec syntax '" + path + "': " + e.getMessage());
        }
    }

    private void validateResultPath(PathSpec pathSpec, String scope, List<String> errors) {
        if (pathSpec instanceof PathSpec.Expression(String expr)) {
            if ("$".equals(expr)) {
                return;
            }
            if (!expr.startsWith("$.") || expr.startsWith("$..") || expr.endsWith(".")) {
                errors.add(scope + ": invalid PathSpec for ResultPath '" + expr + "' (must be '$', null, or dot-property path)");
                return;
            }
            String remainder = expr.substring(2);
            if (remainder.isEmpty()) {
                errors.add(scope + ": invalid PathSpec for ResultPath '" + expr + "'");
                return;
            }
            String[] segments = remainder.split("\\.", -1);
            for (String segment : segments) {
                if (segment.isEmpty()
                        || segment.contains("[")
                        || segment.contains("]")
                        || segment.contains("*")
                        || segment.contains(" ")
                        || segment.contains("?")
                        || segment.contains("@")) {
                    errors.add(scope + ": invalid PathSpec for ResultPath '" + expr + "' (array indexing and wildcards are not allowed)");
                    return;
                }
            }
        }
    }

    private void validatePayloadTemplate(JsonNode template, String scope, List<String> errors) {
        if (template == null) {
            return;
        }
        if (template.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = template.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode val = entry.getValue();
                if (key.endsWith(".$")) {
                    String fieldScope = scope + "." + key;
                    if (!val.isTextual()) {
                        errors.add(fieldScope + ": dynamic template field must have a string expression");
                        continue;
                    }
                    String expr = val.asText().trim();
                    if (expr.startsWith("States.")) {
                        try {
                            IntrinsicEvaluator.validateSyntax(expr);
                        } catch (AslRuntimeException e) {
                            errors.add(fieldScope + ": invalid intrinsic expression: " + e.getCauseMessage());
                        }
                    } else if (expr.startsWith("$")) {
                        validatePathString(expr, fieldScope, errors);
                    } else {
                        errors.add(fieldScope + ": dynamic template expression must start with '$', '$$', or 'States.'");
                    }
                } else {
                    validatePayloadTemplate(val, scope + "." + key, errors);
                }
            }
        } else if (template.isArray()) {
            for (int i = 0; i < template.size(); i++) {
                validatePayloadTemplate(template.get(i), scope + "[" + i + "]", errors);
            }
        }
    }

    private void validateReachability(
            String startAt, Map<String, AslState> states, String scope, List<String> errors) {
        Set<String> visited = new HashSet<>();
        Queue<String> queue = new ArrayDeque<>();
        visited.add(startAt);
        queue.add(startAt);

        while (!queue.isEmpty()) {
            String current = queue.poll();
            AslState state = states.get(current);
            if (state == null) {
                continue;
            }
            for (String target : outgoingTargets(state)) {
                if (target != null && states.containsKey(target) && visited.add(target)) {
                    queue.add(target);
                }
            }
        }

        for (String stateName : states.keySet()) {
            if (!visited.contains(stateName)) {
                errors.add(scope + ".States." + stateName + ": state is unreachable from StartAt '" + startAt + "'");
            }
        }
    }

    private List<String> outgoingTargets(AslState state) {
        List<String> targets = new ArrayList<>();
        switch (state) {
            case TaskState task -> {
                if (task.next() != null) targets.add(task.next());
                for (CatchRule c : task.catchRules()) targets.add(c.next());
            }
            case PassState pass -> {
                if (pass.next() != null) targets.add(pass.next());
            }
            case ChoiceState choice -> {
                for (ChoiceRule rule : choice.choices()) targets.add(rule.next());
                if (choice.defaultNext() != null) targets.add(choice.defaultNext());
            }
            case WaitState wait -> {
                if (wait.next() != null) targets.add(wait.next());
            }
            case ParallelState parallel -> {
                if (parallel.next() != null) targets.add(parallel.next());
                for (CatchRule c : parallel.catchRules()) targets.add(c.next());
            }
            case MapState map -> {
                if (map.next() != null) targets.add(map.next());
                for (CatchRule c : map.catchRules()) targets.add(c.next());
            }
            case SucceedState ignored -> {}
            case FailState ignored -> {}
        }
        return targets;
    }
}
