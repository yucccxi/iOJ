package me.iynotuo.judge.judge.service;

import me.iynotuo.judge.submission.event.SubmissionPendingEvent;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Adds submissions to the dispatch queue after their transaction commits.
 *
 * <p>The dispatcher may run immediately when the queue changes. Adding the id before commit would
 * let it attempt a CAS while the row is still invisible, discard the candidate, and lose the task.
 * A committed row that misses this listener is picked up by periodic reconciliation and by startup
 * recovery.</p>
 */
@Component
public class PendingSubmissionListener {

    private final PendingSubmissionQueue queue;

    public PendingSubmissionListener(PendingSubmissionQueue queue) {
        this.queue = queue;
    }

    @TransactionalEventListener(
            phase = TransactionPhase.AFTER_COMMIT,
            fallbackExecution = true)
    public void onSubmissionPending(SubmissionPendingEvent event) {
        queue.add(event.submissionId());
    }
}
