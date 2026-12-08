package me.iynotuo.judge.submission.event;

/**
 * Published after an accepted result has been written to the submission.
 *
 * <p>The listener runs in the {@code AFTER_COMMIT} phase. The counter is a redundant display value,
 * and updating it only after the result transaction commits guarantees the result no longer holds
 * the submission row lock while waiting for the problem row lock used by problem deletion.</p>
 *
 * @param submissionId submission whose result was accepted
 * @param problemId    problem whose accepted counter should be increased
 */
public record SubmissionAcceptedEvent(Long submissionId, Long problemId) {
}
