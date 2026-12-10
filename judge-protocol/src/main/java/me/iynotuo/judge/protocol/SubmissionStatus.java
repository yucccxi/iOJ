package me.iynotuo.judge.protocol;

/**
 * Submission status, also used as the result of a single test case.
 */
public enum SubmissionStatus {

    PENDING,
    JUDGING,
    ACCEPTED,
    WRONG_ANSWER,
    TIME_LIMIT_EXCEEDED,
    MEMORY_LIMIT_EXCEEDED,
    OUTPUT_LIMIT_EXCEEDED,
    RUNTIME_ERROR,
    COMPILATION_ERROR,
    /**
     * The problem's custom checker failed: it did not compile, crashed, or ran out of its own limits.
     * This is a system-side failure, never a contestant failure, so the submission should be retried.
     */
    CHECKER_ERROR,
    SYSTEM_ERROR;

    public boolean isFinished() {
        return this != PENDING && this != JUDGING;
    }

    public boolean isAccepted() {
        return this == ACCEPTED;
    }
}
