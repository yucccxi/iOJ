package me.iynotuo.judge.testcase.repository;

/** Raised when a problem already has the maximum number of test cases. */
public class TestcaseLimitExceededException extends TestcaseRepositoryException {

    public TestcaseLimitExceededException(long problemId, int maxTestcases) {
        super("题目测试用例数量已达上限: problemId=" + problemId + " max=" + maxTestcases);
    }
}
