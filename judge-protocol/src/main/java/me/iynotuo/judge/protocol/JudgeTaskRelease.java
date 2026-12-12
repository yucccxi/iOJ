package me.iynotuo.judge.protocol;

/**
 * Releases a task the agent has not started.
 *
 * @param submissionId submission being released
 * @param claimToken   fencing token of the claim being released
 * @param reason       optional explanation for logs
 */
public record JudgeTaskRelease(Long submissionId, String claimToken, String reason) {
}
