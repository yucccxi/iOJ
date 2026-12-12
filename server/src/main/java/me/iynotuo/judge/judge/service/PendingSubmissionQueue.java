package me.iynotuo.judge.judge.service;

import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * In-memory queue of submission ids that may still be claimed.
 *
 * <p>This queue is the only candidate source for {@link JudgeTaskService#claim}: the claim path
 * does not scan the database for PENDING rows. The database remains the durable authority, and
 * every id taken from the queue is validated with the conditional {@code markClaimed} update.</p>
 *
 * <p>{@link ConcurrentSkipListSet} provides thread safety, deduplication and id ordering, so
 * {@link #pollFirst()} preserves the previous {@code ORDER BY id} dispatch order. The queue may
 * contain stale ids (for example after a rolled-back submission); claims discard them when the
 * database update affects zero rows.</p>
 */
@Component
public class PendingSubmissionQueue {

    private final ConcurrentSkipListSet<Long> ids = new ConcurrentSkipListSet<>();

    private volatile boolean ready;

    /**
     * Adds one candidate. Duplicate adds are ignored.
     *
     * @return whether the id was newly added
     */
    public boolean add(Long id) {
        return id != null && ids.add(id);
    }

    /**
     * Adds a batch of candidates. Duplicate adds are ignored.
     */
    public void addAll(Collection<Long> batch) {
        if (batch != null && !batch.isEmpty()) {
            ids.addAll(batch);
        }
    }

    /**
     * Removes and returns the oldest candidate, or {@code null} when the queue is empty.
     */
    public Long pollFirst() {
        return ids.pollFirst();
    }

    /**
     * Whether the id is currently a pending candidate in memory.
     */
    public boolean contains(Long id) {
        return id != null && ids.contains(id);
    }

    /**
     * Number of candidate ids currently queued. This is a weakly consistent view.
     */
    public int size() {
        return ids.size();
    }

    /**
     * Whether startup recovery has finished and claims may be served.
     */
    public boolean isReady() {
        return ready;
    }

    /**
     * Marks startup recovery as finished. Called only after the queue has been rebuilt from the
     * database.
     */
    public void markReady() {
        ready = true;
    }
}
