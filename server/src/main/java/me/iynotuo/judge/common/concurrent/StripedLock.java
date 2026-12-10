package me.iynotuo.judge.common.concurrent;

import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A fixed set of locks selected by key hash, used to serialize short critical sections for the same
 * key without keeping an unbounded key-to-lock map.
 *
 * <p>Different keys may share a stripe; that only causes harmless extra contention, never
 * incorrectness. The lock is local to one JVM, so callers that need correctness across multiple
 * instances must use a database- or coordinator-backed mechanism instead.</p>
 */
public final class StripedLock {

    private final ReentrantLock[] locks;

    public StripedLock(int stripes) {
        if (stripes <= 0) {
            throw new IllegalArgumentException("stripes must be positive");
        }
        this.locks = new ReentrantLock[stripes];
        for (int i = 0; i < stripes; i++) {
            this.locks[i] = new ReentrantLock();
        }
    }

    /**
     * Returns the lock responsible for the given key. Callers must normalize the key first and
     * bracket the critical section with {@code lock()} / {@code unlock()} in a {@code finally}
     * block.
     */
    public ReentrantLock lockFor(String key) {
        Objects.requireNonNull(key, "key");
        return locks[Math.floorMod(key.hashCode(), locks.length)];
    }
}
