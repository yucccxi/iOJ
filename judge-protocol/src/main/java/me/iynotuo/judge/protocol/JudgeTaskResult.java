package me.iynotuo.judge.protocol;

import java.util.List;

/**
 * Final result reported by an agent over the WebSocket.
 *
 * @param submissionId   submission being judged
 * @param claimToken     fencing token of the current claim
 * @param status         overall terminal status
 * @param timeUsedMs     slowest executed test case in milliseconds, or {@code null}
 * @param memoryUsedKb   peak memory in kilobytes, or {@code null}
 * @param compileMessage compiler output, or {@code null}
 * @param judgeMessage   result message for the whole submission
 * @param cases          per-case results, possibly empty
 */
public record JudgeTaskResult(Long submissionId,
                              String claimToken,
                              SubmissionStatus status,
                              Integer timeUsedMs,
                              Integer memoryUsedKb,
                              String compileMessage,
                              String judgeMessage,
                              List<JudgeCaseResult> cases) {

    public JudgeTaskResult {
        cases = cases == null ? List.of() : List.copyOf(cases);
    }
}
