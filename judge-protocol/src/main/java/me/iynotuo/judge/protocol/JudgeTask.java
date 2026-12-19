package me.iynotuo.judge.protocol;

import java.util.List;

/**
 * One unit of work claimed by a judge agent.
 *
 * <p>Test data is delivered one test case at a time. {@code testcaseRefs} lists the bundles for the
 * problem; the agent downloads missing bundles from
 * {@code /internal/judge/tasks/{taskId}/testcases/{testcaseId}} with the same claim token.</p>
 *
 * @param taskId         submission id used as the task id in the current implementation
 * @param submissionId   submission being judged
 * @param problemId      problem whose test data is used; database id
 * @param claimToken     fencing token that must be sent back with progress and the result
 * @param language       language selected for the submission
 * @param code           source code
 * @param timeLimitMs    base time limit in milliseconds
 * @param memoryLimitMb  memory limit in megabytes
 * @param languageConfig compile/run command snapshot
 * @param problemType    whether the problem is standard or interactive
 * @param checkerCode    custom checker source, or {@code null} for the built-in comparator
 * @param interactorCode interactor source for interactive problems, or {@code null}
 * @param testcaseRefs   per-test-case bundle references
 */
public record JudgeTask(Long taskId,
                        Long submissionId,
                        Long problemId,
                        String claimToken,
                        Language language,
                        String code,
                        int timeLimitMs,
                        int memoryLimitMb,
                        JudgeLanguageConfig languageConfig,
                        ProblemType problemType,
                        String checkerCode,
                        String interactorCode,
                        List<JudgeTestcaseRef> testcaseRefs) {

    public JudgeTask {
        problemType = problemType == null ? ProblemType.STANDARD : problemType;
        testcaseRefs = testcaseRefs == null ? List.of() : List.copyOf(testcaseRefs);
    }
}
