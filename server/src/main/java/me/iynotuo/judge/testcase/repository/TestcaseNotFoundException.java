package me.iynotuo.judge.testcase.repository;

/** Raised when a test case id does not belong to the problem. */
public class TestcaseNotFoundException extends TestcaseRepositoryException {

    public TestcaseNotFoundException(long problemId, long testcaseId) {
        super("testcase 不存在: problemId=" + problemId + " testcaseId=" + testcaseId);
    }
}
