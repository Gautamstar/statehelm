package dev.statehelm.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import dev.statehelm.asl.ChoiceEvaluator;
import dev.statehelm.asl.IntrinsicEvaluator;
import dev.statehelm.asl.JsonPathEvaluator;
import dev.statehelm.asl.PayloadTemplateEvaluator;
import dev.statehelm.core.asl.AslContext;
import dev.statehelm.core.asl.ChoiceRule;
import dev.statehelm.core.asl.ChoiceState;
import dev.statehelm.core.asl.FailState;
import dev.statehelm.core.asl.PassState;
import dev.statehelm.core.asl.SucceedState;
import dev.statehelm.core.asl.TaskState;
import dev.statehelm.core.error.AslRuntimeException;
import dev.statehelm.targets.InvocationRequest;
import dev.statehelm.targets.InvocationResult;
import dev.statehelm.targets.TaskInvoker;
import java.time.Duration;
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
    private final TaskInvoker invoker;
    private final EngineConfig config;
    private final ExecutorService invocations = Executors.newVirtualThreadPerTaskExecutor();

    StateExecutor(TaskInvoker invoker, EngineConfig config) {
        this.invoker = invoker;
        this.config = config;
    }

    /** Interprets the step's state. */
    Outcome execute(StepContext c, LeaseExtender lease) {
        try {
            return switch (c.state()) {
                case PassState s -> pass(s, c);
                case SucceedState s -> succeed(s, c);
                case FailState s -> fail(s, c);
                case ChoiceState s -> choice(s, c);
                case TaskState s -> task(s, c, lease);
                default -> throw new AslRuntimeException("States.Runtime", "Unsupported state type " + c.state().type());
            };
        } catch (AslRuntimeException e) {
            return onError(c, e.getErrorCode(), e.getCauseMessage());
        }
    }

    /** Applies retry and catch rules for a failed state; stage 1 only fails the state. */
    Outcome onError(StepContext c, String error, String cause) {
        return new Outcome.Fail(error, cause);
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
        AslContext ctx = c.aslContext();
        JsonNode in = jsonPath.applyInputPath(s.inputPath(), c.input(), ctx);
        Duration timeout = taskTimeout(s, in, ctx);
        JsonNode effective = s.parameters() != null ? templates.evaluate(s.parameters(), in, ctx) : in;
        lease.extend(timeout);
        InvocationResult result = invoke(new InvocationRequest(
                c.executionArn(), s.name(), s.resource(), Json.write(effective), null, timeout), timeout);
        return switch (result) {
            case InvocationResult.Success ok -> finishTask(s, c, parseResult(ok.outputJson()));
            case InvocationResult.Failure f -> throw new AslRuntimeException(f.error(), f.cause());
            case InvocationResult.WaitingForToken w ->
                throw new AslRuntimeException("States.Runtime", "Task tokens are not supported yet");
        };
    }

    /** Applies ResultSelector, ResultPath and OutputPath to a task result and advances. */
    Outcome finishTask(TaskState s, StepContext c, JsonNode result) {
        AslContext ctx = c.aslContext();
        JsonNode selected = s.resultSelector() != null ? templates.evaluate(s.resultSelector(), result, ctx) : result;
        JsonNode post = jsonPath.applyResultPath(s.resultPath(), c.input(), selected);
        return advance(s.end(), s.next(), jsonPath.applyOutputPath(s.outputPath(), post, ctx));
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

    private static JsonNode parseResult(String outputJson) {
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
