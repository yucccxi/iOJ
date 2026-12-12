package me.iynotuo.judge.protocol;

/**
 * Progress for one completed test case.
 *
 * @param submissionId submission being judged
 * @param claimToken   fencing token of the current claim
 * @param ordinal      test case number
 * @param status       terminal status of this case
 * @param timeUsedMs   time used by this case in milliseconds, or {@code null}
 * @param memoryUsedKb peak memory in kilobytes, or {@code null}
 * @param message      optional failure explanation
 */
public record JudgeCaseProgress(Long submissionId,
                                String claimToken,
                                int ordinal,
                                SubmissionStatus status,
                                Integer timeUsedMs,
                                Integer memoryUsedKb,
                                String message) {
}
