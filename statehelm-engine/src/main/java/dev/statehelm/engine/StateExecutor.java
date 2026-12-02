package dev.statehelm.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import dev.statehelm.asl.ChoiceEvaluator;
import dev.statehelm.asl.IntrinsicEvaluator;
import dev.statehelm.asl.JsonPathEvaluator;
import dev.statehelm.asl.PayloadTemplateEvaluator;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.asl.RetryPolicy;
import dev.statehelm.core.asl.AslContext;
import dev.statehelm.core.asl.AslState;
import dev.statehelm.core.asl.CatchRule;
import dev.statehelm.core.asl.MapState;
import dev.statehelm.core.asl.ParallelState;
import dev.statehelm.core.asl.RetryRule;
import dev.statehelm.core.asl.WaitState;
import dev.statehelm.core.asl.ChoiceRule;
import dev.statehelm.core.asl.ChoiceState;
import dev.statehelm.core.asl.FailState;
import dev.statehelm.core.asl.PassState;
import dev.statehelm.core.asl.PathSpec;
import dev.statehelm.core.asl.SucceedState;
import dev.statehelm.core.asl.TaskState;
import dev.statehelm.core.error.AslRuntimeException;
import dev.statehelm.targets.InvocationRequest;
import dev.statehelm.targets.InvocationResult;
import dev.statehelm.targets.TaskInvoker;
import org.springframework.dao.DataAccessException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Interprets exactly one state of one step job and returns an {@link Outcome}. It never touches the
 * database, which keeps it safe to run again when a step is retried after a lost lease.
 */
final class StateExecutor {

    /** Called before a long task invocation so the step lease outlives the invocation. */
    @FunctionalInterface
    interface LeaseExtender {
        void extend(Duration extra);
    }

    private final JsonPathEvaluator jsonPath = new JsonPathEvaluator(Json.MAPPER);
    private final PayloadTemplateEvaluator templates =
            new PayloadTemplateEvaluator(jsonPath, new IntrinsicEvaluator(jsonPath));
    private final ChoiceEvaluator choices = new ChoiceEvaluator(jsonPath);
    private static final String WAIT_FOR_TOKEN = ".waitForTaskToken";

    private final TaskInvoker invoker;
    private final EngineConfig config;
    private final TaskTokenRepository tokens;
    private final RetryPolicy retryPolicy;
    private final ExecutorService invocations = Executors.newVirtualThreadPerTaskExecutor();

    StateExecutor(TaskInvoker invoker, EngineConfig config, TaskTokenRepository tokens, RetryPolicy retryPolicy) {
        this.invoker = invoker;
        this.config = config;
        this.tokens = tokens;
        this.retryPolicy = retryPolicy;
    }

    /** Interprets the step's state. */
    Outcome execute(StepContext c, LeaseExtender lease) {
        try {
            return switch (c.state()) {
                case PassState s -> pass(s, c);
                case SucceedState s -> succeed(s, c);
                case FailState s -> fail(s, c);
                case ChoiceState s -> choice(s, c);
                case WaitState s -> wait(s, c);
                case ParallelState s -> parallel(s, c);
                case MapState s -> map(s, c);
                case TaskState s -> task(s, c, lease);
                default -> throw new AslRuntimeException("States.Runtime", "Unsupported state type " + c.state().type());
            };
        } catch (AslRuntimeException e) {
            return onError(c, e.getErrorCode(), e.getCauseMessage());
        } catch (DataAccessException e) {
            throw e; // transient database trouble: leave the step IN_FLIGHT so the reaper retries it
        } catch (RuntimeException e) {
            return onError(c, "States.Runtime", String.valueOf(e.getMessage()));
        }
    }

    /**
     * Decides what a failed state does next: run again after a backoff (Retry), jump to a handler
     * (Catch) or fail. Retry counters live in {@code retry_state} so they survive restarts.
     */
    Outcome onError(StepContext c, String error, String cause) {
        AslState state = c.state();
        boolean isTask = state instanceof TaskState;
        List<RetryRule> retries = retryRules(state);
        for (int i = 0; i < retries.size(); i++) {
            RetryRule rule = retries.get(i);
            if (!retryPolicy.matchesError(rule.errorEquals(), error, isTask)) {
                continue;
            }
            ObjectNode rs = c.retryState().deepCopy();
            ArrayNode used = rs.withArray("attempts");
            while (used.size() <= i) {
                used.add(0);
            }
            int made = used.get(i).asInt();
            if (made >= rule.maxAttempts()) {
                break;
            }
            used.set(i, used.numberNode(made + 1));
            rs.put("retryCount", rs.path("retryCount").asInt(0) + 1);
            long delay = retryPolicy.computeDelaySeconds(rule, made + 1);
            return new Outcome.Defer(Instant.now().plusSeconds(delay), rs, new Outcome.ErrorInfo(error, cause));
        }
        for (CatchRule rule : catchRules(state)) {
            if (retryPolicy.matchesError(rule.errorEquals(), error, isTask)) {
                ObjectNode payload = Json.MAPPER.createObjectNode();
                payload.put("Error", error);
                payload.put("Cause", cause);
                JsonNode merged = jsonPath.applyResultPath(rule.resultPath(), c.input(), payload);
                return new Outcome.Next(rule.next(), merged, new Outcome.ErrorInfo(error, cause));
            }
        }
        return new Outcome.Fail(error, cause);
    }

    private static List<RetryRule> retryRules(AslState s) {
        return switch (s) {
            case TaskState t -> t.retry();
            case ParallelState p -> p.retry();
            case MapState m -> m.retry();
            default -> List.of();
        };
    }

    private static List<CatchRule> catchRules(AslState s) {
        return switch (s) {
            case TaskState t -> t.catchRules();
            case ParallelState p -> p.catchRules();
            case MapState m -> m.catchRules();
            default -> List.of();
        };
    }

    /** Parallel: every branch gets the effective input and starts at its own StartAt. */
    private Outcome parallel(ParallelState s, StepContext c) {
        AslContext ctx = c.aslContext();
        JsonNode in = jsonPath.applyInputPath(s.inputPath(), c.input(), ctx);
        JsonNode effective = s.parameters() != null ? templates.evaluate(s.parameters(), in, ctx) : in;
        List<Outcome.BranchSpec> branches = new ArrayList<>();
        for (int i = 0; i < s.branches().size(); i++) {
            ObjectNode branchCtx = childContext(c, i);
            branches.add(new Outcome.BranchSpec(i, s.branches().get(i).startAt(), effective.deepCopy(), branchCtx));
        }
        return new Outcome.Fork(branches, 0, s.end() ? null : s.next());
    }

    /** Inline Map: one branch per item of ItemsPath, started at the iterator's StartAt. */
    private Outcome map(MapState s, StepContext c) {
        AslContext ctx = c.aslContext();
        JsonNode in = jsonPath.applyInputPath(s.inputPath(), c.input(), ctx);
        String itemsPath = s.itemsPath() == null ? "$" : s.itemsPath();
        JsonNode items = jsonPath.evaluate(itemsPath, in, ctx);
        if (!items.isArray()) {
            throw new AslRuntimeException("States.Runtime", "Map ItemsPath '" + itemsPath + "' must resolve to a JSON array");
        }
        JsonNode template = s.itemSelector() != null ? s.itemSelector() : s.parameters();
        List<Outcome.BranchSpec> branches = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            JsonNode item = items.get(i);
            JsonNode input = template != null
                    ? templates.evaluate(template, in, ctx.withMapItem(i, item))
                    : item.deepCopy();
            ObjectNode branchCtx = childContext(c, i);
            ObjectNode mapItem = branchCtx.putObject("mapItem");
            mapItem.put("index", i);
            mapItem.set("value", item.deepCopy());
            branches.add(new Outcome.BranchSpec(i, s.iterator().startAt(), input, branchCtx));
        }
        int max = s.maxConcurrency() == null ? 0 : s.maxConcurrency();
        return new Outcome.Fork(branches, max, s.end() ? null : s.next());
    }

    /** Context stored with a branch's step jobs: the parent's context plus one more path entry. */
    private static ObjectNode childContext(StepContext c, int branchIndex) {
        ObjectNode ctx = c.contextJson().deepCopy();
        ObjectNode entry = ctx.withArray("path").addObject();
        entry.put("state", c.stateName());
        entry.put("branch", branchIndex);
        return ctx;
    }

    /**
     * Called by the last branch to finish: turns the ordered branch results into the state's output
     * with ResultSelector, ResultPath and OutputPath.
     */
    Outcome finishFork(StepContext c, ArrayNode results) {
        try {
            AslContext ctx = c.aslContext();
            JsonNode selector;
            PathSpec resultPath;
            PathSpec outputPath;
            boolean end;
            String next;
            switch (c.state()) {
                case ParallelState p -> {
                    selector = p.resultSelector();
                    resultPath = p.resultPath();
                    outputPath = p.outputPath();
                    end = p.end();
                    next = p.next();
                }
                case MapState m -> {
                    selector = m.resultSelector();
                    resultPath = m.resultPath();
                    outputPath = m.outputPath();
                    end = m.end();
                    next = m.next();
                }
                default -> throw new IllegalStateException("Not a fork state: " + c.state().name());
            }
            JsonNode selected = selector != null ? templates.evaluate(selector, results, ctx) : results;
            JsonNode post = jsonPath.applyResultPath(resultPath, c.input(), selected);
            return advance(end, next, jsonPath.applyOutputPath(outputPath, post, ctx));
        } catch (AslRuntimeException e) {
            return onError(c, e.getErrorCode(), e.getCauseMessage());
        }
    }

    /**
     * Durable Wait: the first visit parks the step until the wake-up time (no thread sleeps), the
     * visit after that completes the state.
     */
    private Outcome wait(WaitState s, StepContext c) {
        JsonNode in = jsonPath.applyInputPath(s.inputPath(), c.input(), c.aslContext());
        if (!c.retryState().path("waited").asBoolean(false)) {
            Instant wakeUp = wakeUpTime(s, in, c.aslContext());
            if (wakeUp.isAfter(Instant.now())) {
                ObjectNode rs = c.retryState().deepCopy();
                rs.put("waited", true);
                return new Outcome.Defer(wakeUp, rs, null);
            }
        }
        return advance(s.end(), s.next(), jsonPath.applyOutputPath(s.outputPath(), in, c.aslContext()));
    }

    private Instant wakeUpTime(WaitState s, JsonNode in, AslContext ctx) {
        if (s.seconds() != null) {
            return Instant.now().plusSeconds(s.seconds());
        }
        if (s.secondsPath() != null) {
            JsonNode n = jsonPath.evaluate(s.secondsPath(), in, ctx);
            if (!n.isIntegralNumber() || n.asLong() < 0) {
                throw new AslRuntimeException("States.Runtime", "Wait SecondsPath must resolve to a non-negative integer");
            }
            return Instant.now().plusSeconds(n.asLong());
        }
        String ts = s.timestamp();
        if (ts == null) {
            JsonNode n = jsonPath.evaluate(s.timestampPath(), in, ctx);
            if (!n.isTextual()) {
                throw new AslRuntimeException("States.Runtime", "Wait TimestampPath must resolve to a timestamp string");
            }
            ts = n.asText();
        }
        try {
            return OffsetDateTime.parse(ts).toInstant();
        } catch (DateTimeParseException e) {
            throw new AslRuntimeException("States.Runtime", "Invalid Wait timestamp: " + ts);
        }
    }

    private Outcome pass(PassState s, StepContext c) {
        JsonNode in = jsonPath.applyInputPath(s.inputPath(), c.input(), c.aslContext());
        if (s.parameters() != null) {
            in = templates.evaluate(s.parameters(), in, c.aslContext());
        }
        JsonNode result = s.result() != null ? s.result().deepCopy() : in;
        JsonNode post = jsonPath.applyResultPath(s.resultPath(), c.input(), result);
        JsonNode out = jsonPath.applyOutputPath(s.outputPath(), post, c.aslContext());
        return advance(s.end(), s.next(), out);
    }

    private Outcome succeed(SucceedState s, StepContext c) {
        JsonNode in = jsonPath.applyInputPath(s.inputPath(), c.input(), c.aslContext());
        return new Outcome.End(jsonPath.applyOutputPath(s.outputPath(), in, c.aslContext()));
    }

    private Outcome fail(FailState s, StepContext c) {
        return new Outcome.Fail(
                resolveText(s.error(), s.errorPath(), c, "ErrorPath"),
                resolveText(s.cause(), s.causePath(), c, "CausePath"));
    }

    private String resolveText(String literal, String path, StepContext c, String what) {
        if (path == null) {
            return literal;
        }
        JsonNode node = jsonPath.evaluate(path, c.input(), c.aslContext());
        if (!node.isTextual()) {
            throw new AslRuntimeException("States.Runtime", "Fail " + what + " must resolve to a string");
        }
        return node.asText();
    }

    private Outcome choice(ChoiceState s, StepContext c) {
        JsonNode in = jsonPath.applyInputPath(s.inputPath(), c.input(), c.aslContext());
        String next = null;
        for (ChoiceRule rule : s.choices()) {
            if (choices.matches(rule, in, c.aslContext())) {
                next = rule.next();
                break;
            }
        }
        if (next == null) {
            next = s.defaultNext();
        }
        if (next == null) {
            throw new AslRuntimeException(
                    "States.NoChoiceMatched", "No choice rule matched in Choice state '" + s.name() + "'");
        }
        return new Outcome.Next(next, jsonPath.applyOutputPath(s.outputPath(), in, c.aslContext()), null);
    }

    private Outcome task(TaskState s, StepContext c, LeaseExtender lease) {
        boolean waitForToken = s.resource().endsWith(WAIT_FOR_TOKEN);
        String token = waitForToken ? UUID.randomUUID().toString() : null;
        AslContext ctx = c.aslContext().withTaskToken(token);
        JsonNode in = jsonPath.applyInputPath(s.inputPath(), c.input(), ctx);
        Duration timeout = taskTimeout(s, in, ctx);
        JsonNode effective = s.parameters() != null ? templates.evaluate(s.parameters(), in, ctx) : in;
        lease.extend(timeout);
        if (waitForToken) {
            tokens.register(token, c.jobId(), c.executionArn(), timeout, heartbeatInterval(s, in, ctx));
        }
        String resource = waitForToken
                ? s.resource().substring(0, s.resource().length() - WAIT_FOR_TOKEN.length())
                : s.resource();
        InvocationResult result = invoke(new InvocationRequest(
                c.executionArn(), s.name(), resource, Json.write(effective), token, timeout), timeout);
        return switch (result) {
            case InvocationResult.Success ok -> finishTask(c, token, parseResult(ok.outputJson()));
            case InvocationResult.Failure f -> throw new AslRuntimeException(f.error(), f.cause());
            case InvocationResult.WaitingForToken w -> {
                if (token == null) {
                    throw new AslRuntimeException("States.Runtime", "Invoker waited for a token that was never issued");
                }
                yield new Outcome.AwaitToken(token);
            }
        };
    }

    /**
     * Applies ResultSelector, ResultPath and OutputPath to a task result and advances. Also used to
     * resume a task that was waiting for a token.
     */
    Outcome finishTask(StepContext c, String token, JsonNode result) {
        try {
            TaskState s = (TaskState) c.state();
            AslContext ctx = c.aslContext().withTaskToken(token);
            JsonNode selected = s.resultSelector() != null ? templates.evaluate(s.resultSelector(), result, ctx) : result;
            JsonNode post = jsonPath.applyResultPath(s.resultPath(), c.input(), selected);
            return advance(s.end(), s.next(), jsonPath.applyOutputPath(s.outputPath(), post, ctx));
        } catch (AslRuntimeException e) {
            return onError(c, e.getErrorCode(), e.getCauseMessage());
        }
    }

    /** The state's HeartbeatSeconds (or HeartbeatSecondsPath) as a duration, or null when it has none. */
    Duration heartbeatInterval(TaskState s, JsonNode in, AslContext ctx) {
        if (s.heartbeatSeconds() != null) {
            return Duration.ofSeconds(s.heartbeatSeconds());
        }
        if (s.heartbeatSecondsPath() != null) {
            JsonNode n = jsonPath.evaluate(s.heartbeatSecondsPath(), in, ctx);
            if (!n.isIntegralNumber() || n.asLong() <= 0) {
                throw new AslRuntimeException("States.Runtime", "HeartbeatSecondsPath must resolve to a positive integer");
            }
            return Duration.ofSeconds(n.asLong());
        }
        return null;
    }

    /** Heartbeat interval of a step's task state evaluated against its own input, or null. */
    Duration heartbeatInterval(StepContext c) {
        if (!(c.state() instanceof TaskState s)) {
            return null;
        }
        AslContext ctx = c.aslContext();
        return heartbeatInterval(s, jsonPath.applyInputPath(s.inputPath(), c.input(), ctx), ctx);
    }

    private Duration taskTimeout(TaskState s, JsonNode in, AslContext ctx) {
        if (s.timeoutSeconds() != null) {
            return Duration.ofSeconds(s.timeoutSeconds());
        }
        if (s.timeoutSecondsPath() != null) {
            JsonNode n = jsonPath.evaluate(s.timeoutSecondsPath(), in, ctx);
            if (!n.isIntegralNumber() || n.asLong() <= 0) {
                throw new AslRuntimeException("States.Runtime", "TimeoutSecondsPath must resolve to a positive integer");
            }
            return Duration.ofSeconds(n.asLong());
        }
        return config.defaultTaskTimeout();
    }

    /** Runs the invoker on its own virtual thread so {@code TimeoutSeconds} can cut it off. */
    private InvocationResult invoke(InvocationRequest request, Duration timeout) {
        Future<InvocationResult> f = invocations.submit(() -> invoker.invoke(request));
        try {
            return f.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            throw new AslRuntimeException("States.Timeout", "Task '" + request.stateName() + "' timed out after " + timeout.toSeconds() + "s");
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            throw new AslRuntimeException("States.TaskFailed", "Interrupted while invoking task");
        } catch (ExecutionException e) {
            throw new AslRuntimeException("States.TaskFailed", String.valueOf(e.getCause()), e.getCause());
        }
    }

    static JsonNode parseResult(String outputJson) {
        if (outputJson == null) {
            return Json.MAPPER.nullNode();
        }
        try {
            return Json.parse(outputJson);
        } catch (IllegalArgumentException e) {
            return TextNode.valueOf(outputJson);
        }
    }

    private static Outcome advance(boolean end, String next, JsonNode output) {
        return end ? new Outcome.End(output) : new Outcome.Next(next, output, null);
    }
}
