package dev.statehelm.api;

import dev.statehelm.api.events.ExecutionEventStream;
import dev.statehelm.api.events.SubscriberLimits;
import dev.statehelm.api.store.ExecutionStore;
import dev.statehelm.core.error.AwsStepFunctionsException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Server-Sent Events endpoint streaming an execution's history for the Statehelm Studio UI. The stream is read from
 * Postgres ({@code execution_events}), so it replays from any cursor and works with any app replica.
 */
@RestController
public class ExecutionEventsSseController {

    public static final long DEFAULT_SSE_TIMEOUT_MILLIS = 300_000L;
    public static final int DEFAULT_MAX_SUBSCRIBERS_PER_ARN = 16;
    public static final int DEFAULT_MAX_GLOBAL_SUBSCRIBERS = 512;
    public static final long DEFAULT_POLL_MILLIS = 250L;
    public static final long DEFAULT_HEARTBEAT_MILLIS = 5_000L;

    private static final int MAX_EXECUTION_ARN_LENGTH = 256;
    private static final Pattern EXECUTION_ARN_PATTERN = Pattern.compile(
            "^arn:aws:states:[a-z0-9-]+:\\d{12}:execution:[A-Za-z0-9._-]+:[A-Za-z0-9._-]+$"
    );

    private final ObjectProvider<ExecutionStore> store;
    private final SubscriberLimits limits;
    private final long timeoutMillis;
    private final long pollMillis;
    private final long heartbeatMillis;
    private final Set<ExecutionEventStream> streams = ConcurrentHashMap.newKeySet();
    private volatile boolean shuttingDown;

    public ExecutionEventsSseController(
            ObjectProvider<ExecutionStore> store,
            @Value("${statehelm.sse.max-subscribers-per-arn:" + DEFAULT_MAX_SUBSCRIBERS_PER_ARN + "}")
            int maxSubscribersPerArn,
            @Value("${statehelm.sse.max-global-subscribers:" + DEFAULT_MAX_GLOBAL_SUBSCRIBERS + "}")
            int maxGlobalSubscribers,
            @Value("${statehelm.sse.timeout-millis:" + DEFAULT_SSE_TIMEOUT_MILLIS + "}") long timeoutMillis,
            @Value("${statehelm.sse.poll-millis:" + DEFAULT_POLL_MILLIS + "}") long pollMillis,
            @Value("${statehelm.sse.heartbeat-millis:" + DEFAULT_HEARTBEAT_MILLIS + "}") long heartbeatMillis
    ) {
        this.store = store;
        this.limits = new SubscriberLimits(maxSubscribersPerArn, maxGlobalSubscribers);
        this.timeoutMillis = timeoutMillis;
        this.pollMillis = pollMillis;
        this.heartbeatMillis = heartbeatMillis;
    }

    /**
     * Replays the execution's events after the cursor ({@code Last-Event-ID} header, else {@code ?after=}), then
     * streams new ones until the execution ends.
     */
    @GetMapping(path = "/api/executions/{arn}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamExecutionEvents(
            @PathVariable("arn") String arn,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            @RequestParam(value = "after", required = false) String after) {
        validateExecutionArn(arn);
        ExecutionStore executions = store.getIfAvailable();
        if (executions == null) {
            throw new AwsStepFunctionsException("ServiceUnavailable", 503, "Execution store is not configured");
        }
        if (!executions.executionExists(arn)) {
            throw new AwsStepFunctionsException("ExecutionDoesNotExist", 404,
                    "Execution Does Not Exist: '" + arn + "'");
        }
        SubscriberLimits.Lease lease = limits.acquire(arn);
        try {
            SseEmitter emitter = new SseEmitter(timeoutMillis);
            ExecutionEventStream stream = new ExecutionEventStream(executions, arn, parseCursor(lastEventId, after),
                    emitter, lease, pollMillis, heartbeatMillis, streams::remove);
            streams.add(stream);
            stream.start();
            if (shuttingDown) {
                stream.disconnect();
            }
            return emitter;
        } catch (RuntimeException ex) {
            lease.release();
            throw ex;
        }
    }

    /**
     * Ends every open stream when the application starts to shut down. A stream can stay open for
     * minutes and would otherwise hold up the graceful HTTP shutdown until its time limit. Clients
     * reconnect with {@code Last-Event-ID} and resume on another replica.
     */
    @EventListener(ContextClosedEvent.class)
    public void disconnectStreams() {
        shuttingDown = true;
        streams.forEach(ExecutionEventStream::disconnect);
    }

    /** Returns the current number of active SSE subscribers for {@code executionArn}. */
    public int activeSubscriberCount(String executionArn) {
        return limits.activeFor(executionArn);
    }

    /** Returns the total number of active SSE subscribers across all executions. */
    public int totalActiveSubscribers() {
        return limits.total();
    }

    static void validateExecutionArn(String arn) {
        if (arn == null
                || arn.isBlank()
                || arn.length() > MAX_EXECUTION_ARN_LENGTH
                || !EXECUTION_ARN_PATTERN.matcher(arn).matches()) {
            throw AwsStepFunctionsException.invalidArn("Invalid execution ARN: " + arn);
        }
    }

    /** The Last-Event-ID header wins over {@code ?after=}; anything unparseable or negative means "from the start". */
    static int parseCursor(String lastEventId, String after) {
        String raw = lastEventId != null && !lastEventId.isBlank() ? lastEventId : after;
        if (raw == null) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }
}
