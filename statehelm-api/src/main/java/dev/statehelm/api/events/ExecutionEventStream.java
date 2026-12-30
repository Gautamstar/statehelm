package dev.statehelm.api.events;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.statehelm.api.store.ExecutionStore;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Pumps one client's SSE stream from Postgres: replays history after a cursor in {@code event_id} order, then polls
 * for new events until the execution is terminal, the client disconnects or the emitter times out. Runs on its own
 * virtual thread, so blocking JDBC and sleeping cost no platform thread.
 */
public final class ExecutionEventStream implements Runnable {

    /** Maximum events read and sent per database round trip (the replay burst cap). */
    public static final int PAGE_SIZE = 500;

    private final ExecutionStore store;
    private final String arn;
    private final SseEmitter emitter;
    private final SubscriberLimits.Lease lease;
    private final long pollMillis;
    private final long heartbeatMillis;
    private final Consumer<ExecutionEventStream> onClose;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile Thread worker;
    private int cursor;

    public ExecutionEventStream(ExecutionStore store, String arn, int afterEventId, SseEmitter emitter,
                                SubscriberLimits.Lease lease, long pollMillis, long heartbeatMillis,
                                Consumer<ExecutionEventStream> onClose) {
        this.store = store;
        this.arn = arn;
        this.cursor = afterEventId;
        this.emitter = emitter;
        this.lease = lease;
        this.pollMillis = pollMillis;
        this.heartbeatMillis = heartbeatMillis;
        this.onClose = onClose;
        emitter.onCompletion(this::close);
        emitter.onError(ignored -> close());
        emitter.onTimeout(() -> {
            close();
            completeQuietly();
        });
    }

    /** Starts the pump on a virtual thread. */
    public void start() {
        worker = Thread.ofVirtual().name("sse-" + arn).start(this);
    }

    /** Ends the stream without an {@code end} event, so the client reconnects and resumes from its cursor. */
    public void disconnect() {
        close();
        completeQuietly();
    }

    /** Stops the pump and frees the subscriber slot. Idempotent. */
    void close() {
        lease.release();
        onClose.accept(this);
        if (closed.compareAndSet(false, true)) {
            Thread t = worker;
            if (t != null && t != Thread.currentThread()) {
                t.interrupt();
            }
        }
    }

    @Override
    public void run() {
        try {
            emitter.send(SseEmitter.event().name("connected")
                    .data("{\"executionArn\":\"" + arn + "\",\"status\":\"CONNECTED\"}"));
            pump();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (IOException | IllegalStateException ex) {
            // Client went away or the emitter already completed.
        } catch (RuntimeException ex) {
            completeWithErrorQuietly(ex);
        } finally {
            close();
        }
    }

    private void pump() throws IOException, InterruptedException {
        long lastWrite = System.nanoTime();
        while (!closed.get()) {
            // Read the outcome first: events are committed before the status flips, so an empty page after a
            // terminal status means everything has been sent.
            Optional<ObjectNode> outcome = store.outcome(arn);
            List<ObjectNode> page = store.eventsAfter(arn, cursor, PAGE_SIZE);
            for (ObjectNode event : page) {
                sendEvent(event);
                lastWrite = System.nanoTime();
            }
            boolean terminal = outcome.isEmpty() || !"RUNNING".equals(outcome.get().path("status").asText());
            if (page.isEmpty() && terminal) {
                outcome.ifPresent(this::sendEndQuietly);
                completeQuietly();
                return;
            }
            if (page.size() == PAGE_SIZE || (terminal && !page.isEmpty())) {
                continue;
            }
            Thread.sleep(pollMillis);
            if (System.nanoTime() - lastWrite >= heartbeatMillis * 1_000_000L) {
                emitter.send(SseEmitter.event().comment("keepalive"));
                lastWrite = System.nanoTime();
            }
        }
    }

    private void sendEvent(ObjectNode event) throws IOException {
        int id = event.get("id").asInt();
        emitter.send(SseEmitter.event().id(String.valueOf(id)).name(event.get("type").asText())
                .data(event.toString()));
        cursor = id;
    }

    private void sendEndQuietly(ObjectNode outcome) {
        try {
            emitter.send(SseEmitter.event().name("end").data(outcome.toString()));
        } catch (IOException | IllegalStateException ex) {
            // Client already gone.
        }
    }

    private void completeQuietly() {
        try {
            emitter.complete();
        } catch (RuntimeException ignored) {
            // Already completed.
        }
    }

    private void completeWithErrorQuietly(Throwable error) {
        try {
            emitter.completeWithError(error);
        } catch (RuntimeException ignored) {
            // Already completed.
        }
    }
}
