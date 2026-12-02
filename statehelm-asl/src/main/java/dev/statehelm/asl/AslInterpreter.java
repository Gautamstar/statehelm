package dev.statehelm.asl;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.core.asl.AslContext;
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
import dev.statehelm.core.error.AslRuntimeException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * In-memory Amazon States Language (ASL) interpreter executing compiled
 * {@link StateMachineDefinition}s with full data-flow pipeline, {@code Retry}/{@code Catch},
 * {@code Parallel}, and inline {@code Map} semantics.
 */
public final class AslInterpreter {

    private final ObjectMapper objectMapper;
    private final JsonPathEvaluator jsonPathEvaluator;
    private final PayloadTemplateEvaluator templateEvaluator;
    private final ChoiceEvaluator choiceEvaluator;
    private final RetryPolicy retryPolicy;
    private final Clock clock;

    public AslInterpreter() {
        this(new ObjectMapper(), Clock.systemUTC(), new RetryPolicy());
    }

    public AslInterpreter(ObjectMapper objectMapper, Clock clock, RetryPolicy retryPolicy) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.retryPolicy = Objects.requireNonNull(retryPolicy, "retryPolicy must not be null");
        this.jsonPathEvaluator = new JsonPathEvaluator(objectMapper);
        IntrinsicEvaluator intrinsicEvaluator = new IntrinsicEvaluator(jsonPathEvaluator);
        this.templateEvaluator = new PayloadTemplateEvaluator(jsonPathEvaluator, intrinsicEvaluator);
        this.choiceEvaluator = new ChoiceEvaluator(jsonPathEvaluator);
    }

    /** Callback invoked by {@code Task} states. */
    @FunctionalInterface
    public interface TaskInvoker {
        JsonNode invoke(String resource, JsonNode input, AslContext context) throws AslRuntimeException;
    }

    /** Observer notified whenever a {@code Wait} state is reached (without sleeping). */
    @FunctionalInterface
    public interface WaitObserver {
        void onWait(WaitRecord waitRecord);
    }

    /** Recorded {@code Wait} state duration or timestamp. */
    public record WaitRecord(String stateName, WaitType type, Integer seconds, String timestamp) {
        public enum WaitType {
            SECONDS,
            TIMESTAMP
        }
    }

    /** Outcome of executing a {@link StateMachineDefinition}. */
    public record ExecutionResult(
            Status status,
            JsonNode output,
            String error,
            String cause,
            List<WaitRecord> waits
    ) {
        public enum Status {
            SUCCEEDED,
            FAILED
        }

        public ExecutionResult {
            output = output == null ? null : output.deepCopy();
            waits = waits == null ? List.of() : List.copyOf(waits);
        }

        public static ExecutionResult succeeded(JsonNode output, List<WaitRecord> waits) {
            return new ExecutionResult(Status.SUCCEEDED, output, null, null, waits);
        }

        public static ExecutionResult failed(String error, String cause, List<WaitRecord> waits) {
            return new ExecutionResult(Status.FAILED, null, error, cause, waits);
        }
    }

    /**
     * Executes a compiled state machine with a default {@link AslContext} and no-op {@link WaitObserver}.
     */
    public ExecutionResult execute(
            StateMachineDefinition definition, JsonNode input, TaskInvoker taskInvoker) {
        JsonNode safeInput = input == null ? objectMapper.createObjectNode() : input.deepCopy();
        AslContext defaultContext = AslContext.initial(
                "arn:aws:states:local:000000000000:execution:local:exec-1",
                "exec-1",
                safeInput,
                "arn:aws:iam::000000000000:role/StatehelmRole",
                clock.instant(),
                "arn:aws:states:local:000000000000:stateMachine:local",
                "local",
                definition.startAt());
        return execute(definition, safeInput, defaultContext, taskInvoker, ignored -> {});
    }

    /**
     * Executes a compiled state machine with explicit initial context, task invoker, and wait observer.
     */
    public ExecutionResult execute(
            StateMachineDefinition definition,
            JsonNode input,
            AslContext initialContext,
            TaskInvoker taskInvoker,
            WaitObserver waitObserver) {
        Objects.requireNonNull(definition, "definition must not be null");
        Objects.requireNonNull(initialContext, "initialContext must not be null");
        Objects.requireNonNull(taskInvoker, "taskInvoker must not be null");
        WaitObserver observer = waitObserver == null ? ignored -> {} : waitObserver;

        List<WaitRecord> waits = new ArrayList<>();
        try {
            JsonNode output = executeMachine(definition, input, initialContext, taskInvoker, observer, waits);
            return ExecutionResult.succeeded(output, waits);
        } catch (AslRuntimeException e) {
            return ExecutionResult.failed(e.getErrorCode(), e.getCauseMessage(), waits);
        }
    }

    private JsonNode executeMachine(
            StateMachineDefinition definition,
            JsonNode input,
            AslContext context,
            TaskInvoker taskInvoker,
            WaitObserver waitObserver,
            List<WaitRecord> waits) {
        String currentStateName = definition.startAt();
        JsonNode currentPayload = input == null ? objectMapper.createObjectNode() : input.deepCopy();

        while (true) {
            AslState state = definition.requireState(currentStateName);
            AslContext stateContext = context.withState(currentStateName, Instant.now(clock));

            StepOutcome outcome = switch (state) {
                case PassState pass -> executePass(pass, currentPayload, stateContext);
                case SucceedState succeed -> executeSucceed(succeed, currentPayload, stateContext);
                case FailState fail -> executeFail(fail, currentPayload, stateContext);
                case ChoiceState choice -> executeChoice(choice, currentPayload, stateContext);
                case WaitState wait -> executeWait(wait, currentPayload, stateContext, waitObserver, waits);
                case TaskState task -> executeTask(task, currentPayload, stateContext, taskInvoker);
                case ParallelState parallel -> executeParallel(
                        parallel, currentPayload, stateContext, taskInvoker, waitObserver, waits);
                case MapState map -> executeMap(
                        map, currentPayload, stateContext, taskInvoker, waitObserver, waits);
            };

            if (outcome.terminal()) {
                return outcome.output();
            }
            currentStateName = outcome.nextState();
            currentPayload = outcome.output();
        }
    }

    private StepOutcome executePass(PassState pass, JsonNode rawInput, AslContext context) {
        JsonNode effectiveInput = jsonPathEvaluator.applyInputPath(pass.inputPath(), rawInput, context);
        if (pass.parameters() != null) {
            effectiveInput = templateEvaluator.evaluate(pass.parameters(), effectiveInput, context);
        }
        JsonNode stateResult = pass.result() != null ? pass.result().deepCopy() : effectiveInput;
        JsonNode postResult = jsonPathEvaluator.applyResultPath(pass.resultPath(), rawInput, stateResult);
        JsonNode output = jsonPathEvaluator.applyOutputPath(pass.outputPath(), postResult, context);
        return pass.end() ? StepOutcome.end(output) : StepOutcome.next(pass.next(), output);
    }

    private StepOutcome executeSucceed(SucceedState succeed, JsonNode rawInput, AslContext context) {
        JsonNode effectiveInput = jsonPathEvaluator.applyInputPath(succeed.inputPath(), rawInput, context);
        JsonNode output = jsonPathEvaluator.applyOutputPath(succeed.outputPath(), effectiveInput, context);
        return StepOutcome.end(output);
    }

    private StepOutcome executeFail(FailState fail, JsonNode rawInput, AslContext context) {
        String error = fail.error();
        if (fail.errorPath() != null) {
            JsonNode errNode = jsonPathEvaluator.evaluate(fail.errorPath(), rawInput, context);
            if (!errNode.isTextual()) {
                throw new AslRuntimeException("States.Runtime", "Fail ErrorPath must resolve to a string");
            }
            error = errNode.asText();
        }
        String cause = fail.cause();
        if (fail.causePath() != null) {
            JsonNode causeNode = jsonPathEvaluator.evaluate(fail.causePath(), rawInput, context);
            if (!causeNode.isTextual()) {
                throw new AslRuntimeException("States.Runtime", "Fail CausePath must resolve to a string");
            }
            cause = causeNode.asText();
        }
        throw new AslRuntimeException(error == null ? "States.TaskFailed" : error, cause);
    }

    private StepOutcome executeChoice(ChoiceState choice, JsonNode rawInput, AslContext context) {
        JsonNode effectiveInput = jsonPathEvaluator.applyInputPath(choice.inputPath(), rawInput, context);
        String nextState = null;
        for (ChoiceRule rule : choice.choices()) {
            if (choiceEvaluator.matches(rule, effectiveInput, context)) {
                nextState = rule.next();
                break;
            }
        }
        if (nextState == null) {
            if (choice.defaultNext() != null) {
                nextState = choice.defaultNext();
            } else {
                throw new AslRuntimeException(
                        "States.NoChoiceMatched",
                        "No choice rule matched in Choice state '" + choice.name() + "'");
            }
        }
        JsonNode output = jsonPathEvaluator.applyOutputPath(choice.outputPath(), effectiveInput, context);
        return StepOutcome.next(nextState, output);
    }

    private StepOutcome executeWait(
            WaitState wait,
            JsonNode rawInput,
            AslContext context,
            WaitObserver waitObserver,
            List<WaitRecord> waits) {
        JsonNode effectiveInput = jsonPathEvaluator.applyInputPath(wait.inputPath(), rawInput, context);
        WaitRecord record;
        if (wait.seconds() != null) {
            record = new WaitRecord(wait.name(), WaitRecord.WaitType.SECONDS, wait.seconds(), null);
        } else if (wait.secondsPath() != null) {
            JsonNode secNode = jsonPathEvaluator.evaluate(wait.secondsPath(), effectiveInput, context);
            if (!secNode.isIntegralNumber() || secNode.asInt() < 0) {
                throw new AslRuntimeException(
                        "States.Runtime",
                        "Wait SecondsPath must resolve to a non-negative integer");
            }
            record = new WaitRecord(wait.name(), WaitRecord.WaitType.SECONDS, secNode.asInt(), null);
        } else if (wait.timestamp() != null) {
            record = new WaitRecord(wait.name(), WaitRecord.WaitType.TIMESTAMP, null, wait.timestamp());
        } else {
            JsonNode tsNode = jsonPathEvaluator.evaluate(wait.timestampPath(), effectiveInput, context);
            if (!tsNode.isTextual()) {
                throw new AslRuntimeException(
                        "States.Runtime",
                        "Wait TimestampPath must resolve to a timestamp string");
            }
            record = new WaitRecord(wait.name(), WaitRecord.WaitType.TIMESTAMP, null, tsNode.asText());
        }
        waits.add(record);
        waitObserver.onWait(record);

        JsonNode output = jsonPathEvaluator.applyOutputPath(wait.outputPath(), effectiveInput, context);
        return wait.end() ? StepOutcome.end(output) : StepOutcome.next(wait.next(), output);
    }

    private StepOutcome executeTask(
            TaskState task, JsonNode rawInput, AslContext context, TaskInvoker taskInvoker) {
        return executeWithRetryAndCatch(
                true,
                task.inputPath(),
                task.parameters(),
                task.resultSelector(),
                task.resultPath(),
                task.outputPath(),
                task.retry(),
                task.catchRules(),
                task.next(),
                task.end(),
                rawInput,
                context,
                (effectiveInput, attemptContext) -> {
                    try {
                        return taskInvoker.invoke(task.resource(), effectiveInput, attemptContext);
                    } catch (AslRuntimeException ex) {
                        throw ex;
                    } catch (RuntimeException ex) {
                        throw new AslRuntimeException("States.TaskFailed", ex.getMessage(), ex);
                    }
                });
    }

    private StepOutcome executeParallel(
            ParallelState parallel,
            JsonNode rawInput,
            AslContext context,
            TaskInvoker taskInvoker,
            WaitObserver waitObserver,
            List<WaitRecord> waits) {
        return executeWithRetryAndCatch(
                false,
                parallel.inputPath(),
                parallel.parameters(),
                parallel.resultSelector(),
                parallel.resultPath(),
                parallel.outputPath(),
                parallel.retry(),
                parallel.catchRules(),
                parallel.next(),
                parallel.end(),
                rawInput,
                context,
                (effectiveInput, attemptContext) -> {
                    ArrayNode branchResults = objectMapper.createArrayNode();
                    for (StateMachineDefinition branch : parallel.branches()) {
                        JsonNode branchOut = executeMachine(
                                branch, effectiveInput.deepCopy(), attemptContext, taskInvoker, waitObserver, waits);
                        branchResults.add(branchOut);
                    }
                    return branchResults;
                });
    }

    private StepOutcome executeMap(
            MapState map,
            JsonNode rawInput,
            AslContext context,
            TaskInvoker taskInvoker,
            WaitObserver waitObserver,
            List<WaitRecord> waits) {
        return executeWithRetryAndCatch(
                false,
                map.inputPath(),
                null,
                map.resultSelector(),
                map.resultPath(),
                map.outputPath(),
                map.retry(),
                map.catchRules(),
                map.next(),
                map.end(),
                rawInput,
                context,
                (inputPathOutput, attemptContext) -> {
                    String itemsPath = map.itemsPath() == null ? "$" : map.itemsPath();
                    JsonNode itemsNode = jsonPathEvaluator.evaluate(itemsPath, inputPathOutput, attemptContext);
                    if (!itemsNode.isArray()) {
                        throw new AslRuntimeException(
                                "States.Runtime",
                                "Map ItemsPath '" + itemsPath + "' must resolve to a JSON array");
                    }
                    JsonNode itemTemplate = map.itemSelector() != null ? map.itemSelector() : map.parameters();
                    ArrayNode itemResults = objectMapper.createArrayNode();
                    for (int i = 0; i < itemsNode.size(); i++) {
                        JsonNode item = itemsNode.get(i);
                        AslContext itemContext = attemptContext.withMapItem(i, item);
                        JsonNode itemInput = itemTemplate != null
                                ? templateEvaluator.evaluate(itemTemplate, inputPathOutput, itemContext)
                                : item.deepCopy();
                        JsonNode itemOut = executeMachine(
                                map.iterator(), itemInput, itemContext, taskInvoker, waitObserver, waits);
                        itemResults.add(itemOut);
                    }
                    return itemResults;
                });
    }

    @FunctionalInterface
    private interface StateAction {
        JsonNode run(JsonNode effectiveInput, AslContext attemptContext);
    }

    private StepOutcome executeWithRetryAndCatch(
            boolean isTaskState,
            PathSpec inputPath,
            JsonNode parameters,
            JsonNode resultSelector,
            PathSpec resultPath,
            PathSpec outputPath,
            List<RetryRule> retryRules,
            List<CatchRule> catchRules,
            String next,
            boolean end,
            JsonNode rawInput,
            AslContext context,
            StateAction action) {
        JsonNode inputPathOutput = jsonPathEvaluator.applyInputPath(inputPath, rawInput, context);
        int[] ruleAttempts = new int[retryRules.size()];
        int totalRetries = 0;

        JsonNode stateResult;
        AslContext finalContext;
        while (true) {
            AslContext attemptContext = totalRetries == 0 ? context : context.withRetryCount(totalRetries);
            try {
                JsonNode effectiveInput = parameters != null
                        ? templateEvaluator.evaluate(parameters, inputPathOutput, attemptContext)
                        : inputPathOutput;
                stateResult = action.run(effectiveInput, attemptContext);
                finalContext = attemptContext;
                break;
            } catch (AslRuntimeException ex) {
                if ("States.Runtime".equals(ex.getErrorCode())) {
                    throw ex;
                }
                int matchedRetryIdx = findMatchingRetryIndex(retryRules, ex.getErrorCode(), isTaskState);
                if (matchedRetryIdx >= 0 && ruleAttempts[matchedRetryIdx] < retryRules.get(matchedRetryIdx).maxAttempts()) {
                    ruleAttempts[matchedRetryIdx]++;
                    retryPolicy.computeDelaySeconds(retryRules.get(matchedRetryIdx), ruleAttempts[matchedRetryIdx]);
                    totalRetries++;
                    continue;
                }
                CatchRule catchRule = findMatchingCatch(catchRules, ex.getErrorCode(), isTaskState);
                if (catchRule != null) {
                    ObjectNode errorPayload = objectMapper.createObjectNode();
                    errorPayload.put("Error", ex.getErrorCode());
                    errorPayload.put("Cause", ex.getCauseMessage());
                    JsonNode merged = jsonPathEvaluator.applyResultPath(catchRule.resultPath(), rawInput, errorPayload);
                    return StepOutcome.next(catchRule.next(), merged);
                }
                throw ex;
            }
        }

        if (resultSelector != null) {
            stateResult = templateEvaluator.evaluate(resultSelector, stateResult, finalContext);
        }
        JsonNode postResult = jsonPathEvaluator.applyResultPath(resultPath, rawInput, stateResult);
        JsonNode output = jsonPathEvaluator.applyOutputPath(outputPath, postResult, finalContext);
        return end ? StepOutcome.end(output) : StepOutcome.next(next, output);
    }

    private int findMatchingRetryIndex(List<RetryRule> rules, String errorCode, boolean isTaskState) {
        for (int i = 0; i < rules.size(); i++) {
            if (retryPolicy.matchesError(rules.get(i).errorEquals(), errorCode, isTaskState)) {
                return i;
            }
        }
        return -1;
    }

    private CatchRule findMatchingCatch(List<CatchRule> rules, String errorCode, boolean isTaskState) {
        for (CatchRule rule : rules) {
            if (retryPolicy.matchesError(rule.errorEquals(), errorCode, isTaskState)) {
                return rule;
            }
        }
        return null;
    }

    private record StepOutcome(boolean terminal, String nextState, JsonNode output) {
        static StepOutcome end(JsonNode output) {
            return new StepOutcome(true, null, output);
        }

        static StepOutcome next(String nextState, JsonNode output) {
            return new StepOutcome(false, nextState, output);
        }
    }
}
