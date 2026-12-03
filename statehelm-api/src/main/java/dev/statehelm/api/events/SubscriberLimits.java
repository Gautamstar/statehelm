package dev.statehelm.api.events;

import dev.statehelm.core.error.AwsStepFunctionsException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Tracks live SSE subscribers per execution ARN and globally, rejecting new ones past the caps with HTTP 429. */
public final class SubscriberLimits {

    /** A reserved subscriber slot. Releasing is idempotent. */
    public final class Lease {
        private final String arn;
        private final AtomicBoolean released = new AtomicBoolean();

        private Lease(String arn) {
            this.arn = arn;
        }

        /** Frees the per-ARN and global slot. Safe to call from several callbacks. */
        public void release() {
            if (released.compareAndSet(false, true)) {
                SubscriberLimits.this.release(arn);
            }
        }
    }

    private final int maxPerArn;
    private final int maxGlobal;
    private final ConcurrentHashMap<String, Integer> perArn = new ConcurrentHashMap<>();
    private final AtomicInteger total = new AtomicInteger();

    public SubscriberLimits(int maxPerArn, int maxGlobal) {
        if (maxPerArn <= 0) {
            throw new IllegalArgumentException("maxSubscribersPerArn must be > 0");
        }
        if (maxGlobal <= 0) {
            throw new IllegalArgumentException("maxGlobalSubscribers must be > 0");
        }
        this.maxPerArn = maxPerArn;
        this.maxGlobal = maxGlobal;
    }

    /** Reserves a slot for {@code arn} or throws a 429 {@code TooManyRequestsException}. */
    public Lease acquire(String arn) {
        perArn.compute(arn, (key, count) -> {
            int current = count == null ? 0 : count;
            if (current >= maxPerArn) {
                throw tooMany("Maximum SSE subscribers per execution (" + maxPerArn + ") exceeded");
            }
            reserveGlobalSlot();
            return current + 1;
        });
        return new Lease(arn);
    }

    /** Number of open event streams for the execution. */
    public int activeFor(String arn) {
        return perArn.getOrDefault(arn, 0);
    }

    /** Number of open event streams across all executions. */
    public int total() {
        return total.get();
    }

    private void release(String arn) {
        perArn.computeIfPresent(arn, (key, count) -> {
            total.decrementAndGet();
            return count <= 1 ? null : count - 1;
        });
    }

    private void reserveGlobalSlot() {
        while (true) {
            int current = total.get();
            if (current >= maxGlobal) {
                throw tooMany("Maximum global SSE subscribers (" + maxGlobal + ") exceeded");
            }
            if (total.compareAndSet(current, current + 1)) {
                return;
            }
        }
    }

    private static AwsStepFunctionsException tooMany(String message) {
        return new AwsStepFunctionsException("TooManyRequestsException", 429, message);
    }
}
