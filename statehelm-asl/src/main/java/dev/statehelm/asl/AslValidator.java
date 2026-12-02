package dev.statehelm.asl;

import com.jayway.jsonpath.InvalidPathException;
import com.jayway.jsonpath.JsonPath;
import dev.statehelm.core.asl.AslState;
import dev.statehelm.core.asl.CatchRule;
import dev.statehelm.core.asl.ChoiceRule;
import dev.statehelm.core.asl.ChoiceState;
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
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
        validatePathSpec(task.resultPath(), scope + ".ResultPath", errors);
        validatePathSpec(task.outputPath(), scope + ".OutputPath", errors);
        validateOptionalPath(task.timeoutSecondsPath(), scope + ".TimeoutSecondsPath", errors);
        validateOptionalPath(task.heartbeatSecondsPath(), scope + ".HeartbeatSecondsPath", errors);
        validateTransition(task.next(), task.end(), stateNames, scope, errors);
        validateRetryRules(task.retry(), scope + ".Retry", errors);
        validateCatchRules(task.catchRules(), stateNames, scope + ".Catch", errors);
    }

    private void validatePass(
            PassState pass, Set<String> stateNames, String scope, List<String> errors) {
        validatePathSpec(pass.inputPath(), scope + ".InputPath", errors);
        validatePathSpec(pass.resultPath(), scope + ".ResultPath", errors);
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
                if (cmp.operator().isPathOperator()) {
                    if (cmp.expectedValue() == null || !cmp.expectedValue().isTextual()) {
                        errors.add(scope + "." + cmp.operator().aslKey() + ": path operator requires a string path");
                    } else {
                        validatePathString(
                                cmp.expectedValue().asText(),
                                scope + "." + cmp.operator().aslKey(),
                                errors);
                    }
                }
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
        validatePathSpec(parallel.resultPath(), scope + ".ResultPath", errors);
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
        validatePathSpec(map.resultPath(), scope + ".ResultPath", errors);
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
            }
            validatePathSpec(rule.resultPath(), ruleScope + ".ResultPath", errors);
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
}
