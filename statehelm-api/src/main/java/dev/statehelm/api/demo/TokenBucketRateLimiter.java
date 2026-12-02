package dev.statehelm.api.demo;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/** Per-key token buckets: capacity equals the per-minute budget and refills continuously. */
public final class TokenBucketRateLimiter {

    private static final int MAX_KEYS = 10_000;
    private static final long NANOS_PER_MINUTE = 60_000_000_000L;

    private final int perMinute;
    private final LongSupplier nanoClock;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public TokenBucketRateLimiter(int perMinute) {
        this(perMinute, System::nanoTime);
    }

    TokenBucketRateLimiter(int perMinute, LongSupplier nanoClock) {
        this.perMinute = Math.max(1, perMinute);
        this.nanoClock = nanoClock;
    }

    /** Takes one token for the key, returning {@code false} when the bucket is empty. */
    public boolean tryAcquire(String key) {
        long now = nanoClock.getAsLong();
        if (buckets.size() > MAX_KEYS) {
            evictIdle(now);
        }
        Bucket bucket = buckets.computeIfAbsent(key, k -> new Bucket(perMinute, now));
        synchronized (bucket) {
            double refill = (now - bucket.lastNanos) / (double) NANOS_PER_MINUTE * perMinute;
            bucket.tokens = Math.min(perMinute, bucket.tokens + Math.max(0, refill));
            bucket.lastNanos = now;
            if (bucket.tokens < 1.0) {
                return false;
            }
            bucket.tokens -= 1.0;
            return true;
        }
    }

    /** Drops buckets that have been idle long enough to be full again. */
    private void evictIdle(long now) {
        buckets.entrySet().removeIf(e -> now - e.getValue().lastNanos > NANOS_PER_MINUTE);
    }

    private static final class Bucket {
        double tokens;
        long lastNanos;

        Bucket(double tokens, long lastNanos) {
            this.tokens = tokens;
            this.lastNanos = lastNanos;
        }
    }
}
