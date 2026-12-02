package dev.statehelm.api;

import dev.statehelm.core.error.AwsStepFunctionsException;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Server-Sent Events (SSE) endpoint streaming live execution transition updates for the Statehelm Studio UI.
 */
@RestController
public class ExecutionEventsSseController {

    public static final long DEFAULT_SSE_TIMEOUT_MILLIS = 300_000L;

    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> subscribersByArn =
            new ConcurrentHashMap<>();

    /**
     * Subscribes a client to live execution events for the given execution ARN.
     */
    @GetMapping(path = "/api/executions/{arn}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamExecutionEvents(@PathVariable("arn") String arn) {
        if (arn == null || arn.isBlank()) {
            throw AwsStepFunctionsException.invalidArn("Execution ARN must not be blank");
        }

        SseEmitter emitter = new SseEmitter(DEFAULT_SSE_TIMEOUT_MILLIS);
        registerSubscriber(arn, emitter);

        try {
            emitter.send(SseEmitter.event()
                    .name("connected")
                    .data(Map.of("executionArn", arn, "status", "CONNECTED"), MediaType.APPLICATION_JSON));
        } catch (IOException ex) {
            removeSubscriber(arn, emitter);
            emitter.completeWithError(ex);
        }

        return emitter;
    }

    /**
     * Broadcasts an execution event to all active SSE subscribers for {@code executionArn}.
     */
    public void publishEvent(String executionArn, String eventName, Object payload) {
        List<SseEmitter> subscribers = subscribersByArn.get(executionArn);
        if (subscribers == null || subscribers.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : subscribers) {
            try {
                emitter.send(SseEmitter.event()
                        .name(eventName)
                        .data(payload, MediaType.APPLICATION_JSON));
            } catch (IOException ex) {
                removeSubscriber(executionArn, emitter);
                emitter.completeWithError(ex);
            }
        }
    }

    /**
     * Returns the current number of active SSE subscribers for {@code executionArn}.
     */
    public int activeSubscriberCount(String executionArn) {
        List<SseEmitter> list = subscribersByArn.get(executionArn);
        return list == null ? 0 : list.size();
    }

    private void registerSubscriber(String arn, SseEmitter emitter) {
        subscribersByArn.computeIfAbsent(arn, ignored -> new CopyOnWriteArrayList<>()).add(emitter);
        emitter.onCompletion(() -> removeSubscriber(arn, emitter));
        emitter.onTimeout(() -> {
            removeSubscriber(arn, emitter);
            emitter.complete();
        });
        emitter.onError(ignored -> removeSubscriber(arn, emitter));
    }

    private void removeSubscriber(String arn, SseEmitter emitter) {
        subscribersByArn.computeIfPresent(arn, (key, list) -> {
            list.remove(emitter);
            return list.isEmpty() ? null : list;
        });
    }
}
