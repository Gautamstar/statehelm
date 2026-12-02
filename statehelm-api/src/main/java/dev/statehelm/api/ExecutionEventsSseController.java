package dev.statehelm.api;

import dev.statehelm.core.error.AwsStepFunctionsException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
    public static final int DEFAULT_MAX_SUBSCRIBERS_PER_ARN = 16;
    public static final int DEFAULT_MAX_GLOBAL_SUBSCRIBERS = 512;

    private static final int MAX_EXECUTION_ARN_LENGTH = 256;
    private static final Pattern EXECUTION_ARN_PATTERN = Pattern.compile(
            "^arn:aws:states:[a-z0-9-]+:\\d{12}:execution:[A-Za-z0-9._-]+:[A-Za-z0-9._-]+$"
    );

    private final int maxSubscribersPerArn;
    private final int maxGlobalSubscribers;
    private final ConcurrentHashMap<String, CopyOnWriteArrayList<SseEmitter>> subscribersByArn =
            new ConcurrentHashMap<>();
    private final AtomicInteger totalSubscribers = new AtomicInteger(0);

    public ExecutionEventsSseController() {
        this(DEFAULT_MAX_SUBSCRIBERS_PER_ARN, DEFAULT_MAX_GLOBAL_SUBSCRIBERS);
    }

    @Autowired
    public ExecutionEventsSseController(
            @Value("${statehelm.sse.max-subscribers-per-arn:" + DEFAULT_MAX_SUBSCRIBERS_PER_ARN + "}")
            int maxSubscribersPerArn,
            @Value("${statehelm.sse.max-global-subscribers:" + DEFAULT_MAX_GLOBAL_SUBSCRIBERS + "}")
            int maxGlobalSubscribers
    ) {
        if (maxSubscribersPerArn <= 0) {
            throw new IllegalArgumentException("maxSubscribersPerArn must be > 0");
        }
        if (maxGlobalSubscribers <= 0) {
            throw new IllegalArgumentException("maxGlobalSubscribers must be > 0");
        }
        this.maxSubscribersPerArn = maxSubscribersPerArn;
        this.maxGlobalSubscribers = maxGlobalSubscribers;
    }

    /**
     * Subscribes a client to live execution events for the given execution ARN.
     */
    @GetMapping(path = "/api/executions/{arn}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamExecutionEvents(@PathVariable("arn") String arn) {
        validateExecutionArn(arn);

        SseEmitter emitter = new SseEmitter(DEFAULT_SSE_TIMEOUT_MILLIS);
        registerSubscriber(arn, emitter);

        try {
            emitter.send(SseEmitter.event()
                    .name("connected")
                    .data(Map.of("executionArn", arn, "status", "CONNECTED"), MediaType.APPLICATION_JSON));
        } catch (Exception ex) {
            removeSubscriber(arn, emitter);
            completeQuietlyWithError(emitter, ex);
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
            } catch (Exception ex) {
                removeSubscriber(executionArn, emitter);
                completeQuietlyWithError(emitter, ex);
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

    /**
     * Returns the total number of active SSE subscribers across all executions.
     */
    public int totalActiveSubscribers() {
        return totalSubscribers.get();
    }

    static void validateExecutionArn(String arn) {
        if (arn == null
                || arn.isBlank()
                || arn.length() > MAX_EXECUTION_ARN_LENGTH
                || !EXECUTION_ARN_PATTERN.matcher(arn).matches()) {
            throw AwsStepFunctionsException.invalidArn("Invalid execution ARN: " + arn);
        }
    }

    void registerSubscriber(String arn, SseEmitter emitter) {
        emitter.onCompletion(() -> removeSubscriber(arn, emitter));
        emitter.onTimeout(() -> {
            removeSubscriber(arn, emitter);
            completeQuietly(emitter);
        });
        emitter.onError(ignored -> removeSubscriber(arn, emitter));

        subscribersByArn.compute(arn, (key, existing) -> {
            if (existing != null && existing.size() >= maxSubscribersPerArn) {
                throw new AwsStepFunctionsException(
                        "TooManyRequestsException",
                        429,
                        "Maximum SSE subscribers per execution (" + maxSubscribersPerArn + ") exceeded"
                );
            }
            reserveGlobalSlot();
            CopyOnWriteArrayList<SseEmitter> updated =
                    existing != null ? existing : new CopyOnWriteArrayList<>();
            updated.add(emitter);
            return updated;
        });
    }

    void removeSubscriber(String arn, SseEmitter emitter) {
        subscribersByArn.computeIfPresent(arn, (key, list) -> {
            if (list.remove(emitter)) {
                totalSubscribers.decrementAndGet();
            }
            return list.isEmpty() ? null : list;
        });
    }

    private void reserveGlobalSlot() {
        while (true) {
            int current = totalSubscribers.get();
            if (current >= maxGlobalSubscribers) {
                throw new AwsStepFunctionsException(
                        "TooManyRequestsException",
                        429,
                        "Maximum global SSE subscribers (" + maxGlobalSubscribers + ") exceeded"
                );
            }
            if (totalSubscribers.compareAndSet(current, current + 1)) {
                return;
            }
        }
    }

    private static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // Already completed or disconnected.
        }
    }

    private static void completeQuietlyWithError(SseEmitter emitter, Exception ex) {
        try {
            emitter.completeWithError(ex);
        } catch (Exception ignored) {
            // Already completed or disconnected.
        }
    }
}
