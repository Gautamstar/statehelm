package dev.statehelm.api.demo;

import com.fasterxml.jackson.databind.JsonNode;
import dev.statehelm.core.api.SfnAction;
import dev.statehelm.core.api.SfnRpcHandler;
import dev.statehelm.core.error.AwsStepFunctionsException;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * Decorates the RPC handler in demo mode: rate limits, size and shape caps, running-execution
 * caps, and protection of the seeded machines. Everything not listed passes straight through.
 */
public final class DemoRpcGuard implements SfnRpcHandler {

    private final SfnRpcHandler delegate;
    private final DemoProperties props;
    private final DemoDefinitionGuard definitions;
    private final DemoRunningCounter running;
    private final TokenBucketRateLimiter startLimiter;
    private final TokenBucketRateLimiter createLimiter;
    private final ReentrantLock startLock = new ReentrantLock();

    public DemoRpcGuard(SfnRpcHandler delegate, DemoProperties props, DemoDefinitionGuard definitions,
                        DemoRunningCounter running) {
        this.delegate = delegate;
        this.props = props;
        this.definitions = definitions;
        this.running = running;
        this.startLimiter = new TokenBucketRateLimiter(props.startsPerMinute());
        this.createLimiter = new TokenBucketRateLimiter(props.createsPerMinute());
    }

    @Override
    public JsonNode handle(SfnAction action, JsonNode body) {
        return switch (action) {
            case CREATE_STATE_MACHINE -> create(action, body);
            case UPDATE_STATE_MACHINE -> update(action, body);
            case DELETE_STATE_MACHINE -> delete(action, body);
            case TAG_RESOURCE, UNTAG_RESOURCE -> tagChange(action, body);
            case START_EXECUTION, START_SYNC_EXECUTION -> start(action, body);
            default -> delegate.handle(action, body);
        };
    }

    private JsonNode create(SfnAction action, JsonNode body) {
        throttleUnless(createLimiter.tryAcquire(client()), "CreateStateMachine");
        checkDefinitionField(body);
        return delegate.handle(action, body);
    }

    private JsonNode update(SfnAction action, JsonNode body) {
        rejectSeeded(body);
        checkDefinitionField(body);
        return delegate.handle(action, body);
    }

    private JsonNode delete(SfnAction action, JsonNode body) {
        rejectSeeded(body);
        return delegate.handle(action, body);
    }

    private JsonNode tagChange(SfnAction action, JsonNode body) {
        if (DemoSeeds.isSeededArn(body.path("resourceArn").asText(null))) {
            throw seededDenied();
        }
        return delegate.handle(action, body);
    }

    private static AwsStepFunctionsException seededDenied() {
        return new AwsStepFunctionsException("AccessDeniedException", 400,
                "The seeded demo state machines cannot be updated or deleted in demo mode");
    }

    private void rejectSeeded(JsonNode body) {
        if (DemoSeeds.isSeededArn(body.path("stateMachineArn").asText(null))) {
            throw seededDenied();
        }
    }

    private void checkDefinitionField(JsonNode body) {
        JsonNode definition = body.get("definition");
        if (definition != null && definition.isTextual()) {
            definitions.checkDefinition(definition.asText());
        }
    }

    private JsonNode start(SfnAction action, JsonNode body) {
        String client = client();
        throttleUnless(startLimiter.tryAcquire(client), "StartExecution");
        JsonNode input = body.get("input");
        if (input != null && input.isTextual()) {
            definitions.checkInput(input.asText());
        }
        startLock.lock();
        try {
            throttleUnless(running.runningTotal() < props.maxRunningTotal(), "running executions (global)");
            throttleUnless(running.runningFor(client) < props.maxRunningPerClient(), "running executions (per client)");
            JsonNode out = delegate.handle(action, body);
            if (out != null && out.hasNonNull("executionArn")) {
                running.record(out.get("executionArn").asText(), client);
            }
            return out;
        } finally {
            startLock.unlock();
        }
    }

    private static void throttleUnless(boolean allowed, String what) {
        if (!allowed) {
            throw new AwsStepFunctionsException("ThrottlingException", 400,
                    "Demo mode limit reached for " + what + "; slow down and try again shortly");
        }
    }

    private static String client() {
        RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
        Object c = attrs == null ? null : attrs.getAttribute(DemoClientResolver.CLIENT_ATTRIBUTE,
                RequestAttributes.SCOPE_REQUEST);
        return c == null ? "unknown" : c.toString();
    }
}
