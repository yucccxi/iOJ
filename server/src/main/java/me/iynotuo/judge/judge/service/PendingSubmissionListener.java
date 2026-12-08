package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.submission.event.SubmissionPendingEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Adds submissions to the dispatch queue before their transaction commits.
 *
 * <p>{@code BEFORE_COMMIT} is intentional. With an {@code AFTER_COMMIT} listener, a successful
 * commit followed by a JVM crash would leave a PENDING row that the queue never knew about; since
 * the claim path only reads the queue and there is no periodic reconciliation, that row would stay
 * stuck until the next server start. Enqueueing first may leave a stale id after a rollback, which
 * the claim's conditional update safely discards.</p>
 *
 * <p>The listener is synchronous: if enqueueing itself fails, the exception propagates and the
 * transaction rolls back, so the database cannot contain a PENDING row that was never enqueued.</p>
 */
@Component
public class PendingSubmissionListener {

    private final PendingSubmissionQueue queue;

    public PendingSubmissionListener(PendingSubmissionQueue queue) {
        this.queue = queue;
    }

    @TransactionalEventListener(
            phase = TransactionPhase.BEFORE_COMMIT,
            fallbackExecution = true)
    public void onSubmissionPending(SubmissionPendingEvent event) {
        queue.add(event.submissionId());
    }
}
