package me.iynotuo.judge.common.concurrent;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * In-memory minimum-interval limiter keyed by a caller-supplied key.
 *
 * <p>The check and timestamp update for one key are atomic through
 * {@link ConcurrentHashMap#compute(Object, java.util.function.BiFunction)}. A rejected call never
 * refreshes the previous timestamp. State is local to one JVM and is lost on restart; callers that
 * need a guarantee across multiple instances must use a shared store instead.</p>
 */
public final class IntervalRateLimiter<K> {

    private final ConcurrentHashMap<K, Long> lastAcquiredNanos = new ConcurrentHashMap<>();
    private final LongSupplier nanoTime;

    public IntervalRateLimiter() {
        this(System::nanoTime);
    }

    IntervalRateLimiter(LongSupplier nanoTime) {
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    }

    /**
     * Attempts to acquire a permit for {@code key}.
     *
     * <p>A non-positive interval always succeeds and does not write state.</p>
     *
     * @param key           caller-supplied limiter key, not null
     * @param intervalNanos minimum interval in nanoseconds
     * @return whether the permit was granted, and on rejection how long until the next attempt
     *         may succeed
     */
    public Result tryAcquire(K key, long intervalNanos) {
        Objects.requireNonNull(key, "key");
        if (intervalNanos <= 0) {
            return new Result(true, 0L);
        }
        AtomicReference<Result> outcome = new AtomicReference<>();
        lastAcquiredNanos.compute(key, (ignored, last) -> {
            long now = nanoTime.getAsLong();
            if (last != null) {
                long elapsed = now - last;
                if (elapsed < intervalNanos) {
                    outcome.set(new Result(false, intervalNanos - elapsed));
                    return last;
                }
            }
            outcome.set(new Result(true, 0L));
            return now;
        });
        return outcome.get();
    }

    /**
     * Removes entries whose timestamp is at least {@code retentionNanos} old.
     *
     * <p>Removal uses {@code remove(key, inspectedValue)} so a concurrent update that writes a new
     * timestamp is never removed by the cleanup pass.</p>
     *
     * @param retentionNanos entries at least this old are removed; non-positive is a no-op
     * @return number of entries removed
     */
    public int evictExpired(long retentionNanos) {
        if (retentionNanos <= 0) {
            return 0;
        }
        long now = nanoTime.getAsLong();
        int removed = 0;
        for (Map.Entry<K, Long> entry : lastAcquiredNanos.entrySet()) {
            Long acquiredAt = entry.getValue();
            if (now - acquiredAt >= retentionNanos
                    && lastAcquiredNanos.remove(entry.getKey(), acquiredAt)) {
                removed++;
            }
        }
        return removed;
    }

    /**
     * Outcome of one {@link #tryAcquire(Object, long)} call.
     *
     * @param allowed         whether the caller may proceed
     * @param retryAfterNanos remaining wait time when rejected; zero when allowed
     */
    public record Result(boolean allowed, long retryAfterNanos) {
    }
}
