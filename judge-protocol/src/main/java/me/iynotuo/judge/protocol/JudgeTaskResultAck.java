package me.iynotuo.judge.protocol;

/**
 * Acknowledgement for a final result.
 *
 * @param submissionId submission whose result was reported
 * @param claimToken   fencing token from the report
 * @param success      whether the result is durable or was already applied
 * @param code         business error code when {@code success} is false
 * @param message      human-readable explanation
 * @param retryable    whether the agent may retry with the same token
 */
public record JudgeTaskResultAck(Long submissionId,
                                 String claimToken,
                                 boolean success,
                                 int code,
                                 String message,
                                 boolean retryable) {
}
