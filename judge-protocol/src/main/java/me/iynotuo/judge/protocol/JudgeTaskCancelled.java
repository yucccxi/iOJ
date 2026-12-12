package me.iynotuo.judge.protocol;

/**
 * Tells an agent to abandon a task and discard any local result.
 *
 * @param submissionId submission whose task is no longer current
 * @param claimToken   fencing token that became invalid
 * @param reason       explanation for logs
 */
public record JudgeTaskCancelled(Long submissionId, String claimToken, String reason) {
}
