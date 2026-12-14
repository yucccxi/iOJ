package me.iynotuo.judge.protocol;

/**
 * Setup-phase lease heartbeat sent by an agent before the first case result.
 *
 * <p>The server only extends the in-memory lease for a task that has not produced any
 * {@link JudgeCaseProgress} yet. Once the first case is reported, progress owns the lease and
 * heartbeats are ignored. A heartbeat is advisory: success is silent and a rejected heartbeat is
 * answered with {@link JudgeTaskCancelled}.</p>
 *
 * @param submissionId submission whose setup is still running
 * @param claimToken   fencing token of the current claim
 */
public record JudgeTaskHeartbeat(Long submissionId, String claimToken) {
}
