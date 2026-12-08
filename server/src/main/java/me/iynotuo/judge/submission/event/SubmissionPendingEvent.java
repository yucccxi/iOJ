package me.iynotuo.judge.submission.event;

/**
 * Published inside the transaction that makes a submission claimable.
 *
 * <p>The listener runs in the {@code BEFORE_COMMIT} phase and adds the id to the in-memory
 * dispatch queue. Enqueueing before commit is deliberate: the queue is the only candidate source
 * for claims and there is no periodic reconciliation, so a commit must never succeed before its id
 * is enqueued. A rollback may leave a stale id in the queue; {@code markClaimed}'s
 * {@code status = 'PENDING'} condition makes such an id harmless.</p>
 *
 * @param submissionId submission that must become claimable
 */
public record SubmissionPendingEvent(Long submissionId) {
}
